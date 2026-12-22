package com.ret.hdrbooster

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Device-aware compatibility catalog.
 *
 * The catalog may add candidate metadata presets, but runtime MediaCodec/EGL
 * capability checks remain authoritative. A downloaded profile can never
 * override codec capabilities or relax genuine-HDR output validation.
 */
class AutoHdrCompatibility(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("hdr_compatibility_memory_v1", Context.MODE_PRIVATE)

    data class MetadataProfile(
        val id: String,
        val masteringMaxNits: Int,
        val masteringMinNits: Double,
        val maxCllNits: Int,
        val maxFallNits: Int,
        val source: String
    )

    data class DeviceSnapshot(
        val manufacturer: String,
        val model: String,
        val device: String,
        val sdk: Int,
        val release: String,
        val hardware: String,
        val fingerprintHash: String
    )

    data class CompatibilityReport(
        val device: DeviceSnapshot,
        val hevcMain10HardwareEncoders: List<String>,
        val supportsHdrEditing: Boolean,
        val rememberedEncoder: String?
    )

    fun inspectDevice(): CompatibilityReport {
        val snapshot = deviceSnapshot()
        val encoders = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.mapNotNull { info ->
            if (!info.isEncoder || !info.supportedTypes.any { it.equals("video/hevc", true) }) return@mapNotNull null
            try {
                val caps = info.getCapabilitiesForType("video/hevc")
                val main10 = caps.profileLevels.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                }
                val surface = caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                val hardwareAccelerated = Build.VERSION.SDK_INT >= 29 && info.isHardwareAccelerated
                if (!main10 || !surface || !hardwareAccelerated) return@mapNotNull null
                info.name
            } catch (_: Exception) { null }
        }.distinct().sorted()

        val remembered = prefs.getString("encoder_${snapshot.fingerprintHash}", null)
        return CompatibilityReport(
            device = snapshot,
            hevcMain10HardwareEncoders = encoders,
            supportsHdrEditing = Build.VERSION.SDK_INT >= 33 && encoders.any { name ->
                try {
                    val info = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.first { it.name == name }
                    info.getCapabilitiesForType("video/hevc")
                        .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing)
                } catch (_: Exception) { false }
            },
            rememberedEncoder = remembered?.takeIf { it in encoders }
        )
    }

    fun rememberVerifiedEncoder(codecName: String) {
        val report = inspectDevice()
        require(codecName in report.hevcMain10HardwareEncoders) {
            "Cannot remember an encoder that did not pass this device's Main10/surface/hardware probe"
        }
        prefs.edit().putString("encoder_${report.device.fingerprintHash}", codecName).apply()
        Log.i(TAG, "Remembered verified encoder for device hash=${report.device.fingerprintHash}")
    }

    fun loadProfiles(): List<MetadataProfile> {
        val bundled = bundledProfiles()
        val remote = downloadProfiles()
        val merged = (remote + bundled).distinctBy { it.id }
            .filter { it.masteringMaxNits in 100..10000 &&
                it.masteringMinNits >= 0.0 && it.masteringMinNits < it.masteringMaxNits &&
                it.maxCllNits in 1..65535 && it.maxFallNits in 1..it.maxCllNits }
        Log.i(TAG, "HDR metadata profiles available=${merged.size}, remote=${remote.size}")
        return merged
    }

    private fun downloadProfiles(): List<MetadataProfile> {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(PROFILE_CATALOG_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 2500
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "HDR-Booster-Compatibility/1")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return emptyList()
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (body.length > MAX_CATALOG_BYTES) return emptyList()
            val root = JSONObject(body)
            if (root.optInt("schemaVersion", -1) != 1) return emptyList()
            val array = root.optJSONArray("profiles") ?: JSONArray()
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val id = item.optString("id").takeIf { it.matches(Regex("[a-zA-Z0-9._-]{1,48}")) } ?: continue
                    add(
                        MetadataProfile(
                            id = id,
                            masteringMaxNits = item.optInt("masteringMaxNits", -1),
                            masteringMinNits = item.optDouble("masteringMinNits", -1.0),
                            maxCllNits = item.optInt("maxCllNits", -1),
                            maxFallNits = item.optInt("maxFallNits", -1),
                            source = "online-preset"
                        )
                    )
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Online HDR profile catalog unavailable; using bundled profiles", error)
            emptyList()
        } finally {
            connection?.disconnect()
        }
    }

    private fun bundledProfiles() = listOf(
        MetadataProfile("hdr10-1000-400", 1000, 0.005, 1000, 400, "bundled-preset"),
        MetadataProfile("hdr10-1000-200", 1000, 0.005, 1000, 200, "bundled-preset"),
        MetadataProfile("hdr10-4000-1000", 4000, 0.005, 4000, 1000, "bundled-preset"),
        MetadataProfile("hdr10-10000-4000", 10000, 0.005, 10000, 4000, "bundled-preset")
    )

    private fun deviceSnapshot(): DeviceSnapshot {
        val raw = listOf(Build.MANUFACTURER, Build.MODEL, Build.DEVICE, Build.FINGERPRINT)
            .joinToString("|") { it.trim().lowercase() }
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return DeviceSnapshot(
            Build.MANUFACTURER, Build.MODEL, Build.DEVICE,
            Build.VERSION.SDK_INT, Build.VERSION.RELEASE, Build.HARDWARE, hash
        )
    }

    companion object {
        private const val TAG = "HDR_COMPAT"
        private const val MAX_CATALOG_BYTES = 64 * 1024
        // Public, versioned catalog hosted with this project. Invalid/unavailable
        // remote data is ignored; local profiles and runtime checks remain available.
        private const val PROFILE_CATALOG_URL =
            "https://raw.githubusercontent.com/novakeystore/HDR-Booster/hdr10-device-preflight/compatibility/hdr-metadata-profiles.json"
    }
}
