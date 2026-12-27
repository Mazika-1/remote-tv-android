package dev.mazzen.remote.wear

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.BatteryManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.concurrent.TimeUnit

/**
 * Phone alert: a buzz of its own when your phone disconnects from the watch.
 *
 * It uses no battery while waiting: the Remote phone app tells Google's watch connection that it's
 * there (the "remote_phone" capability), and the watch wakes this app only when that changes. Then it
 * buzzes (if nothing says to stay quiet), shows a message, and goes back to sleep.
 */
object PhoneAlert {
    const val CAPABILITY = "remote_phone"
    private const val CHANNEL = "phone_alert"
    private const val NOTE_ID = 7

    // ---------------------------------------------------------------- settings
    /** each setting: its key, its choices (stored value to words), and the default */
    data class Choice(val key: String, val label: String, val options: List<Pair<String, String>>, val default: String)

    val PATTERNS = listOf(
        "heartbeat" to "Heartbeat", "triple" to "Triple tap", "lsl" to "Long-short-long",
        "sos" to "SOS", "rising" to "Rising", "doorbell" to "Doorbell", "long" to "One long buzz",
    )
    val CHOICES = listOf(
        Choice("on", "Phone alert", listOf("1" to "On", "0" to "Off"), "1"),
        Choice("pattern", "Buzz", PATTERNS, "heartbeat"),
        Choice("strength", "Strength", listOf("light" to "Light", "normal" to "Normal", "strong" to "Strong"), "strong"),
        Choice("repeat", "Repeat the buzz", listOf("1" to "Once", "2" to "Twice", "3" to "3 times"), "2"),
        Choice("wait", "Wait first", listOf("0" to "Right away", "5" to "5 seconds", "15" to "15 seconds", "30" to "30 seconds"), "5"),
        Choice("away", "Phone counts as gone when", listOf("near" to "Not nearby (Bluetooth)", "all" to "Not connected at all"), "near"),
        Choice("message", "Message on screen", listOf("1" to "On", "0" to "Off"), "1"),
        Choice("remind", "Remind me", listOf("0" to "Off", "5" to "Every 5 min", "15" to "Every 15 min", "30" to "Every 30 min"), "0"),
        Choice("remindMax", "Reminders", listOf("3" to "Up to 3", "6" to "Up to 6", "99" to "Until it's back"), "3"),
        Choice("back", "When it's back", listOf("soft" to "Soft buzz", "msg" to "Soft buzz + message", "0" to "Nothing"), "soft"),
        Choice("dnd", "In Do Not Disturb / Bedtime", listOf("quiet" to "Stay quiet", "buzz" to "Buzz anyway"), "quiet"),
        Choice("charging", "While charging", listOf("quiet" to "Stay quiet", "buzz" to "Buzz anyway"), "quiet"),
        Choice("hours", "Quiet hours", listOf("0" to "None", "22-7" to "10 PM to 7 AM", "23-7" to "11 PM to 7 AM", "21-6" to "9 PM to 6 AM", "0-6" to "Midnight to 6 AM"), "0"),
    )

    private fun prefs(ctx: Context): SharedPreferences = ctx.applicationContext.getSharedPreferences("phone_alert", Context.MODE_PRIVATE)
    fun get(ctx: Context, key: String): String = prefs(ctx).getString(key, null) ?: CHOICES.first { it.key == key }.default
    fun set(ctx: Context, key: String, value: String) { prefs(ctx).edit().putString(key, value).apply(); bump() }
    fun next(ctx: Context, c: Choice): String {
        val i = c.options.indexOfFirst { it.first == get(ctx, c.key) }
        val v = c.options[(i + 1) % c.options.size].first
        set(ctx, c.key, v)
        return v
    }
    fun words(ctx: Context, c: Choice) = c.options.firstOrNull { it.first == get(ctx, c.key) }?.second ?: ""

    /** bumped whenever anything changes, so the settings screen redraws */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> get() = _version
    private fun bump() { _version.value++ }

    // ---------------------------------------------------------------- the phone came or went
    /**
     * Called when the watch's connection to the phone app changes (and when the app opens, to learn
     * where things stand). [nearby] = connected over Bluetooth; [reachable] = connected some way
     * (Bluetooth, or WiFi/internet). [recheck] asks again after waiting (null = couldn't tell).
     */
    fun changed(ctx: Context, nearby: Boolean, reachable: Boolean, alert: Boolean = true, recheck: (() -> Pair<Boolean, Boolean>?)? = null) {
        val p = prefs(ctx)
        val strict = get(ctx, "away") == "near"
        val connected = if (strict) nearby else reachable
        val known = p.contains("connected")
        val was = p.getBoolean("connected", true)
        if (known && connected == was) return
        if (!known || !alert) { p.edit().putBoolean("connected", connected).apply(); bump(); return }

        if (!connected) {
            // ignore blips: wait, then check again
            val wait = get(ctx, "wait").toLong()
            if (wait > 0 && recheck != null) {
                Thread.sleep(TimeUnit.SECONDS.toMillis(wait))
                val again = recheck()
                if (again != null && (if (strict) again.first else again.second)) { log(ctx, "Blip (back within ${wait}s)"); return }
            }
            val now = System.currentTimeMillis()
            p.edit().putBoolean("connected", false).putLong("lostAt", now).putInt("reminded", 0).apply()
            log(ctx, "Phone disconnected")
            if (on(ctx) && !quiet(ctx)) {
                buzz(ctx, get(ctx, "pattern"), get(ctx, "repeat").toInt())
                if (get(ctx, "message") == "1") notify(ctx, "Phone disconnected", "Since " + time(now) + ". Did you leave it behind?")
            }
            scheduleReminder(ctx)
        } else {
            val lost = p.getLong("lostAt", 0)
            p.edit().putBoolean("connected", true).apply()
            cancelReminder(ctx)
            clear(ctx)
            log(ctx, "Phone back" + if (lost > 0) " after " + span(System.currentTimeMillis() - lost) else "")
            val back = get(ctx, "back")
            if (on(ctx) && back != "0" && !quiet(ctx)) {
                buzzSoft(ctx)
                if (back == "msg" && get(ctx, "message") == "1") notify(ctx, "Phone is back", "Connected again at " + time(System.currentTimeMillis()))
            }
        }
        bump()
    }

    /** the reminder went off: still gone? buzz again and set the next one */
    fun remind(ctx: Context) {
        val p = prefs(ctx)
        if (p.getBoolean("connected", true)) return
        val n = p.getInt("reminded", 0) + 1
        p.edit().putInt("reminded", n).apply()
        if (on(ctx) && !quiet(ctx)) {
            buzz(ctx, get(ctx, "pattern"), 1)
            if (get(ctx, "message") == "1") notify(ctx, "Phone still disconnected", "Since " + time(p.getLong("lostAt", 0)))
        }
        log(ctx, "Reminder $n")
        if (n < get(ctx, "remindMax").toInt()) scheduleReminder(ctx)
    }

    private fun on(ctx: Context) = get(ctx, "on") == "1"
    fun connected(ctx: Context): Boolean? = prefs(ctx).let { if (it.contains("connected")) it.getBoolean("connected", true) else null }
    fun lostAt(ctx: Context) = prefs(ctx).getLong("lostAt", 0)

    /** ask the watch's connection right now: (nearby, reachable), or null if it can't tell */
    fun ask(ctx: Context): Pair<Boolean, Boolean>? = try {
        val info = Tasks.await(Wearable.getCapabilityClient(ctx).getCapability(CAPABILITY, CapabilityClient.FILTER_REACHABLE), 10, TimeUnit.SECONDS)
        info.nodes.any { it.isNearby } to info.nodes.isNotEmpty()
    } catch (e: Exception) { null }

    /** why it's staying quiet right now, or null */
    fun quietReason(ctx: Context): String? {
        if (get(ctx, "dnd") == "quiet") {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL) return "Do Not Disturb is on"
        }
        if (get(ctx, "charging") == "quiet") {
            val bm = ctx.getSystemService(BatteryManager::class.java)
            if (bm?.isCharging == true) return "the watch is charging"
        }
        val h = get(ctx, "hours")
        if (h != "0") {
            val (from, to) = h.split("-").map { it.toInt() }
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            val inside = if (from < to) hour in from until to else hour >= from || hour < to
            if (inside) return "it's quiet hours"
        }
        return null
    }
    private fun quiet(ctx: Context) = quietReason(ctx) != null

    // ---------------------------------------------------------------- buzzing
    /** (timings, amplitudes 0-255) of one pass of each pattern; even entries are pauses */
    private fun shape(pattern: String): Pair<LongArray, IntArray> = when (pattern) {
        "triple" -> longArrayOf(0, 70, 90, 70, 90, 70) to intArrayOf(0, 255, 0, 255, 0, 255)
        "lsl" -> longArrayOf(0, 380, 140, 110, 140, 380) to intArrayOf(0, 255, 0, 255, 0, 255)
        "sos" -> longArrayOf(0, 70, 80, 70, 80, 70, 200, 250, 80, 250, 80, 250, 200, 70, 80, 70, 80, 70) to
            intArrayOf(0, 255, 0, 255, 0, 255, 0, 255, 0, 255, 0, 255, 0, 255, 0, 255, 0, 255)
        "rising" -> longArrayOf(0, 120, 70, 160, 70, 260) to intArrayOf(0, 70, 0, 150, 0, 255)
        "doorbell" -> longArrayOf(0, 160, 110, 420) to intArrayOf(0, 255, 0, 180)
        "long" -> longArrayOf(0, 800) to intArrayOf(0, 255)
        else -> longArrayOf(0, 90, 110, 90, 480, 90, 110, 90) to intArrayOf(0, 255, 0, 255, 0, 255, 0, 255)   // heartbeat
    }

    fun buzz(ctx: Context, pattern: String, times: Int) {
        val (t1, a1) = shape(pattern)
        val scale = when (get(ctx, "strength")) { "light" -> 0.4; "normal" -> 0.7; else -> 1.0 }
        val t = mutableListOf<Long>(); val a = mutableListOf<Int>()
        repeat(times.coerceIn(1, 3)) { i ->
            t1.forEachIndexed { j, v -> t.add(if (j == 0 && i > 0) 650 else v) }   // a gap between repeats
            a1.forEach { v -> a.add((v * scale).toInt().coerceIn(0, 255)) }
        }
        vibrate(ctx, VibrationEffect.createWaveform(t.toLongArray(), a.toIntArray(), -1))
    }
    private fun buzzSoft(ctx: Context) = vibrate(ctx, VibrationEffect.createWaveform(longArrayOf(0, 60, 120, 60), intArrayOf(0, 90, 0, 90), -1))
    private fun vibrate(ctx: Context, e: VibrationEffect) {
        val v: Vibrator = ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator ?: return
        v.vibrate(e)
    }

    // ---------------------------------------------------------------- message
    private fun notify(ctx: Context, title: String, text: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Phone alert", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(false); setSound(null, null)   // the app buzzes its own pattern
                description = "When your phone disconnects or comes back"
            })
        }
        val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java).putExtra("screen", "alert"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_phone_off).setContentTitle(title).setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_REMINDER).setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(false).setSilent(true)
            .build()
        try { nm.notify(NOTE_ID, n) } catch (e: SecurityException) { /* messages not allowed: the buzz still happens */ }
    }
    private fun clear(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).cancel(NOTE_ID)

    // ---------------------------------------------------------------- reminders
    private fun reminderIntent(ctx: Context) = PendingIntent.getBroadcast(ctx, 1, Intent(ctx, ReminderReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    private fun scheduleReminder(ctx: Context) {
        val mins = get(ctx, "remind").toLong()
        if (mins <= 0) return
        ctx.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(mins), reminderIntent(ctx))
    }
    private fun cancelReminder(ctx: Context) = ctx.getSystemService(AlarmManager::class.java).cancel(reminderIntent(ctx))

    // ---------------------------------------------------------------- recent
    fun log(ctx: Context, what: String) {
        val p = prefs(ctx)
        val arr = try { JSONArray(p.getString("log", "[]")) } catch (e: Exception) { JSONArray() }
        val out = JSONArray().put(JSONObject().put("at", System.currentTimeMillis()).put("what", what))
        for (i in 0 until minOf(arr.length(), 14)) out.put(arr.get(i))
        p.edit().putString("log", out.toString()).apply()
        bump()
    }
    fun recent(ctx: Context): List<Pair<Long, String>> = try {
        val arr = JSONArray(prefs(ctx).getString("log", "[]"))
        (0 until arr.length()).map { arr.getJSONObject(it).let { o -> o.getLong("at") to o.getString("what") } }
    } catch (e: Exception) { emptyList() }

    fun time(ms: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ms))
    fun span(ms: Long): String {
        val m = ms / 60000
        return when { m < 1 -> "${ms / 1000} s"; m < 60 -> "$m min"; else -> "${m / 60} h ${m % 60} min" }
    }
}

/** the "remind me" alarm */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val r = goAsync()
        Thread {
            try {
                // double-check it's really still gone before buzzing again
                val now = PhoneAlert.ask(ctx)
                if (now != null) PhoneAlert.changed(ctx, now.first, now.second)
                PhoneAlert.remind(ctx)
            } finally { r.finish() }
        }.start()
    }
}
