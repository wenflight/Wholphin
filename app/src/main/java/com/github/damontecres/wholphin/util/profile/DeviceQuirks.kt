package com.github.damontecres.wholphin.util.profile

import android.os.Build
import com.github.damontecres.wholphin.preferences.AppPreferences

/**
 * Per-device workarounds for devices whose media stack does not behave like a stock Android TV one.
 *
 * Unlike [KnownDefects] (which only adjusts the device profile sent to the server), the quirks here
 * also change how the ExoPlayer instance itself is built.
 */
object DeviceQuirks {
    private val model: String = Build.MODEL.orEmpty()
    private val brand: String = Build.BRAND.orEmpty()

    /**
     * Honor 智慧屏 X1 (LOK-350 and its LOK-3xx siblings), 鸿鹄818 / Hi3751V811 SoC, HarmonyOS 1.0, 2GB RAM.
     *
     * Symptoms reported on this hardware: black/green screen or an outright playback error on
     * HDR/Dolby Vision sources, and dropped frames on high bitrate content.
     */
    val isHonorLokSeries: Boolean =
        model.contains("LOK-3", ignoreCase = true) ||
            (
                brand.contains("HONOR", ignoreCase = true) &&
                    Build.MANUFACTURER.contains("HONOR", ignoreCase = true) &&
                    Build.DEVICE.contains("LOK", ignoreCase = true)
            )
}

/**
 * Whether the Honor/HiSilicon compatibility workarounds should be applied.
 *
 * Automatically on for the affected models, with an escape hatch in settings
 * (Settings -> Playback -> Experimental -> Disable Honor/HiSilicon compatibility mode).
 */
fun AppPreferences.lokSeriesCompatActive(): Boolean =
    DeviceQuirks.isHonorLokSeries && !experimentalPreferences.disableLok350Compat

/**
 * Video range types that must never be direct played on these TVs.
 *
 * The Hi3751 media stack claims HDR10/HLG support but the HDR surface hand-off to HarmonyOS fails for a
 * lot of HEVC streams: the result is a black frame, a green/purple picture or a decoder error. Dolby
 * Vision is not supported at all on these panels. Letting the server tone-map these down to SDR is the
 * only reliable path, so they are reported as unsupported.
 */
val lokSeriesUnsupportedRangeTypes: Set<String> =
    setOf(
        WholphinVideoRangeType.HDR10.serialName,
        WholphinVideoRangeType.HDR10_PLUS.serialName,
        WholphinVideoRangeType.HLG.serialName,
        WholphinVideoRangeType.DOVI.serialName,
        WholphinVideoRangeType.DOVI_WITH_HDR10.serialName,
        WholphinVideoRangeType.DOVI_WITH_HLG.serialName,
        WholphinVideoRangeType.DOVI_WITH_SDR.serialName,
        WholphinVideoRangeType.DOVI_WITH_HDR10_PLUS.serialName,
        WholphinVideoRangeType.DOVI_WITH_EL.serialName,
        WholphinVideoRangeType.DOVI_WITH_EL_HDR10_PLUS.serialName,
        WholphinVideoRangeType.DOVI_INVALID.serialName,
    )