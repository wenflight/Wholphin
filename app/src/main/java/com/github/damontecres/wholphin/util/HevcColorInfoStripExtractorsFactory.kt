@file:OptIn(markerClass = [UnstableApi::class])

package com.github.damontecres.wholphin.util

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractor
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.ForwardingExtractorsFactory
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.TrackOutput
import timber.log.Timber

/**
 * Strips [Format.colorInfo] from HEVC video tracks before they reach `MediaCodec.configure()`.
 *
 * When `colorInfo` is cleared, ExoPlayer omits `KEY_COLOR_STANDARD`, `KEY_COLOR_TRANSFER`,
 * `KEY_COLOR_RANGE`, and `KEY_HDR_STATIC_INFO` from the `MediaFormat`, matching the minimal format
 * configuration used by players like MX Player HW+ on HiSilicon/HarmonyOS TVs. Dolby Vision and
 * non-HEVC tracks are left untouched.
 */
class HevcColorInfoStripExtractorsFactory(
    delegate: ExtractorsFactory,
) : ForwardingExtractorsFactory(delegate) {
    override fun createExtractors(): Array<Extractor> = wrap(super.createExtractors())

    override fun createExtractors(
        uri: Uri,
        responseHeaders: Map<String, List<String>>,
    ): Array<Extractor> = wrap(super.createExtractors(uri, responseHeaders))

    private fun wrap(extractors: Array<Extractor>): Array<Extractor> =
        Array(extractors.size) { HevcColorInfoStripExtractor(extractors[it]) }
}

private class HevcColorInfoStripExtractor(
    delegate: Extractor,
) : ForwardingExtractor(delegate) {
    override fun init(output: ExtractorOutput) {
        super.init(HevcColorInfoStripExtractorOutput(output))
    }
}

private class HevcColorInfoStripExtractorOutput(
    output: ExtractorOutput,
) : ForwardingExtractorOutput(output) {
    override fun track(
        id: Int,
        type: Int,
    ): TrackOutput {
        val trackOutput = super.track(id, type)
        return if (type == C.TRACK_TYPE_VIDEO) HevcColorInfoStripTrackOutput(trackOutput) else trackOutput
    }
}

internal class HevcColorInfoStripTrackOutput(
    delegate: TrackOutput,
) : ForwardingTrackOutput(delegate) {
    override fun format(format: Format) {
        val stripped =
            if (format.sampleMimeType == MimeTypes.VIDEO_H265 && format.colorInfo != null) {
                Timber.i(
                    "Stripping HEVC ColorInfo (%s) for HiSilicon MediaCodec compatibility",
                    format.colorInfo,
                )
                format.buildUpon().setColorInfo(null).build()
            } else {
                format
            }
        super.format(stripped)
    }
}
