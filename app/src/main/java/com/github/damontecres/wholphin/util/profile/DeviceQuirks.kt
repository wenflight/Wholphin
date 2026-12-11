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
 * Whether a playback error on a direct stream should be handed to an installed external player
 * instead of being retried as a transcode.
 *
 * A server that cannot transcode has nothing to offer here, and the failure mode on these TVs is a
 * stream the platform decoder refuses (or renders as garbage). Handing the direct play URL to MX
 * Player or VLC keeps the title watchable without putting any load on the server.
 */
fun AppPreferences.externalPlayerFallbackActive(): Boolean =
    lokSeriesCompatActive() && !experimentalPreferences.disableExternalPlayerFallback

/**
 * Note on HDR: upstream's escape hatch for a broken HDR path is to report the range types as
 * unsupported, which makes the server tone-map. That is not an option on a server that cannot
 * transcode, so these TVs keep whatever the codec test reports and the HDR handling is fixed in the
 * player instead (HDR10+ dynamic metadata is stripped, see [PlayerFactory]).
 */