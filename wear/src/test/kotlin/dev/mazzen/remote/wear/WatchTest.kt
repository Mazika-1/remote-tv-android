package dev.mazzen.remote.wear

import android.content.Context
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.core.app.ApplicationProvider
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.protolayout.DeviceParametersBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.renderer.TileRenderer
import androidx.wear.tiles.testing.TestTileClient
import com.github.takahirom.roborazzi.captureRoboImage
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * A fake Vizio TV (plain HTTP on this computer) to check that Play does what the phone app does,
 * and screenshots of the watch screens and the tile: ./gradlew :wear:recordRoborazziDebug
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w228dp-h228dp-small-notlong-round-watch-xhdpi-keyshidden-nonav")
class WatchTest {
    @get:Rule val rule = createComposeRule()
    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()

    // ---- the fake TV
    private lateinit var server: HttpServer
    private val log = mutableListOf<String>()
    private var on = false
    private var current = JSONObject().put("APP_ID", "1").put("NAME_SPACE", 4).put("MESSAGE", JSONObject.NULL)
    private val keyNames = Keys.CODES.entries.associate { (k, v) -> v to k }

    @Before fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val ok = JSONObject().put("STATUS", JSONObject().put("RESULT", "SUCCESS"))
            val path = ex.requestURI.path
            val out = synchronized(log) {
                when {
                    path == "/state/device/power_mode" -> ok.put("ITEMS", org.json.JSONArray().put(JSONObject().put("VALUE", if (on) 1 else 0)))
                    path == "/key_command/" -> {
                        val k = JSONObject(body).getJSONArray("KEYLIST").getJSONObject(0)
                        val name = keyNames[k.getInt("CODESET") to k.getInt("CODE")] ?: "?"
                        log.add("key:$name"); if (name == "pow_on") on = true
                        ok
                    }
                    path == "/app/current" -> ok.put("ITEM", JSONObject().put("VALUE", current))
                    path == "/app/launch" -> {
                        val v = JSONObject(body).getJSONObject("VALUE"); current = v; log.add("launch:${v.getString("APP_ID")}"); ok
                    }
                    else -> ok
                }
            }
            val bytes = out.toString().toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong()); ex.responseBody.use { it.write(bytes) }
        }
        server.executor = Executors.newFixedThreadPool(4)
        server.start()
        Net.testDirect = true
        Store.init(ctx)
        ctx.getSharedPreferences("remote", Context.MODE_PRIVATE).edit().clear().commit()
        Store.save(ctx, sampleConfig(server.address.port))
        Store.setTileCount(ctx, 1)
        Store.setTileShows(ctx, listOf("s1"))
    }
    @After fun stop() { server.stop(0) }

    private fun sampleConfig(port: Int) = JSONObject()
        .put("v", 1).put("patient", false).put("active", "tv1")
        .put("tvs", org.json.JSONArray().put(JSONObject().put("id", "tv1").put("name", "Living Room TV").put("ip", "127.0.0.1").put("port", port).put("authToken", "abc")))
        .put("shows", org.json.JSONArray()
            .put(JSONObject().put("id", "s1").put("name", "The Last of Us").put("service", "HBO Max").put("color", "#4b2bff").put("season", 2).put("episode", 3)
                .put("mode", "steps").put("pauseAtStart", true)
                .put("steps", org.json.JSONArray().put(JSONObject().put("key", "down").put("wait", 400)).put(JSONObject().put("key", "ok").put("wait", 300)))
                .put("app", JSONObject().put("APP_ID", "128").put("NAME_SPACE", 2).put("MESSAGE", JSONObject.NULL)))
            .put(JSONObject().put("id", "s2").put("name", "Star Trek: Strange New Worlds").put("service", "Paramount+").put("color", "#0064ff").put("season", 1).put("episode", 1)
                .put("mode", "open").put("steps", org.json.JSONArray())
                .put("app", JSONObject().put("APP_ID", "37").put("NAME_SPACE", 2).put("MESSAGE", JSONObject.NULL)))
            .put(JSONObject().put("id", "s3").put("name", "Bluey").put("service", "Disney+").put("color", "#113ccf").put("mode", "open")
                .put("app", JSONObject().put("APP_ID", "75").put("NAME_SPACE", 2).put("MESSAGE", JSONObject.NULL))))
        .toString()

    /** run the main thread (where Play's waits are) until [done] or the time is up */
    private fun runUntil(maxMs: Long = 120_000, done: () -> Boolean) {
        val looper = shadowOf(android.os.Looper.getMainLooper())
        var t = 0L
        while (!done() && t < maxMs) { looper.idleFor(java.time.Duration.ofMillis(100)); Thread.sleep(5); t += 100 }
    }

    @Test fun playTurnsOnOpensGoesAndPauses() {
        on = false
        Player.clear()
        Player.play(ctx, Store.config.value.shows.first())
        runUntil { Player.state.value.done }
        println("TV LOG: $log  /  ${Player.state.value}")
        val st = Player.state.value
        assertTrue("finished without a problem: ${st.text}", !st.failed)
        assertTrue("paused at the start", st.paused)
        assertEquals(listOf("key:pow_on", "launch:128", "key:down", "key:ok", "key:pause"), log)
    }

    @Test fun openOnlyShowJustOpensTheApp() {
        on = true
        Player.clear()
        Player.play(ctx, Store.config.value.shows[1])
        runUntil { Player.state.value.done }
        println("TV LOG: $log  /  ${Player.state.value}")
        assertTrue(!Player.state.value.failed)
        assertEquals(listOf("launch:37"), log)
    }

    @Test fun tvNotThere() {
        server.stop(0)
        Player.clear()
        Player.play(ctx, Store.config.value.shows.first())
        runUntil { Player.state.value.done }
        println("STATE: ${Player.state.value}")
        assertTrue(Player.state.value.failed)
        assertTrue(Player.state.value.text, Player.state.value.text.contains("didn't answer"))
    }

    // ---- pictures
    private fun round(content: @androidx.compose.runtime.Composable () -> Unit) {
        rule.setContent { Box(Modifier.fillMaxSize().clip(CircleShape).background(Color.Black)) { MaterialTheme { AppScaffold { content() } } } }
        rule.waitForIdle()
    }
    private fun shot(name: String) { rule.mainClock.advanceTimeBy(1000); rule.onRoot().captureRoboImage("build/shots/$name.png") }

    @Test fun home() { round { HomeScreen({}, {}, {}, {}) }; shot("w1-home") }
    @Test fun remote() { round { RemoteScreen() }; shot("w2-remote") }
    @Test fun more() { round { MoreScreen() }; shot("w3-more") }
    @Test fun settings() { round { SettingsScreen() }; shot("w5-settings") }
    @Test fun playing() {
        on = true
        Player.clear(); Player.play(ctx, Store.config.value.shows.first())
        runUntil { Player.state.value.done }
        round { PlayingScreen({}, {}) }; shot("w4-ready")
    }
    @Test fun notSetUp() { Store.save(ctx, "{}"); round { HomeScreen({}, {}, {}, {}) }; shot("w6-not-set-up") }
    @Test fun tileNotSetUp() { Store.save(ctx, "{}"); drawTile("t3-tile-not-set-up") }

    private fun drawTile(name: String) {
        val client = TestTileClient(RemoteTileService(), Executors.newSingleThreadExecutor())
        val dm = ctx.resources.displayMetrics
        val device = DeviceParametersBuilders.DeviceParameters.Builder()
            .setScreenWidthDp(228).setScreenHeightDp(228).setScreenDensity(dm.density)
            .setScreenShape(DeviceParametersBuilders.SCREEN_SHAPE_ROUND).setDevicePlatform(DeviceParametersBuilders.DEVICE_PLATFORM_WEAR_OS).build()
        fun <T> wait(f: com.google.common.util.concurrent.ListenableFuture<T>): T {
            val end = System.currentTimeMillis() + 15000
            while (!f.isDone && System.currentTimeMillis() < end) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
            return f.get()
        }
        val tile = wait(client.requestTile(RequestBuilders.TileRequest.Builder().setDeviceConfiguration(device).build()))
        val res = wait(client.requestTileResourcesAsync(RequestBuilders.ResourcesRequest.Builder().setVersion(tile.resourcesVersion).setDeviceConfiguration(device).build()))
        val layout = tile.tileTimeline!!.timelineEntries[0].layout!!
        rule.setContent {
            Box(Modifier.fillMaxSize().clip(CircleShape).background(Color.Black)) {
                AndroidView(factory = { c -> FrameLayout(c).also { parent -> TileRenderer(c, Executors.newSingleThreadExecutor()) {}.inflateAsync(layout, res, parent) } }, modifier = Modifier.fillMaxSize())
            }
        }
        repeat(40) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(20) }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/shots/$name.png")
    }
    @Test fun tileOne() = drawTile("t1-tile-one-show")
    @Test fun tileTwo() { Store.setTileCount(ctx, 2); Store.setTileShows(ctx, listOf("s1", "s2")); drawTile("t2-tile-two-shows") }

    // Mute tapped on the tile: goes to the TV without opening the app
    @Test fun tileMute() {
        on = true
        var note: String? = null; var done = false
        Thread { note = kotlinx.coroutines.runBlocking { TileKeys.send(ctx, "mute_toggle") }; done = true }.start()
        runUntil(10_000) { done }
        println("TILE NOTE: $note  LOG: $log")
        assertEquals(listOf("key:mute_toggle"), log)
        assertEquals("Mute sent", note)
    }

    // ---- Phone alert
    private fun vib() = shadowOf(ctx.getSystemService(android.os.VibratorManager::class.java).defaultVibrator)
    private fun notes() = shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java)).allNotifications
    private fun dnd(f: Int) {
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
        shadowOf(nm).setNotificationPolicyAccessGranted(true); nm.setInterruptionFilter(f)
    }
    private fun freshAlert() {
        ctx.getSharedPreferences("phone_alert", Context.MODE_PRIVATE).edit().clear().commit()
        PhoneAlert.set(ctx, "wait", "0")
        dnd(android.app.NotificationManager.INTERRUPTION_FILTER_ALL)
        shadowOf(ctx as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        PhoneAlert.changed(ctx, nearby = true, reachable = true, alert = false)   // phone connected to start with
    }

    @Test fun alertBuzzesAndShowsWhenPhoneGoes() {
        freshAlert()
        PhoneAlert.changed(ctx, nearby = false, reachable = false)
        assertTrue("buzzed", vib().isVibrating)
        assertEquals(false, PhoneAlert.connected(ctx))
        assertEquals("Phone disconnected", notes().single().extras.getString("android.title"))
        // back: message cleared, logged
        PhoneAlert.changed(ctx, nearby = true, reachable = true)
        assertEquals(true, PhoneAlert.connected(ctx))
        assertTrue(notes().isEmpty())
        println("RECENT: " + PhoneAlert.recent(ctx))
        assertTrue(PhoneAlert.recent(ctx).first().second.startsWith("Phone back"))
    }

    @Test fun alertWifiOnlyCountsAsGoneByDefault() {
        freshAlert()
        PhoneAlert.changed(ctx, nearby = false, reachable = true)   // only over WiFi now
        assertEquals(false, PhoneAlert.connected(ctx))
    }

    @Test fun alertNotConnectedAtAllSetting() {
        freshAlert()
        PhoneAlert.set(ctx, "away", "all")
        PhoneAlert.changed(ctx, nearby = false, reachable = true)
        assertEquals("still connected over WiFi", true, PhoneAlert.connected(ctx))
        assertTrue(notes().isEmpty())
    }

    @Test fun alertQuietInDoNotDisturb() {
        freshAlert()
        dnd(android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        PhoneAlert.changed(ctx, nearby = false, reachable = false)
        assertEquals(false, PhoneAlert.connected(ctx))
        assertTrue("no buzz in DND", !vib().isVibrating)
        assertTrue(notes().isEmpty())
    }

    @Test fun alertIgnoresBlips() {
        freshAlert()
        PhoneAlert.set(ctx, "wait", "5")
        val start = System.currentTimeMillis()
        PhoneAlert.changed(ctx, nearby = false, reachable = false, recheck = { true to true })   // back by the time it looks again
        assertTrue(System.currentTimeMillis() - start >= 5000)
        assertEquals(true, PhoneAlert.connected(ctx))
        assertTrue(notes().isEmpty())
    }

    @Test fun alertScreen() {
        freshAlert()
        round { AlertScreen() }; shot("w7-phone-alert")
    }

    @Test fun alertPopup() {
        freshAlert()
        PhoneAlert.changed(ctx, nearby = false, reachable = false)
        round { AlertPopup(onOk = {}) }; shot("w8-popup")
    }
    @Test fun alertNotificationHasPopUp() {
        freshAlert()
        PhoneAlert.changed(ctx, nearby = false, reachable = false)
        assertTrue("full-screen pop-up attached", notes().single().fullScreenIntent != null)
    }
}
