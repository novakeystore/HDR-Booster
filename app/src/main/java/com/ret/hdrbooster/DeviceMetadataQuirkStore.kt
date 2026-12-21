package com.ret.hdrbooster

import android.content.Context
import android.os.Build
import android.util.Log
import java.security.MessageDigest

/**
 * Stores a device capability quirk, never a hard-coded model allowlist.
 * The key is scoped to the exact OEM build so an OTA naturally gets a fresh probe.
 */
class DeviceMetadataQuirkStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        "hdr_device_quirks_v1", Context.MODE_PRIVATE
    )

    data class Lookup(val needsMetadataInject: Boolean, val cacheHit: Boolean, val deviceKey: String)

    fun lookup(): Lookup {
        val key = deviceKey()
        val hit = prefs.contains(key)
        val value = prefs.getBoolean(key, false)
        Log.i(TAG, "needsMetadataInject=$value cache_hit=$hit device_key=$key")
        return Lookup(value, hit, key)
    }

    /** Call only after a metadata-injection/remux fallback has actually passed verification. */
    fun recordFallbackSuccess() {
        val key = deviceKey()
        prefs.edit().putBoolean(key, true).apply()
        Log.i(TAG, "needsMetadataInject=true cache_hit=false reason=verified_fallback device_key=$key")
    }

    fun recordNativePathSuccess() {
        val key = deviceKey()
        prefs.edit().putBoolean(key, false).apply()
        Log.i(TAG, "needsMetadataInject=false cache_hit=false reason=native_path_verified device_key=$key")
    }

    private fun deviceKey(): String {
        val raw = listOf(Build.MANUFACTURER, Build.MODEL, Build.FINGERPRINT)
            .joinToString("|") { it.trim().lowercase() }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return "needs_metadata_inject_" + digest.joinToString("") { "%02x".format(it) }
    }

    companion object { private const val TAG = "HDR_DEVICE_QUIRK" }
}
