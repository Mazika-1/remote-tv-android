package dev.mazzen.remote.wear

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** What Play is doing right now (shown on the watch while it runs). */
data class PlayState(
    val show: Show? = null,
    val running: Boolean = false,
    val text: String = "",
    val step: Int = 0, val steps: Int = 0,
    val done: Boolean = false,
    val failed: Boolean = false,
    val paused: Boolean = false,    // cued up and paused at the start
)

/**
 * Play, the same way the phone app does it: turn the TV on (and wait for it to settle), open the
 * show's app fresh (again if the TV bounces back to its home screen), repeat the recorded steps, and
 * pause at the start. A show set to "cast from your phone" just opens its app here (the watch can't cast).
 */
object Player {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private val _state = MutableStateFlow(PlayState())
    val state: StateFlow<PlayState> get() = _state

    fun play(ctx: Context, show: Show) {
        if (_state.value.running) return
        // remembered so Settings can show what started last, and when
        ctx.getSharedPreferences("remote", Context.MODE_PRIVATE).edit()
            .putString("lastPlay", show.name + " at " + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date())).apply()
        val c = Store.config.value
        val tv = c.tv ?: run { _state.value = PlayState(show, text = "Open Remote on your phone once to copy your TV here.", done = true, failed = true); return }
        job = scope.launch {
            if (!Net.testDirect) Net.hold(ctx)
            try { run(ctx, TvClient(ctx, tv), tv, show, c) }
            finally { if (!Net.testDirect) Net.letGo(ctx) }
        }
    }

    fun stop() {
        job?.cancel(); job = null
        _state.value = _state.value.copy(running = false, done = true, failed = true, text = "Stopped")
    }

    fun clear() { if (!_state.value.running) _state.value = PlayState() }

    /** the play/pause button after a show is cued up */
    fun togglePause(ctx: Context) {
        val tv = Store.config.value.tv ?: return
        val s = _state.value
        scope.launch {
            val r = TvClient(ctx, tv).key(if (s.paused) "play" else "pause")
            if (r.ok) _state.value = _state.value.copy(paused = !s.paused)
        }
    }

    private fun status(show: Show, text: String, step: Int = 0, steps: Int = 0) {
        _state.value = PlayState(show, running = true, text = text, step = step, steps = steps)
    }
    private fun fail(show: Show, text: String) { _state.value = PlayState(show, text = text, done = true, failed = true) }

    private suspend fun run(ctx: Context, t: TvClient, tv: Tv, show: Show, c: Config) {
        val app = show.app ?: return fail(show, "Pick ${show.service}'s app in the phone app first.")
        status(show, "Connecting to ${tv.name}…")

        // 1. turned on?
        var (power, on) = t.powerOn(4000)
        if (!power.reached) return fail(show, "${tv.name} didn't answer, even through the phone. Is it plugged in? If it's off, turn on Quick Start on the TV (Menu > System > Power Mode).")
        if (power.authBad) return fail(show, "${tv.name} doesn't recognise this remote any more. Pair it again in the phone app.")
        val wasOff = on == false
        if (wasOff) {
            status(show, "Turning on ${tv.name}…")
            t.key("pow_on")
            for (i in 0 until 20) { delay(1000); if (t.powerOn(2000).second == true) break }
            // the TV's home screen loads and grabs the screen; wait until it has settled
            status(show, "Waiting for the TV to finish starting…")
            var prev: AppRef? = null; var settled = 0
            for (j in 0 until 15) {
                if (settled >= 2) break
                delay(1000)
                val cur = t.currentApp()
                settled = if (cur != null && Apps.same(cur, prev)) settled + 1 else 0
                prev = cur
            }
            delay(2000)
        }

        // 2. open the app fresh, and make sure it stays open
        val launchApp = if (show.message != null) app.copy(message = show.message) else app
        val opened = openApp(t, launchApp, show, c)
        if (!opened) return fail(show, "${show.service} kept closing straight after opening. Try again in a few seconds.")

        // 3. the recorded steps, then pause at the start
        val steps = show.steps
        if (steps.isNotEmpty() || show.message != null) {
            val f = if (c.patient) 1.6 else 1.15
            for ((i, st) in steps.withIndex()) {
                status(show, "Going to ${show.name}…", i + 1, steps.size)
                var wait = (st.wait * f + 250).toLong().coerceIn(500, 25000)
                if (i == 0 && wasOff) wait += 2500   // apps load slower right after the TV wakes
                delay(wait)
                t.key(st.key)
            }
            if (show.pauseAtStart) {
                status(show, "Pausing at the start…")
                delay(if (show.message != null) 9000 else 2500)
                t.key("pause")
                _state.value = PlayState(show, text = "${show.name} is ready. Tap play when you're settled.", done = true, paused = true)
            } else {
                _state.value = PlayState(show, text = "Enjoy ${show.name}!", done = true)
            }
        } else {
            _state.value = PlayState(show, text = "${show.service} is open on ${tv.name}.", done = true)
        }
    }

    /** opens the app; success = the TV left its home screen and stayed out for 4 seconds (up to 3 tries) */
    private suspend fun openApp(t: TvClient, app: AppRef, show: Show, c: Config): Boolean {
        var before = t.currentApp()
        if (Apps.isApp(before, app, c.aliases)) {
            status(show, "Restarting ${show.service}…")
            t.key("exit")
            for (w in 0 until 6) { delay(700); before = t.currentApp(); if (!Apps.isApp(before, app, c.aliases)) break }
            delay(1500)
        }
        for (attempt in 1..3) {
            status(show, if (attempt == 1) "Opening ${show.service}…" else "Opening ${show.service} again (try $attempt)…")
            val r = t.launch(app)
            if (!r.ok) return false
            var since = 0L; var inApp = false; var bounced = false; var unknown = 0
            val start = System.currentTimeMillis()
            while (System.currentTimeMillis() - start < 15000 && scope.isActive) {
                delay(700)
                val cur = t.currentApp()
                if (cur == null) { unknown++; continue }
                if (!inApp && before != null && Apps.same(cur, before) && !Apps.isApp(cur, app, c.aliases) && System.currentTimeMillis() - start < 3000) continue
                if (Apps.isApp(cur, app, c.aliases) || !Apps.isHome(cur)) {
                    if (!inApp) { inApp = true; since = System.currentTimeMillis() }
                    if (System.currentTimeMillis() - since >= 4000) return true
                } else if (inApp) { bounced = true; break }
            }
            if (!bounced && !inApp && unknown > 5) return true
            if (!bounced && attempt >= 2) return true
            delay(2000)
        }
        return false
    }
}
