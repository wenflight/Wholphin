@file:OptIn(markerClass = [UnstableApi::class])

package com.github.damontecres.wholphin.util

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.ForwardingMediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import timber.log.Timber
import java.nio.ByteBuffer

/**
 * Rewrites the bitstream of an access unit after the extractor and before it reaches the decoder.
 *
 * Implementations edit the buffer in place. Overwriting bytes leaves the access unit the size it
 * was, removing bytes does not: a filter which drops part of an access unit has to move the bytes
 * it keeps so that they stay contiguous from `offset`, and report the shorter length. The buffer's
 * position and limit are not to be modified.
 *
 * The buffer is the decoder's input buffer, so it is direct: `hasArray()` is false and `array()`
 * throws. Read and write it with the absolute `get(int)` and `put(int, Byte)`, or through a
 * [ByteBuffer.duplicate] for bulk moves, never through a backing array. The absolute bulk
 * `put(int, ByteBuffer, int, int)` is API 34 and `minSdk` is 23, so moving bytes means absolute
 * puts or a duplicate.
 */
fun interface BitstreamFilter {
    /**
     * Filters the access unit in `[offset, offset + size)`.
     *
     * @return the new size of the access unit, which is never larger than [size]. Filters which
     *   only overwrite bytes return [size] unchanged.
     */
    fun filter(
        data: ByteBuffer,
        offset: Int,
        size: Int,
    ): Int
}

/**
 * A [MediaCodecAdapter.Factory] which runs bitstream filters over Dolby Vision and HEVC streams
 * before samples are queued to the decoder, and optionally strips HDR10+ `MediaFormat` metadata
 * or logs codec configuration for diagnostics.
 */
class BitstreamFilteringCodecAdapterFactory(
    private val delegate: MediaCodecAdapter.Factory,
    private val filters: List<BitstreamFilter>,
    private val hevcFilters: List<BitstreamFilter> = emptyList(),
    private val stripHdr10PlusFormatKey: Boolean = false,
    private val logVideoCodecConfig: Boolean = false,
) : MediaCodecAdapter.Factory {
    override fun createAdapter(configuration: MediaCodecAdapter.Configuration): MediaCodecAdapter {
        val mimeType = configuration.codecInfo.mimeType
        if (stripHdr10PlusFormatKey &&
            (mimeType == MimeTypes.VIDEO_H265 || mimeType == MimeTypes.VIDEO_DOLBY_VISION) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            configuration.mediaFormat.containsKey(MediaFormat.KEY_HDR10_PLUS_INFO)
        ) {
            configuration.mediaFormat.removeKey(MediaFormat.KEY_HDR10_PLUS_INFO)
            Timber.i("Removed KEY_HDR10_PLUS_INFO from MediaFormat for %s", configuration.codecInfo.name)
        }
        if (logVideoCodecConfig && MimeTypes.isVideo(mimeType)) {
            Timber.i(
                "Creating video codec adapter: codec=%s, mime=%s, codecs=%s, colorInfo=%s, mediaFormat=%s",
                configuration.codecInfo.name,
                mimeType,
                configuration.format.codecs,
                configuration.format.colorInfo,
                configuration.mediaFormat,
            )
        }
        val adapter = delegate.createAdapter(configuration)
        val activeFilters =
            when (mimeType) {
                MimeTypes.VIDEO_DOLBY_VISION -> filters
                MimeTypes.VIDEO_H265 -> hevcFilters
                else -> emptyList()
            }
        return if (activeFilters.isNotEmpty()) {
            Timber.i(
                "Filtering the bitstream of %s playback on %s with %s",
                mimeType,
                configuration.codecInfo.name,
                activeFilters.joinToString { it.javaClass.simpleName },
            )
            BitstreamFilteringCodecAdapter(adapter, activeFilters)
        } else {
            adapter
        }
    }
}

/**
 * Runs each filter over the access unit in `[offset, offset + size)`, handing the next filter the
 * length the previous one reported, and returns the length that is left to queue. A filter which
 * reports a length it cannot have produced is ignored rather than trusted, since queueing the
 * wrong length would feed the decoder a truncated or over long access unit.
 */
internal fun applyBitstreamFilters(
    filters: List<BitstreamFilter>,
    data: ByteBuffer,
    offset: Int,
    size: Int,
): Int {
    var filteredSize = size
    for (filter in filters) {
        if (filteredSize <= 0) {
            break
        }
        val newSize = filter.filter(data, offset, filteredSize)
        if (newSize in 0..filteredSize) {
            filteredSize = newSize
        } else {
            Timber.w(
                "%s returned %d bytes for a %d byte access unit, keeping the access unit as it is",
                filter.javaClass.simpleName,
                newSize,
                filteredSize,
            )
        }
    }
    return filteredSize
}

/**
 * Filters each input buffer before it is queued. Encrypted samples go through
 * [MediaCodecAdapter.queueSecureInputBuffer] and are forwarded untouched.
 */
internal class BitstreamFilteringCodecAdapter(
    delegate: MediaCodecAdapter,
    private val filters: List<BitstreamFilter>,
) : ForwardingMediaCodecAdapter(delegate) {
    override fun queueInputBuffer(
        index: Int,
        offset: Int,
        size: Int,
        presentationTimeUs: Long,
        flags: Int,
    ) {
        var filteredSize = size
        if (size > 0 && (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
            getInputBuffer(index)?.let { buffer ->
                filteredSize = applyBitstreamFilters(filters, buffer, offset, size)
            }
        }
        super.queueInputBuffer(index, offset, filteredSize, presentationTimeUs, flags)
    }

    override fun release() {
        Timber.d("Releasing bitstream filtering adapter, %s", filters.joinToString())
        super.release()
    }
}
