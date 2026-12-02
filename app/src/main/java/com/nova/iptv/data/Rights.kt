package com.nova.iptv.data

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat

/** The Android rights Nova needs, whether each one is allowed, and the Android screen where it is switched on. */
object Rights {
    class Right(val id: String, val title: String, val why: String)

    val all = listOf(
        Right("overlay", "Display over other apps", "needed to start Nova after the box starts"),
        Right("files", "All files access", "recordings & downloads on USB / SD"),
        Right("notif", "Notifications", "recording and download messages"),
        Right("alarm", "Exact alarms", "scheduled recordings on time"),
        Right("install", "Install apps", "Nova updates"),
        Right("battery", "Battery: no restrictions", "Nova is not stopped or killed"),
    )

    fun allowed(c: Context, id: String): Boolean = runCatching {
        when (id) {
            "overlay" -> Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(c)
            "files" -> Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
            "notif" -> NotificationManagerCompat.from(c).areNotificationsEnabled()
            "alarm" -> Build.VERSION.SDK_INT < 31 || (c.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()
            "install" -> Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls()
            "battery" -> Build.VERSION.SDK_INT < 23 || (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(c.packageName)
            else -> true
        }
    }.getOrDefault(true)

    fun missing(c: Context): List<Right> = all.filter { !allowed(c, it.id) }

    /** Opens the Android screen of one right (falls back to Nova's app page). */
    fun open(c: Context, id: String): Boolean {
        val pkg = Uri.parse("package:" + c.packageName)
        val intents = when (id) {
            "overlay" -> listOf(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg))
            "files" -> listOf(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg), Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            "notif" -> listOf(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName))
            "alarm" -> listOf(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg))
            "install" -> listOf(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkg))
            "battery" -> listOf(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            else -> emptyList()
        } + Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
        for (i in intents) {
            if (runCatching { c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }.getOrDefault(false)) return true
        }
        return false
    }

    // "Remind me later" for the start-up reminder.
    private fun prefs(c: Context) = c.getSharedPreferences("rights", Context.MODE_PRIVATE)
    /** "Don't remind me again": the start-up popup never shows (the list in Settings stays). */
    fun never(c: Context) = prefs(c).getBoolean("never", false)
    fun setNever(c: Context, v: Boolean) = prefs(c).edit().putBoolean("never", v).apply()
    fun snoozed(c: Context) = never(c) || System.currentTimeMillis() < prefs(c).getLong("snooze_until", 0L)
    fun snooze(c: Context, days: Int = 3) = prefs(c).edit().putLong("snooze_until", System.currentTimeMillis() + days * 86_400_000L).apply()
}

/** What happened at the last box start (shown in Settings › Permissions & start-up). */
object BootInfo {
    private fun prefs(c: Context) = c.getSharedPreferences("boot_info", Context.MODE_PRIVATE)
    fun set(c: Context, text: String) {
        val t = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.US).format(java.util.Date())
        prefs(c).edit().putString("last", "$text · $t").apply()
    }
    fun add(c: Context, text: String) { prefs(c).edit().putString("last", (prefs(c).getString("last", "") ?: "") + " · " + text).apply() }
    fun get(c: Context): String = prefs(c).getString("last", null) ?: "no box start seen yet"
}
