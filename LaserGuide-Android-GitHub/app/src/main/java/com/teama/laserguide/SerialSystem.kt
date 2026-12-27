package com.teama.laserguide

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Offline HMAC-SHA256 license system matching serial_system.py exactly.
 */
object SerialSystem {
    // Must match SECRET_KEY in serial_system.py
    private val SECRET_KEY = "xK9mP2vL7nQ4wR8tY3uJ6aB1cD5eF0gH_laser_2025_secret".toByteArray(Charsets.UTF_8)

    private const val PREFS_NAME = "laser_guide_license"
    private const val KEY_SERIAL = "serial"
    private const val KEY_HWID = "hwid"

    @SuppressLint("HardwareIds")
    fun getHwid(context: Context): String {
        val androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID
        ) ?: "unknown"
        val raw = listOf(
            "aid:$androidId",
            "brand:${Build.BRAND}",
            "model:${Build.MODEL}",
            "board:${Build.BOARD}",
            "manuf:${Build.MANUFACTURER}"
        ).joinToString("|")

        val digest = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    fun generateSerial(hwid: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(SECRET_KEY, "HmacSHA256"))
        val digest = mac.doFinal(hwid.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02X".format(it) }
            .take(20)
        return digest.chunked(4).joinToString("-")
    }

    fun verifySerial(context: Context, serial: String?): Boolean {
        val clean = (serial ?: "").replace("-", "").replace(" ", "").uppercase()
        if (clean.length != 20) return false
        val expected = generateSerial(getHwid(context)).replace("-", "")
        return constantTimeEquals(clean, expected)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }

    fun saveSerial(context: Context, serial: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_SERIAL, serial.trim())
            .putString(KEY_HWID, getHwid(context))
            .apply()
    }

    fun checkStartup(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_SERIAL, null) ?: return false
        return verifySerial(context, saved)
    }
}
