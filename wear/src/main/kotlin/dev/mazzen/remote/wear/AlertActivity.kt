package dev.mazzen.remote.wear

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import java.lang.ref.WeakReference

/**
 * The Phone alert pop-up: a full screen that turns the watch screen on when the phone disconnects and
 * stays until you tap OK, so it's what you see when you look at your watch. It closes by itself when
 * the phone comes back.
 *
 * It supports the watch's dim (always-on) mode. Without that, the watch swapped it for the watch face
 * a few seconds after your wrist went down, so if you didn't look right away you never saw it. Now it
 * dims instead and is still there when you look.
 */
class AlertActivity : ComponentActivity() {
    companion object {
        /** the Remote app is on screen (then the pop-up can open directly) */
        @Volatile var appVisible = false
        private var showing: WeakReference<AlertActivity>? = null
        fun close() { showing?.get()?.let { a -> a.runOnUiThread { a.finish() } } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        // bright for the first 20 seconds, then the normal dim mode takes over (and keeps it showing)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.postDelayed({ window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }, 20_000)
        lifecycle.addObserver(androidx.wear.ambient.AmbientLifecycleObserver(this, object : androidx.wear.ambient.AmbientLifecycleObserver.AmbientLifecycleCallback {
            override fun onEnterAmbient(ambientDetails: androidx.wear.ambient.AmbientLifecycleObserver.AmbientDetails) { ambient.value = true }
            override fun onExitAmbient() { ambient.value = false }
        }))
        showing = WeakReference(this)
        setContent { MaterialTheme { AppScaffold { AlertPopup(dim = ambient.value, onOk = { done() }) } } }
    }

    private val ambient = androidx.compose.runtime.mutableStateOf(false)

    private fun done() {
        PhoneAlert.ack(this)
        finish()
    }

    override fun onDestroy() { if (showing?.get() === this) showing = null; super.onDestroy() }
}

@Composable
fun AlertPopup(dim: Boolean = false, onOk: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val v by PhoneAlert.version.collectAsStateWithLifecycle()
    @Suppress("UNUSED_EXPRESSION") v
    val back = PhoneAlert.connected(ctx) == true
    val lost = PhoneAlert.lostAt(ctx)
    val state = androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState()
    ScreenScaffold(
        scrollState = state,
        timeText = {},
        edgeButton = { if (!dim) EdgeButton(onClick = onOk, buttonSize = EdgeButtonSize.Medium) { Text("OK") } },
    ) { pad ->
        androidx.wear.compose.foundation.lazy.TransformingLazyColumn(state = state, contentPadding = pad) {
            item {
                Column(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Icon(painterResource(R.drawable.ic_phone_off), null, modifier = Modifier.size(40.dp),
                        tint = if (dim) androidx.compose.ui.graphics.Color.White else if (back) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                    Text(if (back) "Phone is back" else "Phone disconnected", style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
                    if (lost > 0) Text((if (back) "It was gone since " else "Since ") + PhoneAlert.time(lost),
                        style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!back) Text("Did you leave it behind?", style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
                }
            }
        }
    }
}
