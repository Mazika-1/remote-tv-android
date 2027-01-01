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
        Choice("message", "Message", listOf("popup" to "Pop-up screen", "1" to "Notification only", "0" to "Off"), "popup"),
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
    private fun refreshFace(ctx: Context) {
        try {
            androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester.create(
                ctx, android.content.ComponentName(ctx, PhoneComplicationService::class.java)).requestUpdateAll()
        } catch (e: Throwable) {}
    }

    // ---------------------------------------------------------------- the phone came or went
    /**
     * Called when the watch's connection to the phone app changes (and when the app opens, to learn
     * where things stand). [nearby] = connected over Bluetooth; [reachable] = connected some way
     * (Bluetooth, or WiFi/internet). [recheck] asks again after waiting (null = couldn't tell).
     */
    @Synchronized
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
                // the message first, then the buzz a moment later: a message arriving on the watch
                // stops a buzz that's already going (that's why only the "back" buzz was felt before)
                if (get(ctx, "message") != "0") { notify(ctx, "Phone disconnected", "Since " + time(now) + ". Did you leave it behind?", popup = get(ctx, "message") == "popup", sticky = true); Thread.sleep(900) }
                buzz(ctx, get(ctx, "pattern"), get(ctx, "repeat").toInt())
            }
            scheduleReminder(ctx)
            refreshFace(ctx)
        } else {
            val lost = p.getLong("lostAt", 0)
            p.edit().putBoolean("connected", true).apply()
            AlertActivity.close()
            cancelReminder(ctx)
            clear(ctx)
            log(ctx, "Phone back" + if (lost > 0) " after " + span(System.currentTimeMillis() - lost) else "")
            val back = get(ctx, "back")
            if (on(ctx) && back != "0" && !quiet(ctx)) {
                if (back == "msg" && get(ctx, "message") != "0") { notify(ctx, "Phone is back", "Connected again at " + time(System.currentTimeMillis())); Thread.sleep(900) }
                buzzSoft(ctx)
            }
            refreshFace(ctx)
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
            if (get(ctx, "message") != "0") { notify(ctx, "Phone still disconnected", "Since " + time(p.getLong("lostAt", 0)), popup = get(ctx, "message") == "popup", sticky = true); Thread.sleep(900) }
            buzz(ctx, get(ctx, "pattern"), 1)
        }
        log(ctx, "Reminder $n")
        if (n < get(ctx, "remindMax").toInt()) scheduleReminder(ctx)
    }

    private fun on(ctx: Context) = get(ctx, "on") == "1"

    /** the last time a Bluetooth link to the phone came up (a link coming back means it was only a blip) */
    fun markUp(ctx: Context) { prefs(ctx).edit().putLong("lastUp", System.currentTimeMillis()).commit() }

    /**
     * A Bluetooth link to the phone just went down: is the phone really gone?
     *
     * Before, it asked Google's watch connection once, 3 seconds later. That connection is slow to
     * notice (it often still said "nearby" for 30 seconds or more), so real disconnects were missed.
     * Now it keeps checking every 2 seconds:
     *  - a Bluetooth link comes back up: just a blip, nothing happens
     *  - the watch connection agrees it's gone (after the "Wait first" time): alert
     *  - no Bluetooth link to the phone for 15 seconds more than "Wait first", even if the watch
     *    connection still claims it's near: alert anyway (Bluetooth is the surer sign)
     */
    fun decide(ctx: Context, downAt: Long) {
        val strict = get(ctx, "away") == "near"
        val wait = TimeUnit.SECONDS.toMillis(get(ctx, "wait").toLong())
        val giveUp = wait + TimeUnit.SECONDS.toMillis(15)
        while (true) {
            Thread.sleep(2000)
            val gone = System.currentTimeMillis() - downAt
            if (prefs(ctx).getLong("lastUp", 0) > downAt) { if (connected(ctx) == false) changed(ctx, true, true) else log(ctx, "Blip (Bluetooth back)"); return }
            val q = ask(ctx)
            val sure = q != null && !(if (strict) q.first else q.second)
            if (gone >= wait && sure) { changed(ctx, nearby = q!!.first, reachable = q.second); return }
            // Bluetooth says gone for long enough: trust it (only when no other link to the phone is still up)
            if (strict && gone >= giveUp && !linkUp(ctx)) { log(ctx, "No Bluetooth for ${gone / 1000}s"); changed(ctx, nearby = false, reachable = q?.second ?: false); return }
            // (the system gives this about a minute in the background, so stop checking at 50 seconds;
            // if the watch connection notices later, that still sets off the alert on its own)
            if (gone >= maxOf(giveUp + 6000, 30000) || gone >= 50000) { log(ctx, "Still linked some way, no alert"); return }
        }
    }

    // ---------------------------------------------------------------- Bluetooth links to the phone
    /** a device the watch is paired with that's a phone (or unlabeled, as the phone's LE link can be) */
    fun isPhone(ctx: Context, d: android.bluetooth.BluetoothDevice): Boolean = try {
        val major = d.bluetoothClass?.majorDeviceClass
        major == android.bluetooth.BluetoothClass.Device.Major.PHONE ||
            ((major == null || major == android.bluetooth.BluetoothClass.Device.Major.UNCATEGORIZED) && d.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED)
    } catch (e: SecurityException) { false }
    /** remember one link going up or down; true if any link to the phone is still up */
    private val linkLock = Any()
    fun link(ctx: Context, id: String, up: Boolean): Boolean = synchronized(linkLock) {
        val p = prefs(ctx)
        val set = (p.getStringSet("links", emptySet()) ?: emptySet()).toMutableSet()
        if (up) set.add(id) else set.remove(id)
        p.edit().putStringSet("links", set).commit()
        set.isNotEmpty()
    }
    fun linkUp(ctx: Context) = !(prefs(ctx).getStringSet("links", emptySet()).isNullOrEmpty())
    fun canBluetooth(ctx: Context) = android.os.Build.VERSION.SDK_INT < 31 ||
        androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED
    fun canPopUp(ctx: Context) = android.os.Build.VERSION.SDK_INT < 34 || ctx.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()
    fun connected(ctx: Context): Boolean? = prefs(ctx).let { if (it.contains("connected")) it.getBoolean("connected", true) else null }
    fun lostAt(ctx: Context) = prefs(ctx).getLong("lostAt", 0)

    /**
     * ask the watch's own connection to the phone right now: (nearby over Bluetooth, connected at all),
     * or null if it can't tell. Works with any phone (the watch's companion connection), no app needed.
     */
    fun ask(ctx: Context): Pair<Boolean, Boolean>? = try {
        val nodes = Tasks.await(Wearable.getNodeClient(ctx).connectedNodes, 10, TimeUnit.SECONDS)
        nodes.any { it.isNearby } to nodes.isNotEmpty()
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
        // As an alarm: the watch ignores ordinary vibrations from apps that aren't on screen, which is
        // exactly when this buzzes. (Quiet times are handled by the settings above instead.)
        if (android.os.Build.VERSION.SDK_INT >= 33) v.vibrate(e, android.os.VibrationAttributes.createForUsage(android.os.VibrationAttributes.USAGE_ALARM))
        else @Suppress("DEPRECATION") v.vibrate(e, android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ALARM).build())
    }

    // ---------------------------------------------------------------- message
    private fun notify(ctx: Context, title: String, text: String, popup: Boolean = false, sticky: Boolean = false) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Phone alert", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(false); setSound(null, null)   // the app buzzes its own pattern
                description = "When your phone disconnects or comes back"
            })
        }
        // tapping it (or the icon it puts on the watch face) opens the pop-up
        val pop = PendingIntent.getActivity(ctx, 2, Intent(ctx, AlertActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = if (sticky) pop else PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java).putExtra("screen", "alert"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_phone_off).setContentTitle(title).setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_REMINDER).setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open).setAutoCancel(!sticky).setOngoing(sticky).setOnlyAlertOnce(false).setSilent(true)
        if (sticky) prefs(ctx).edit().putBoolean("acked", false).apply()
        if (popup) {
            // the pop-up: a full screen that turns the screen on and stays until you tap OK
            n.setFullScreenIntent(pop, true).setCategory(NotificationCompat.CATEGORY_ALARM)
            // if the app is open already, show it right away too
            try { if (AlertActivity.appVisible) ctx.startActivity(Intent(ctx, AlertActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {}
        }
        if (sticky) {
            // An "ongoing activity": the message stays (it can't be swiped away by accident), and the
            // watch shows a phone icon on the watch face and in recent apps until you tap OK or the
            // phone comes back. Tapping the icon brings the pop-up back.
            try {
                androidx.wear.ongoing.OngoingActivity.Builder(ctx, NOTE_ID, n)
                    .setStaticIcon(R.drawable.ic_phone_off)
                    .setTouchIntent(pop)
                    .setCategory(NotificationCompat.CATEGORY_ALARM)
                    .setStatus(androidx.wear.ongoing.Status.Builder().addTemplate(text).build())
                    .build().apply(ctx)
            } catch (e: Throwable) {}
        }
        try { nm.notify(NOTE_ID, n.build()) } catch (e: SecurityException) { /* messages not allowed: the buzz still happens */ }
    }
    /** you tapped OK: the message and the watch-face icon go away (the phone is still gone, reminders still come) */
    fun ack(ctx: Context) { prefs(ctx).edit().putBoolean("acked", true).apply(); clear(ctx); bump() }
    /** the phone is gone and you haven't tapped OK on the pop-up yet */
    fun unseen(ctx: Context) = connected(ctx) == false && !prefs(ctx).getBoolean("acked", true) && get(ctx, "message") == "popup"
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

/**
 * The watch's Bluetooth link to the phone went down or came up. This is the quickest, surest sign
 * (it doesn't need anything from the phone, and it's the system telling us, so no battery is used
 * waiting). A phone can have two links (Bluetooth classic and Bluetooth LE); it counts as gone only
 * when neither is up.
 */
class BtReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val dev: android.bluetooth.BluetoothDevice = (if (android.os.Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, android.bluetooth.BluetoothDevice::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)) ?: return
        if (!PhoneAlert.isPhone(ctx, dev)) return
        val up = intent.action == android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED
        val link = dev.address + "/" + intent.getIntExtra("android.bluetooth.device.extra.TRANSPORT", -1)
        PhoneAlert.link(ctx, link, up)
        if (up) PhoneAlert.markUp(ctx)
        PhoneAlert.log(ctx, "Bluetooth link ${if (up) "up" else "down"}")
        val r = goAsync()
        Thread {
            try {
                if (up) PhoneAlert.changed(ctx, nearby = true, reachable = true)
                else PhoneAlert.decide(ctx, downAt = System.currentTimeMillis())
            } finally { r.finish() }
        }.start()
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
