@file:OptIn(markerClass = [UnstableApi::class])

package com.github.damontecres.wholphin.services

import android.content.Context
import android.os.Build
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.session.MediaSession
import com.github.damontecres.wholphin.mpv.MpvPlayer
import com.github.damontecres.wholphin.mpv.MpvPlayerOptions
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.AssPlaybackMode
import com.github.damontecres.wholphin.preferences.MediaExtensionStatus
import com.github.damontecres.wholphin.preferences.PlayerBackend
import com.github.damontecres.wholphin.preferences.get
import com.github.damontecres.wholphin.services.hilt.AuthOkHttpClient
import com.github.damontecres.wholphin.util.BitstreamFilter
import com.github.damontecres.wholphin.util.BitstreamFilteringCodecAdapterFactory
import com.github.damontecres.wholphin.util.DolbyVisionProfile7Conversion
import com.github.damontecres.wholphin.util.DolbyVisionProfile7ExtractorsFactory
import com.github.damontecres.wholphin.util.DolbyVisionProfile7Filter
import com.github.damontecres.wholphin.util.Hdr10PlusMaskingFilter
import com.github.damontecres.wholphin.util.HevcColorInfoStripExtractorsFactory
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.profile.lokSeriesCompatActive
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.factory.AssRenderersFactory
import io.github.peerless2012.ass.media.kt.withAssMkvSupport
import io.github.peerless2012.ass.media.parser.AssSubtitleParserFactory
import io.github.peerless2012.ass.media.type.AssRenderType
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import timber.log.Timber
import java.lang.reflect.Constructor
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Constructs a [Player] instance for video playback
 */
@Singleton
class PlayerFactory
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        @param:AuthOkHttpClient private val authOkHttpClient: OkHttpClient,
        private val deviceProfileService: DeviceProfileService,
    ) {
        @Volatile
        var currentPlayer: Player? = null
            private set

        suspend fun createVideoPlayer(
            backend: PlayerBackend,
            appPreferences: AppPreferences,
        ): PlayerCreation {
            val prefs = appPreferences.playbackPreferences
            withContext(WholphinDispatchers.Main) {
                if (currentPlayer?.isReleased == false) {
                    Timber.w("Player was not released before trying to create a new one!")
                    currentPlayer?.release()
                }
            }
            var assHandler: AssHandler? = null
            val newPlayer =
                when (backend) {
                    PlayerBackend.PREFER_MPV,
                    PlayerBackend.MPV,
                    -> {
                        val enableHardwareDecoding = prefs.mpvOptions.enableHardwareDecoding
                        val useGpuNext = prefs.mpvOptions.useGpuNext
                        MpvPlayer(
                            context,
                            MpvPlayerOptions(
                                enableHardwareDecoding = enableHardwareDecoding,
                                useGpuNext = useGpuNext,
                                tlsCertFile = null,
                            ),
                        )
                    }

                    PlayerBackend.EXO_PLAYER,
                    PlayerBackend.UNRECOGNIZED,
                    -> {
                        // Honor/HiSilicon TVs: the platform software decoder advertises profiles the
                        // hardware decoder cannot handle and then corrupts the picture, so stick to the
                        // hardware decoder and give it a bit less buffering to work with.
                        val lokSeriesCompat = appPreferences.lokSeriesCompatActive()
                        val extensions = prefs.overrides.mediaExtensionsEnabled
                        val useLibAss =
                            prefs.overrides.assPlaybackMode == AssPlaybackMode.ASS_LIBASS
                        val decodeAv1 = prefs.overrides.decodeAv1
                        val preferDolbyVision =
                            appPreferences.experimentalPreferences
                                .get { preferDolbyVisionOverHdr10Plus } ?: false
                        val convertDolbyVisionProfile7 =
                            DolbyVisionProfile7Conversion.isWanted(
                                appPreferences.experimentalPreferences,
                                deviceProfileService.mediaCodecCapabilitiesTest,
                            )
                        Timber.v(
                            "extensions=%s, assPlaybackMode=%s, convertDolbyVisionProfile7=%s",
                            extensions,
                            prefs.overrides.assPlaybackMode,
                            convertDolbyVisionProfile7,
                        )
                        val rendererMode =
                            when {
                                extensions == MediaExtensionStatus.MES_DISABLED -> {
                                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                                }

                                lokSeriesCompat || extensions == MediaExtensionStatus.MES_PREFERRED -> {
                                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                                }

                                extensions == MediaExtensionStatus.MES_FALLBACK -> {
                                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                                }

                                else -> {
                                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                                }
                            }
                        val stripHevcColorInfo =
                            lokSeriesCompat &&
                                (appPreferences.experimentalPreferences.get { stripLokHevcColorInfo } ?: false)
                        if (lokSeriesCompat) {
                            runCatching {
                                val ffmpegLib = Class.forName("androidx.media3.decoder.ffmpeg.FfmpegLibrary")
                                val isAvailable = ffmpegLib.getMethod("isAvailable").invoke(null) as? Boolean
                                val version = ffmpegLib.getMethod("getVersion").invoke(null) as? String
                                Timber.i("LOK FFmpeg extension status: available=%s, version=%s", isAvailable, version)
                            }.onFailure { ex ->
                                Timber.w(ex, "LOK FFmpeg extension probe failed")
                            }
                        }
                        val dataSourceFactory = DefaultDataSource.Factory(context)
                        val extractorsFactory = createExtractorsFactory()

                        // Applied outermost so that a profile 7 track is advertised as 8.1 and
                        // optional LOK HEVC ColorInfo stripping runs regardless of extractor type
                        fun ExtractorsFactory.forLokAndDolbyVision(): ExtractorsFactory {
                            var wrapped =
                                if (convertDolbyVisionProfile7) DolbyVisionProfile7ExtractorsFactory(this) else this
                            if (stripHevcColorInfo) {
                                wrapped = HevcColorInfoStripExtractorsFactory(wrapped)
                            }
                            return wrapped
                        }
                        var renderersFactory: RenderersFactory =
                            WholphinRenderersFactory(
                                context,
                                decodeAv1,
                                preferDolbyVision,
                                convertDolbyVisionProfile7,
                                if (lokSeriesCompat) HiSiliconVideoCodecSelector else null,
                                stripHdr10PlusMetadata = lokSeriesCompat,
                                forceStereoPcm = lokSeriesCompat,
                            ).setEnableDecoderFallback(true)
                                .setExtensionRendererMode(rendererMode)

                        val mediaSourceFactory =
                            if (useLibAss) {
                                val renderType =
                                    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                                        AssRenderType.OVERLAY_CANVAS
                                    } else {
                                        AssRenderType.OVERLAY_OPEN_GL
                                    }
                                assHandler = AssHandler(renderType)
                                val assSubtitleParserFactory = AssSubtitleParserFactory(assHandler)
                                renderersFactory = AssRenderersFactory(assHandler, renderersFactory)
                                DefaultMediaSourceFactory(
                                    dataSourceFactory,
                                    extractorsFactory
                                        .withAssMkvSupport(
                                            assSubtitleParserFactory,
                                            assHandler,
                                        ).forLokAndDolbyVision(),
                                ).setSubtitleParserFactory(assSubtitleParserFactory)
                            } else {
                                DefaultMediaSourceFactory(
                                    dataSourceFactory,
                                    extractorsFactory.forLokAndDolbyVision(),
                                )
                            }
                        // PCM processors do not run in offload mode. LOK needs the stereo downmix
                        // below because its AudioFlinger rejects a 6-channel ExoPlayer AudioTrack.
                        val disableAudioOffload =
                            lokSeriesCompat ||
                                (appPreferences.experimentalPreferences.get { disableAudioOffload } ?: false)
                        val tunneling =
                            appPreferences.experimentalPreferences.get { videoTunnelingEnabled }
                                ?: if (lokSeriesCompat) false else null
                        Timber.i(
                            "Video playback config: lokCompat=%s, rendererMode=%s, tunneling=%s, audioOffloadDisabled=%s, stereoPcm=%s, stripHevcColorInfo=%s",
                            lokSeriesCompat,
                            rendererMode,
                            tunneling,
                            disableAudioOffload,
                            lokSeriesCompat,
                            stripHevcColorInfo,
                        )
                        val trackSelector =
                            createTrackSelector(
                                tunneling = tunneling,
                                disableAudioOffload = disableAudioOffload,
                            )

                        val playerBuilder =
                            ExoPlayer
                                .Builder(context)
                                .setMediaSourceFactory(mediaSourceFactory)
                                .setRenderersFactory(renderersFactory)
                                .setTrackSelector(trackSelector)
                        if (lokSeriesCompat) {
                            // 2GB of RAM: don't let ExoPlayer fill half of it with buffered video
                            playerBuilder.setLoadControl(
                                DefaultLoadControl
                                    .Builder()
                                    .setBufferDurationsMs(
                                        /* minBufferMs = */ 15_000,
                                        /* maxBufferMs = */ 40_000,
                                        /* bufferForPlaybackMs = */ 1_500,
                                        /* bufferForPlaybackAfterRebufferMs = */ 3_000,
                                    )
                                    // Hard ceiling for high bitrate direct play, which is the only kind of
                                    // playback a non-transcoding server can serve
                                    .setTargetBufferBytes(128 * 1024 * 1024)
                                    .build(),
                            )
                        }
                        playerBuilder
                            .build()
                            .apply {
                                assHandler?.init(this)
                                withContext(WholphinDispatchers.Main) {
                                    setAudioAttributes(
                                        AudioAttributes
                                            .Builder()
                                            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                                            .setUsage(C.USAGE_MEDIA)
                                            .build(),
                                        true,
                                    )
                                }
                            }
                    }

                    PlayerBackend.EXTERNAL_PLAYER -> {
                        throw IllegalArgumentException("Cannot create a player for external playback")
                    }
                }
            currentPlayer = newPlayer
            return PlayerCreation(newPlayer, assHandler)
        }

        fun createAudioPlayer(
            disableAudioOffload: Boolean,
            extensions: MediaExtensionStatus = MediaExtensionStatus.MES_FALLBACK,
        ): ExoPlayer {
            val rendererMode =
                when (extensions) {
                    MediaExtensionStatus.MES_FALLBACK -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                    MediaExtensionStatus.MES_PREFERRED -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                    MediaExtensionStatus.MES_DISABLED -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                    else -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                }
            val extractorsFactory = createExtractorsFactory()
            val renderersFactory: RenderersFactory =
                WholphinRenderersFactory(context, false)
                    .setEnableDecoderFallback(true)
                    .setExtensionRendererMode(rendererMode)
            val mediaSourceFactory =
                DefaultMediaSourceFactory(
                    OkHttpDataSource.Factory(authOkHttpClient),
                    extractorsFactory,
                )
            val trackSelector = createTrackSelector(disableAudioOffload = disableAudioOffload)
            return ExoPlayer
                .Builder(context)
                .setMediaSourceFactory(mediaSourceFactory)
                .setRenderersFactory(renderersFactory)
                .setTrackSelector(trackSelector)
                .build()
                .also {
                    it.setAudioAttributes(
                        AudioAttributes
                            .Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                            .build(),
                        true,
                    )
                }
        }

        private fun createExtractorsFactory() =
            DefaultExtractorsFactory()
                .setConstantBitrateSeekingEnabled(true)
                .setConstantBitrateSeekingAlwaysEnabled(true)

        private fun createTrackSelector(
            tunneling: Boolean? = null,
            disableAudioOffload: Boolean = false,
        ) = DefaultTrackSelector(context).apply {
            val offloadMode =
                if (disableAudioOffload) {
                    AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
                } else {
                    AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
                }
            setParameters(
                buildUponParameters()
                    .apply {
                        tunneling?.let { setTunnelingEnabled(tunneling) }
                    }.setAudioOffloadPreferences(
                        AudioOffloadPreferences
                            .Builder()
                            .setAudioOffloadMode(offloadMode)
                            .build(),
                    ),
            )
        }

        fun createMediaSession(player: Player) =
            MediaSession
                .Builder(context, player)
                .setCallback(TrustAllControllersCallback)
                .build()
    }

/**
 * Since media3 1.11, untrusted controllers (e.g. Google Home's Cast bridge, `com.google.android.apps.mediashell`)
 * only get read-only player commands by default, so play/pause from them is silently dropped.
 * Restore the pre-1.11 behavior of granting all player commands to every controller.
 */
@OptIn(UnstableApi::class)
object TrustAllControllersCallback : MediaSession.Callback {
    override fun onConnectAsync(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): ListenableFuture<MediaSession.ConnectionResult> =
        Futures.immediateFuture(
            MediaSession.ConnectionResult
                .AcceptedResultBuilder(session, controller)
                .setAvailablePlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)
                .build(),
        )
}

val Player.isReleased: Boolean
    get() {
        return when (this) {
            is ExoPlayer -> isReleased
            is MpvPlayer -> isReleased
            else -> throw IllegalStateException("Unknown Player type: ${this::class.qualifiedName}")
        }
    }

data class PlayerCreation(
    val player: Player,
    val assHandler: AssHandler? = null,
)

// Code is adapted from https://github.com/androidx/media/blob/release/libraries/exoplayer/src/main/java/androidx/media3/exoplayer/DefaultRenderersFactory.java#L436
class WholphinRenderersFactory(
    context: Context,
    private val av1Enabled: Boolean,
    private val preferDolbyVisionOverHdr10Plus: Boolean = false,
    private val convertDolbyVisionProfile7: Boolean = false,
    private val videoCodecSelector: MediaCodecSelector? = null,
    /**
     * Strip HDR10+ dynamic metadata so the stream is presented as plain HDR10. The Hi3751 display path
     * has no HDR10+ handling, and feeding it the extra SEI is what turns a lot of HDR10+ titles into a
     * black or garbled picture. Done in the player so the server never has to re-encode.
     */
    private val stripHdr10PlusMetadata: Boolean = false,
    /** Downmix PCM to stereo before it reaches the limited HiSilicon AudioTrack path. */
    private val forceStereoPcm: Boolean = false,
) : DefaultRenderersFactory(context) {
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioOutputPlaybackParams: Boolean,
    ): AudioSink? {
        if (!forceStereoPcm) {
            return super.buildAudioSink(context, enableFloatOutput, enableAudioOutputPlaybackParams)
        }
        val downmix =
            ChannelMixingAudioProcessor().apply {
                // Media3 provides standard constant-power matrices up to 5.1. The identity
                // stereo matrix makes this processor a no-op for ordinary stereo content.
                for (channels in 1..6) {
                    putChannelMixingMatrix(ChannelMixingMatrix.createForConstantPower(channels, 2))
                }
                // 6.1 and 7.1 are less common, but should not make audio configuration fail.
                putChannelMixingMatrix(
                    ChannelMixingMatrix(
                        7,
                        2,
                        floatArrayOf(
                            1f, 0f, .7071f, .5f, .5f, 0f, .5f,
                            0f, 1f, .7071f, .5f, 0f, .5f, .5f,
                        ),
                    ),
                )
                putChannelMixingMatrix(
                    ChannelMixingMatrix(
                        8,
                        2,
                        floatArrayOf(
                            1f, 0f, .7071f, .5f, .5f, 0f, .5f, 0f,
                            0f, 1f, .7071f, .5f, 0f, .5f, 0f, .5f,
                        ),
                    ),
                )
            }
        return DefaultAudioSink
            .Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
            .setAudioProcessors(arrayOf(downmix))
            .build()
    }

    @OptIn(ExperimentalApi::class)
    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        // The conversion goes first: it may shorten the access unit, and the masking then only
        // has to walk what is left of it
        val dolbyVisionFilters =
            buildList<BitstreamFilter> {
                if (convertDolbyVisionProfile7) add(DolbyVisionProfile7Filter())
                if (preferDolbyVisionOverHdr10Plus || stripHdr10PlusMetadata) add(Hdr10PlusMaskingFilter())
            }
        val hevcFilters =
            buildList<BitstreamFilter> {
                if (stripHdr10PlusMetadata) add(Hdr10PlusMaskingFilter())
            }
        val videoCodecAdapterFactory =
            if (dolbyVisionFilters.isNotEmpty() || hevcFilters.isNotEmpty() || stripHdr10PlusMetadata) {
                BitstreamFilteringCodecAdapterFactory(
                    codecAdapterFactory,
                    filters = dolbyVisionFilters,
                    hevcFilters = hevcFilters,
                    stripHdr10PlusFormatKey = stripHdr10PlusMetadata,
                    logVideoCodecConfig = stripHdr10PlusMetadata,
                )
            } else {
                codecAdapterFactory
            }
        var videoRendererBuilder =
            MediaCodecVideoRenderer
                .Builder(context)
                .setCodecAdapterFactory(videoCodecAdapterFactory)
                .setMediaCodecSelector(videoCodecSelector ?: mediaCodecSelector)
                .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                .setEnableDecoderFallback(enableDecoderFallback)
                .setEventHandler(eventHandler)
                .setEventListener(eventListener)
                .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY)
                .experimentalSetParseAv1SampleDependencies(false)
                .experimentalSetLateThresholdToDropDecoderInputUs(C.TIME_UNSET)
        if (Build.VERSION.SDK_INT >= 34) {
            videoRendererBuilder =
                videoRendererBuilder.experimentalSetEnableMediaCodecBufferDecodeOnlyFlag(
                    false,
                )
        }
        out.add(videoRendererBuilder.build())

        if (extensionRendererMode == EXTENSION_RENDERER_MODE_OFF) {
            return
        }
        var extensionRendererIndex = out.size
        if (extensionRendererMode == EXTENSION_RENDERER_MODE_PREFER) {
            extensionRendererIndex--
        }

        if (av1Enabled) {
            try {
                val clazz = Class.forName("androidx.media3.decoder.av1.Libdav1dVideoRenderer")
                val constructor: Constructor<*> =
                    clazz.getConstructor(
                        Long::class.javaPrimitiveType,
                        Handler::class.java,
                        VideoRendererEventListener::class.java,
                        Int::class.javaPrimitiveType,
                    )
                val renderer =
                    constructor.newInstance(
                        allowedVideoJoiningTimeMs,
                        eventHandler,
                        eventListener,
                        MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
                    ) as Renderer
                out.add(extensionRendererIndex++, renderer)
                Timber.i("Loaded Libdav1dVideoRenderer.")
            } catch (e: Exception) {
                // The extension is present, but instantiation failed.
                throw java.lang.IllegalStateException("Error instantiating AV1 extension", e)
            }
        }
    }
}

/**
 * Ranks the SoC's video decoders for HiSilicon/HarmonyOS TVs.
 *
 * On HiSilicon/HarmonyOS TVs the platform's software decoder advertises HEVC high profile levels that
 * the hardware decoder does not claim, so media3 happily picks it, decodes at a fraction of real time
 * (dropped frames) and sometimes renders garbage. Filtering software decoders out keeps playback on the
 * hardware path. If the device has no hardware decoder for a mime type, the original list is kept so
 * playback still has a chance.
 *
 * The SoC also exposes the same codec twice, once through the legacy OMX tunnel and once through
 * Codec2. OMX is the older path and is the one that tends to hand back 8-bit buffers for 10-bit HEVC,
 * which shows up as a washed out or green picture, so Codec2 is ranked first.
 */
object HiSiliconVideoCodecSelector : MediaCodecSelector {
    override fun getDecoderInfos(
        mimeType: String,
        requiresSecureDecoder: Boolean,
        requiresTunnelingDecoder: Boolean,
    ): List<MediaCodecInfo> {
        val all =
            MediaCodecSelector.DEFAULT.getDecoderInfos(
                mimeType,
                requiresSecureDecoder,
                requiresTunnelingDecoder,
            )
        val candidates = all.filter { it.hardwareAccelerated }.ifEmpty { all }
        return candidates.sortedWith(
            compareBy(
                // Codec2 first, then OMX, then anything else
                { if (it.name.startsWith("c2.")) 0 else if (it.name.startsWith("OMX.")) 1 else 2 },
                // Secure decoders need protected buffers and fail on ordinary files
                { if (it.name.contains(".secure", ignoreCase = true)) 1 else 0 },
                { it.name },
            ),
        )
    }
}
