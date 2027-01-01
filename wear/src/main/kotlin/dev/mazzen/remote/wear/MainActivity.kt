package dev.mazzen.remote.wear

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.navigation3.rememberSwipeDismissableSceneStrategy
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    companion object {
        /** what the tile asked for: ("play", show id) or ("screen", "remote") */
        val request = MutableStateFlow<Pair<String, String>?>(null)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        // Only a fresh tap counts. When the watch brings the app back (after it was closed in the
        // background, or from the recent apps), Android hands back the ORIGINAL tile tap, which used
        // to start that show again on its own.
        if (savedInstanceState == null) handle(intent)
        setContent { RemoteApp() }
        lifecycleScope.launch { Store.fetch(this@MainActivity) }
        // Phone alert: learn whether the phone is connected right now (no buzz for this)
        Thread { PhoneAlert.ask(this)?.let { PhoneAlert.changed(this, it.first, it.second, alert = false) } }.start()
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }
    override fun onStart() {
        super.onStart(); Net.hold(this); AlertActivity.appVisible = true
        // the phone went missing and you never saw the pop-up: show it now
        if (PhoneAlert.unseen(this)) try { startActivity(Intent(this, AlertActivity::class.java)) } catch (e: Exception) {}
    }      // WiFi on while the remote is open
    override fun onStop() { super.onStop(); Net.letGo(this); AlertActivity.appVisible = false }

    private fun handle(i: Intent?) {
        i ?: return
        if (i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        i.getStringExtra("play")?.let { request.value = "play" to it; i.removeExtra("play"); return }
        i.getStringExtra("screen")?.let { request.value = "screen" to it; i.removeExtra("screen") }
    }

    /** keep the screen on while Play runs, so you can watch it work */
    fun keepOn(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}

// ---------------------------------------------------------------- screens

sealed interface Key : NavKey
data object Home : Key
data object RemoteKey : Key
data object MoreKey : Key
data object PlayingKey : Key
data object SettingsKey : Key
data object AlertKey : Key

@Composable
fun RemoteApp() {
    val ctx = LocalContext.current
    val back = remember { mutableStateListOf<Key>(Home) }
    LaunchedEffect(Unit) {
        MainActivity.request.collect { r ->
            if (r == null) return@collect
            MainActivity.request.value = null
            when (r.first) {
                "play" -> {
                    val show = Store.config.value.shows.firstOrNull { it.id == r.second }
                    if (show != null) { Player.play(ctx, show); back.clear(); back.add(Home); back.add(PlayingKey) }
                }
                "screen" -> { back.clear(); back.add(Home); back.add(if (r.second == "alert") AlertKey else RemoteKey) }
            }
        }
    }
    MaterialTheme {
        AppScaffold {
            NavDisplay(
                backStack = back,
                onBack = { if (back.size > 1) back.removeAt(back.lastIndex) },
                sceneStrategies = listOf(rememberSwipeDismissableSceneStrategy()),
                entryProvider = entryProvider {
                    entry<Home> {
                        HomeScreen(
                            onRemote = { back.add(RemoteKey) }, onMore = { back.add(MoreKey) }, onSettings = { back.add(SettingsKey) },
                            onAlert = { back.add(AlertKey) },
                            onPlay = { s -> Player.play(ctx, s); back.add(PlayingKey) },
                        )
                    }
                    entry<RemoteKey> { RemoteScreen() }
                    entry<MoreKey> { MoreScreen() }
                    entry<PlayingKey> { PlayingScreen(onRemote = { back.removeAt(back.lastIndex); back.add(RemoteKey) }, onDone = { if (back.lastOrNull() == PlayingKey) back.removeAt(back.lastIndex) }) }
                    entry<SettingsKey> { SettingsScreen() }
                    entry<AlertKey> { AlertScreen() }
                },
            )
        }
    }
}

@Composable
fun rememberBuzz(): () -> Unit {
    val h = LocalHapticFeedback.current
    return remember(h) { { h.performHapticFeedback(HapticFeedbackType.TextHandleMove) } }
}

@Composable
fun HomeScreen(onRemote: () -> Unit, onMore: () -> Unit, onSettings: () -> Unit, onPlay: (Show) -> Unit, onAlert: () -> Unit = {}) {
    val ctx = LocalContext.current
    val c by Store.config.collectAsStateWithLifecycle()
    val state = rememberTransformingLazyColumnState()
    val scope = rememberCoroutineScope()
    ScreenScaffold(scrollState = state) { pad ->
        TransformingLazyColumn(state = state, contentPadding = pad) {
            item(key = "head") {
                ListHeader { Text(c.tv?.name ?: "TV Remote", maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
            if (!c.ready) {
                item(key = "setup") {
                    Text("Open the Remote app on your phone once. Your TV and shows copy over to the watch.",
                        style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp))
                }
                item(key = "check") {
                    Button(onClick = { scope.launch { Store.fetch(ctx) } }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.filledTonalButtonColors(),
                        label = { Text("Check again") })
                }
                return@TransformingLazyColumn
            }
            item(key = "remote") {
                Button(onClick = onRemote, modifier = Modifier.fillMaxWidth(),
                    icon = { Icon(painterResource(R.drawable.ic_remote), null) }, label = { Text("Remote") })
            }
            items(c.shows, key = { it.id }) { s ->
                val bg = Color(s.color)
                val light = (bg.red * 0.299f + bg.green * 0.587f + bg.blue * 0.114f) > 0.67f
                Button(onClick = { onPlay(s) }, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = bg, contentColor = if (light) Color.Black else Color.White,
                        secondaryContentColor = if (light) Color.Black.copy(alpha = 0.75f) else Color.White.copy(alpha = 0.8f), iconColor = if (light) Color.Black else Color.White),
                    icon = { Icon(painterResource(R.drawable.ic_play), "Play") },
                    label = { Text(s.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    secondaryLabel = { Text("${s.service} · S${s.season} E${s.episode}", maxLines = 1) })
            }
            item(key = "more") {
                Button(onClick = onMore, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.filledTonalButtonColors(),
                    icon = { Icon(painterResource(R.drawable.ic_vol_up), null) }, label = { Text("Volume & more") })
            }
            item(key = "alert") {
                Button(onClick = onAlert, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.filledTonalButtonColors(),
                    icon = { Icon(painterResource(R.drawable.ic_phone_off), null) }, label = { Text("Phone alert") },
                    secondaryLabel = { Text(if (PhoneAlert.get(ctx, "on") == "1") "Buzzes if your phone disconnects" else "Off") })
            }
            item(key = "settings") {
                Button(onClick = onSettings, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.outlinedButtonColors(),
                    border = ButtonDefaults.outlinedButtonBorder(enabled = true),
                    icon = { Icon(painterResource(R.drawable.ic_settings), null) }, label = { Text("Settings") })
            }
        }
    }
}

/** sends remote buttons to the TV and keeps track of whether it's answering */
class Presser(private val ctx: android.content.Context, private val scope: kotlinx.coroutines.CoroutineScope) {
    var problem by mutableStateOf<String?>(null)
    var connecting by mutableStateOf(false)
    fun press(key: String) {
        val tv = Store.config.value.tv ?: run { problem = "Open Remote on your phone first"; return }
        scope.launch {
            val slow = launch { delay(900); connecting = true }
            val r = TvClient(ctx, tv).key(key)
            slow.cancel(); connecting = false
            problem = when {
                r.ok -> null
                r.error == "wifi" -> "Can't reach the TV (no WiFi or phone). Tap to try again"
                !r.reached -> "${tv.name} isn't answering. Is it plugged in?"
                r.authBad -> "Pair the TV again in the phone app"
                else -> null
            }
        }
    }
    /** wake the connection when the remote opens, so the first press is quick */
    fun warm() {
        val tv = Store.config.value.tv ?: return
        scope.launch { Relay.warm(ctx) }
        scope.launch {
            connecting = true
            val (r, _) = TvClient(ctx, tv).powerOn(3000)
            connecting = false
            problem = when { r.error == "wifi" -> "Watch isn't on WiFi"; !r.reached -> "${tv.name} isn't answering"; else -> null }
        }
    }
}

/**
 * The remote: arrows around OK, Back and Home at the top, Mute and Power at the bottom.
 * Turn the crown (or the bezel) to change the volume.
 */
@Composable
fun RemoteScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val p = remember { Presser(ctx, scope) }
    val buzz = rememberBuzz()
    val c by Store.config.collectAsStateWithLifecycle()
    var vol by remember { mutableStateOf<String?>(null) }
    var crown by remember { mutableFloatStateOf(0f) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus(); p.warm() }
    LaunchedEffect(vol) { if (vol != null) { delay(1200); vol = null } }
    fun press(k: String) { buzz(); p.press(k) }

    ScreenScaffold(timeText = {}) {
        Box(
            Modifier.fillMaxSize()
                .onRotaryScrollEvent { e ->
                    crown += e.verticalScrollPixels
                    val step = 48f
                    while (crown >= step) { crown -= step; press("vol_up"); vol = "Volume +" }
                    while (crown <= -step) { crown += step; press("vol_down"); vol = "Volume -" }
                    true
                }
                .focusRequester(focus).focusable(),
            contentAlignment = Alignment.Center,
        ) {
            val arrow = Modifier.size(48.dp)
            val d = 60.dp
            FilledIconButton(onClick = { press("ok") }, modifier = Modifier.size(62.dp)) { Text("OK", style = MaterialTheme.typography.titleMedium) }
            FilledTonalIconButton(onClick = { press("up") }, modifier = arrow.offset(y = -d)) { Icon(painterResource(R.drawable.ic_up), "Up") }
            FilledTonalIconButton(onClick = { press("down") }, modifier = arrow.offset(y = d)) { Icon(painterResource(R.drawable.ic_down), "Down") }
            FilledTonalIconButton(onClick = { press("left") }, modifier = arrow.offset(x = -d)) { Icon(painterResource(R.drawable.ic_left), "Left") }
            FilledTonalIconButton(onClick = { press("right") }, modifier = arrow.offset(x = d)) { Icon(painterResource(R.drawable.ic_right), "Right") }
            val corner = Modifier.size(38.dp)
            val k = 58.dp
            IconButton(onClick = { press("back") }, modifier = corner.offset(x = -k, y = -k)) { Icon(painterResource(R.drawable.ic_back), "Back") }
            IconButton(onClick = { press("home") }, modifier = corner.offset(x = k, y = -k)) { Icon(painterResource(R.drawable.ic_home), "Home") }
            // mute (OK already plays and pauses in most apps; Play and Pause are on "Volume & more")
            IconButton(onClick = { press("mute_toggle") }, modifier = corner.offset(x = -k, y = k)) {
                Icon(painterResource(R.drawable.ic_mute), "Mute")
            }
            IconButton(onClick = { press("pow_toggle") }, modifier = corner.offset(x = k, y = k),
                colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                Icon(painterResource(R.drawable.ic_power), "Power")
            }
            // what's going on: volume, connecting, or a problem
            val line = vol ?: p.problem ?: if (p.connecting) "Connecting…" else c.tv?.name
            if (line != null) Text(line, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (p.problem != null && vol == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp, start = 52.dp, end = 52.dp))
            Text("Crown: volume", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp), maxLines = 1)
        }
    }
}

/** the rest of the buttons */
@Composable
fun MoreScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val p = remember { Presser(ctx, scope) }
    val buzz = rememberBuzz()
    val state = rememberTransformingLazyColumnState()
    fun press(k: String) { buzz(); p.press(k) }
    @Composable fun Btn(key: String, icon: Int, label: String) {
        FilledTonalIconButton(onClick = { press(key) }, modifier = Modifier.size(46.dp)) { Icon(painterResource(icon), label) }
    }
    @Composable fun Line(vararg b: Triple<String, Int, String>) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) { b.forEach { Btn(it.first, it.second, it.third) } }
    }
    ScreenScaffold(scrollState = state) { pad ->
        TransformingLazyColumn(state = state, contentPadding = pad, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item { ListHeader { Text(p.problem ?: "Volume & more", maxLines = 1) } }
            item { Line(Triple("vol_down", R.drawable.ic_vol_down, "Volume down"), Triple("mute_toggle", R.drawable.ic_mute, "Mute"), Triple("vol_up", R.drawable.ic_vol_up, "Volume up")) }
            item { Line(Triple("rewind", R.drawable.ic_rewind, "Rewind"), Triple("play", R.drawable.ic_play, "Play"), Triple("pause", R.drawable.ic_pause, "Pause"), Triple("ffwd", R.drawable.ic_ffwd, "Fast forward")) }
            item { Line(Triple("input_next", R.drawable.ic_input, "Input"), Triple("menu", R.drawable.ic_menu, "Menu"), Triple("exit", R.drawable.ic_close, "Exit")) }
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
                    Button(onClick = { press("pow_on") }, colors = ButtonDefaults.filledTonalButtonColors(), label = { Text("TV on") })
                    Button(onClick = { press("pow_off") }, colors = ButtonDefaults.filledTonalButtonColors(), label = { Text("TV off") })
                }
            }
        }
    }
}

/** Play, step by step, then a play/pause button once the show is cued up */
@Composable
fun PlayingScreen(onRemote: () -> Unit, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val st by Player.state.collectAsStateWithLifecycle()
    val buzz = rememberBuzz()
    val act = ctx as? MainActivity
    LaunchedEffect(st.running) { act?.keepOn(st.running); if (!st.running && st.done) buzz() }
    val state = rememberTransformingLazyColumnState()
    ScreenScaffold(
        scrollState = state,
        edgeButton = {
            when {
                // Stop: go straight to the remote to finish by hand
                st.running -> EdgeButton(onClick = { Player.stop(); onRemote() }, buttonSize = EdgeButtonSize.Medium, colors = ButtonDefaults.filledTonalButtonColors()) { Text("Stop") }
                st.failed && st.show != null -> EdgeButton(onClick = { Player.play(ctx, st.show!!) }, buttonSize = EdgeButtonSize.Medium) { Text("Try again") }
                else -> EdgeButton(onClick = onRemote, buttonSize = EdgeButtonSize.Medium) { Text("Remote") }
            }
        },
    ) { pad ->
        TransformingLazyColumn(state = state, contentPadding = pad) {
            item(key = "all") {
                Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(st.show?.name ?: "", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                    when {
                        st.running -> {
                            CircularProgressIndicator(modifier = Modifier.padding(top = 8.dp).size(34.dp))
                            if (st.steps > 0) Text("${st.step} of ${st.steps}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        st.done && st.show != null && !st.failed && (st.paused || st.text.startsWith("Enjoy")) -> {
                            FilledIconButton(onClick = { buzz(); Player.togglePause(ctx) }, modifier = Modifier.padding(top = 6.dp).size(52.dp)) {
                                Icon(painterResource(if (st.paused) R.drawable.ic_play else R.drawable.ic_pause), if (st.paused) "Play" else "Pause")
                            }
                        }
                    }
                    Text(st.text, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                        color = if (st.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(top = 6.dp))
                }
            }
        }
    }
}

@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    val c by Store.config.collectAsStateWithLifecycle()
    val picked by Store.tileShows.collectAsStateWithLifecycle()
    val count by Store.tileCount.collectAsStateWithLifecycle()
    val state = rememberTransformingLazyColumnState()
    val scope = rememberCoroutineScope()
    val onTile = Store.tileShowList(c).map { it.id }
    ScreenScaffold(scrollState = state) { pad ->
        TransformingLazyColumn(state = state, contentPadding = pad) {
            item(key = "count") {
                Button(onClick = { Store.setTileCount(ctx, if (count == 1) 2 else 1) }, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.filledTonalButtonColors(),
                    label = { Text("Shows on tile: $count") }, secondaryLabel = { Text("Tap for ${if (count == 1) 2 else 1}") })
            }
            item(key = "h1") { ListHeader { Text(if (count == 1) "Tile show" else "Tile shows (pick 2)") } }
            if (c.shows.isEmpty()) item(key = "none") {
                Text("Add shows in the phone app.", style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            }
            items(c.shows, key = { "s" + it.id }) { s ->
                val on = s.id in onTile
                Button(
                    onClick = {
                        val now = (picked ?: onTile).toMutableList()
                        if (on) now.remove(s.id) else { now.add(s.id); while (now.size > count) now.removeAt(0) }
                        Store.setTileShows(ctx, now)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = if (on) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
                    icon = if (on) { { Icon(painterResource(R.drawable.ic_check), "On the tile") } } else null,
                    label = { Text(s.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    secondaryLabel = { Text(s.how, maxLines = 1) },
                )
            }
            if (c.tvs.size > 1) {
                item(key = "h2") { ListHeader { Text("TV") } }
                items(c.tvs, key = { "t" + it.id }) { t ->
                    val on = t.id == c.tv?.id
                    Button(onClick = { Store.pickTv(ctx, t.id) }, modifier = Modifier.fillMaxWidth(),
                        colors = if (on) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
                        icon = { Icon(painterResource(R.drawable.ic_tv), null) }, label = { Text(t.name, maxLines = 1) })
                }
            }
            item(key = "last") {
                val last = ctx.getSharedPreferences("remote", android.content.Context.MODE_PRIVATE).getString("lastPlay", null)
                if (last != null) Text("Last Play from the watch: $last", style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth().padding(8.dp))
            }
            item(key = "h3") { ListHeader { Text("From your phone") } }
            item(key = "when") {
                Text(if (c.received > 0) "Last copied " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(c.received)) else "Not copied yet",
                    style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp))
            }
            item(key = "fetch") {
                Button(onClick = { scope.launch { Store.fetch(ctx) } }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.filledTonalButtonColors(),
                    label = { Text("Copy again") }, secondaryLabel = { Text("Open Remote on the phone first") })
            }
        }
    }
}

/**
 * Phone alert settings: tap a setting to go to its next choice (the buzz ones play so you can feel
 * them), plus whether the phone is connected now, a Try it button, and what happened recently.
 */
@Composable
fun AlertScreen() {
    val ctx = LocalContext.current
    val v by PhoneAlert.version.collectAsStateWithLifecycle()
    val state = rememberTransformingLazyColumnState()
    var canMessage by remember { mutableStateOf(androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED) }
    var canBt by remember { mutableStateOf(PhoneAlert.canBluetooth(ctx)) }
    var canPop by remember { mutableStateOf(PhoneAlert.canPopUp(ctx)) }
    val askAll = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) { r ->
        canBt = PhoneAlert.canBluetooth(ctx)
        canMessage = r[android.Manifest.permission.POST_NOTIFICATIONS] ?: canMessage
    }
    val ask: (String) -> Unit = { askAll.launch(arrayOf(it)) }
    val wanted = buildList {
        if (android.os.Build.VERSION.SDK_INT >= 31 && !canBt) add(android.Manifest.permission.BLUETOOTH_CONNECT)
        if (android.os.Build.VERSION.SDK_INT >= 33 && !canMessage) add(android.Manifest.permission.POST_NOTIFICATIONS)
    }
    LaunchedEffect(Unit) { if (wanted.isNotEmpty() && PhoneAlert.get(ctx, "on") == "1") askAll.launch(wanted.toTypedArray()) }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) { canPop = PhoneAlert.canPopUp(ctx); canBt = PhoneAlert.canBluetooth(ctx); onPauseOrDispose { } }
    var phone by remember { mutableStateOf<Pair<Boolean, Boolean>?>(null) }
    var checked by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { PhoneAlert.ask(ctx) }
        phone = r; checked = true
        r?.let { PhoneAlert.changed(ctx, it.first, it.second, alert = false) }
    }
    val on = PhoneAlert.get(ctx, "on") == "1"
    ScreenScaffold(scrollState = state) { pad ->
        TransformingLazyColumn(state = state, contentPadding = pad) {
            item(key = "h") { ListHeader { Text("Phone alert") } }
            item(key = "status") {
                @Suppress("UNUSED_EXPRESSION") v
                val p = phone
                val text = when {
                    !checked -> "Checking your phone…"
                    p == null -> "Couldn't check right now"
                    p.first -> "Your phone is connected"
                    p.second -> "Phone reachable over WiFi only"
                    else -> "Phone not connected right now"
                }
                Text(text, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                    color = if (p?.first == true) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp))
            }
            items(PhoneAlert.CHOICES, key = { it.key }) { c ->
                @Suppress("UNUSED_EXPRESSION") v
                if (c.key != "on" && !on) return@items
                if (c.key == "remindMax" && PhoneAlert.get(ctx, "remind") == "0") return@items
                Button(
                    onClick = {
                        val now = PhoneAlert.next(ctx, c)
                        if (c.key == "pattern" || c.key == "strength" || c.key == "repeat")
                            PhoneAlert.buzz(ctx, PhoneAlert.get(ctx, "pattern"), PhoneAlert.get(ctx, "repeat").toInt())
                        if (c.key == "on" && now == "1" && wanted.isNotEmpty()) askAll.launch(wanted.toTypedArray())
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = if (c.key == "on" && on) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
                    label = { Text(c.label, maxLines = 2) },
                    secondaryLabel = { Text(PhoneAlert.words(ctx, c), maxLines = 2) },
                )
            }
            if (on) item(key = "try") {
                Button(onClick = { PhoneAlert.buzz(ctx, PhoneAlert.get(ctx, "pattern"), PhoneAlert.get(ctx, "repeat").toInt()) },
                    modifier = Modifier.fillMaxWidth(), icon = { Icon(painterResource(R.drawable.ic_play), null) },
                    label = { Text("Try the buzz") })
            }
            if (on && !canBt) item(key = "permBt") {
                Button(onClick = { ask(android.Manifest.permission.BLUETOOTH_CONNECT) }, modifier = Modifier.fillMaxWidth(),
                    label = { Text("Allow Nearby devices") },
                    secondaryLabel = { Text("Needed to notice the phone leaving") })
            }
            if (on && !canMessage && android.os.Build.VERSION.SDK_INT >= 33) item(key = "perm") {
                Button(onClick = { ask(android.Manifest.permission.POST_NOTIFICATIONS) }, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.filledTonalButtonColors(), label = { Text("Allow the message") },
                    secondaryLabel = { Text("The buzz works either way") })
            }
            if (on && canMessage && !canPop && PhoneAlert.get(ctx, "message") == "popup") item(key = "permPop") {
                Button(onClick = {
                    try { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, android.net.Uri.parse("package:" + ctx.packageName))) }
                    catch (e: Exception) { try { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName))) } catch (e2: Exception) {} }
                }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.filledTonalButtonColors(),
                    label = { Text("Allow the pop-up") }, secondaryLabel = { Text("Lets it fill the screen") })
            }
            if (on) item(key = "face") {
                Text("Tip: add \"Phone\" to your watch face (touch and hold the face, Edit, then a spot). It shows when your phone left.",
                    style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp))
            }
            if (on) item(key = "quiet") {
                @Suppress("UNUSED_EXPRESSION") v
                val why = PhoneAlert.quietReason(ctx)
                if (why != null) Text("Quiet right now: $why", style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth().padding(6.dp))
            }
            item(key = "hr") { ListHeader { Text("Recent") } }
            val recent = PhoneAlert.recent(ctx)
            if (recent.isEmpty()) item(key = "none") {
                Text("Nothing yet", style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            }
            items(recent.take(10), key = { "r" + it.first }) { (at, what) ->
                Text("${PhoneAlert.time(at)}  $what", style = MaterialTheme.typography.bodySmall, maxLines = 2,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp))
            }
        }
    }
}
