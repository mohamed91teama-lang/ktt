package com.unioncnc.laserguide

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object SerialSystem {
    // Same SECRET_KEY as serial_system.py — change before releasing if needed
    private val SECRET_KEY = "xK9mP2vL7nQ4wR8tY3uJ6aB1cD5eF0gH_laser_2025_secret".toByteArray(Charsets.UTF_8)
    private const val PREFS_NAME = "laser_guide_license"
    private const val KEY_SERIAL = "serial"

    @SuppressLint("HardwareIds")
    fun getHwid(context: Context): String {
        val androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID
        ) ?: "unknown_android_device"
        val raw = "android:$androidId"
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(raw.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }.take(32)
    }

    fun generateSerial(hwid: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(SECRET_KEY, "HmacSHA256"))
        val digest = mac.doFinal(hwid.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02X".format(it) }
        val s = digest.take(20)
        return s.chunked(4).joinToString("-")
    }

    fun verifySerial(context: Context, serial: String?): Boolean {
        val clean = (serial ?: "").replace("-", "").replace(" ", "").uppercase()
        if (clean.length != 20) return false
        val expected = generateSerial(getHwid(context)).replace("-", "")
        return MessageDigest.isEqual(
            clean.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8)
        )
    }

    fun saveSerial(context: Context, serial: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_SERIAL, serial.trim()).apply()
    }

    fun checkStartup(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_SERIAL, null) ?: return false
        return verifySerial(context, saved)
    }

    fun sha256Hex(input: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
