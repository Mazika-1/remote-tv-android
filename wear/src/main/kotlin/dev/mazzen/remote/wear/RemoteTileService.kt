package dev.mazzen.remote.wear

import android.content.Context
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.weight
import androidx.wear.protolayout.material3.buttonGroup
import androidx.wear.protolayout.modifiers.loadAction
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.LayoutElementBuilders.LayoutElement
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.protolayout.layout.androidImageResource
import androidx.wear.protolayout.layout.imageResource
import androidx.wear.protolayout.layout.spacer
import androidx.wear.protolayout.material3.ButtonColors
import androidx.wear.protolayout.material3.ButtonDefaults.filledTonalButtonColors
import androidx.wear.protolayout.material3.MaterialScope
import androidx.wear.protolayout.material3.Typography
import androidx.wear.protolayout.material3.button
import androidx.wear.protolayout.material3.createMaterialScope
import androidx.wear.protolayout.material3.icon
import androidx.wear.protolayout.material3.primaryLayout
import androidx.wear.protolayout.material3.text
import androidx.wear.protolayout.material3.textEdgeButton
import androidx.wear.protolayout.material3.ColorScheme
import androidx.wear.protolayout.modifiers.clickable
import androidx.wear.protolayout.types.LayoutColor
import androidx.wear.protolayout.types.dp
import androidx.wear.protolayout.types.layoutString
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders.Tile
import androidx.wear.tiles.TileService
import androidx.wear.tiles.tile
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.guava.future
import kotlin.time.Duration.Companion.hours

/**
 * The tile: the show you pick (Settings; 2 shows if you set "Shows on tile: 2") that plays with one tap
 * (the watch turns the TV on, opens the app and goes to the episode), Mute and OK buttons that work
 * right from the tile, and a Remote button at the bottom for the full remote, other shows and settings.
 */
class RemoteTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<Tile> = scope.future {
        val ctx = this@RemoteTileService
        Store.init(ctx)
        // Mute or OK tapped on the tile: send it to the TV right here (no app), then say how it went
        var note: String? = null
        val clicked = requestParams.currentState.lastClickableId
        if (clicked.startsWith("key:")) note = TileKeys.send(ctx, clicked.removePrefix("key:"))
        val m = createMaterialScope(ctx, requestParams.deviceConfiguration, true, ColorScheme(), requestParams.scope)
        tile(TimelineBuilders.Timeline.fromLayoutElement(m.remoteLayout(ctx, Store.config.value, note)), 12.hours)
    }

    override fun onTileResourcesRequest(requestParams: RequestBuilders.ResourcesRequest): ListenableFuture<ResourceBuilders.Resources> =
        Futures.immediateFuture(ResourceBuilders.Resources.Builder().setVersion(requestParams.version).build())
}

/** Mute and OK from the tile: sent from a scope that outlives the tile request, so a slow WiFi start still gets there */
object TileKeys {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    suspend fun send(ctx: Context, key: String): String? {
        val tv = Store.config.value.tv ?: return null
        val job = scope.async { TvClient(ctx.applicationContext, tv).key(key) }
        Net.letGo(ctx.applicationContext)   // keep WiFi a minute for the next tap, then let it go
        val r = withTimeoutOrNull(3500) { job.await() } ?: return "Sending…"
        val what = if (key == "mute_toggle") "Mute" else "OK"
        return when {
            r.ok -> "$what sent"
            r.error == "wifi" -> "No WiFi on watch"
            !r.reached -> "TV not answering"
            else -> "Didn't work"
        }
    }
}

fun MaterialScope.remoteLayout(ctx: Context, c: Config, note: String? = null): LayoutElement {
    val openRemote = clickable(launch(ctx, "screen" to "remote"), "remote")
    val openApp = clickable(launch(ctx), "app")
    val shows = Store.tileShowList(c)
    val title = note ?: c.tv?.name ?: "TV Remote"
    return primaryLayout(
        titleSlot = { text(title.layoutString, maxLines = 1) },
        mainSlot = {
            when {
                !c.ready -> button(
                    onClick = openApp, width = expand(), height = expand(), colors = filledTonalButtonColors(),
                    iconContent = { icon(imageResource(androidImageResource(R.drawable.ic_tv))) },
                    labelContent = { text("Set up".layoutString, typography = Typography.TITLE_SMALL) },
                    secondaryLabelContent = { text("Open Remote on your phone".layoutString, maxLines = 2) },
                )
                shows.isEmpty() -> button(
                    onClick = openRemote, width = expand(), height = expand(), colors = filledTonalButtonColors(),
                    iconContent = { icon(imageResource(androidImageResource(R.drawable.ic_remote))) },
                    labelContent = { text("Remote".layoutString, typography = Typography.TITLE_SMALL) },
                    secondaryLabelContent = { text("Add shows in the phone app".layoutString, maxLines = 2) },
                )
                else -> {
                    // the show(s), then Mute and OK underneath
                    val col = LayoutElementBuilders.Column.Builder().setWidth(expand()).setHeight(expand())
                    val showCol = LayoutElementBuilders.Column.Builder().setWidth(expand()).setHeight(weight(1f))
                    shows.forEachIndexed { i, s ->
                        if (i > 0) showCol.addContent(spacer(height = 3f.dp))
                        showCol.addContent(showButton(ctx, s, shows.size))
                    }
                    col.addContent(showCol.build())
                    col.addContent(spacer(height = 4f.dp))
                    col.addContent(buttonGroup(width = expand(), height = dp(if (shows.size > 1) 34f else 40f), spacing = 4f) {
                        buttonGroupItem { button(onClick = clickable(loadAction(), "key:mute_toggle"), width = expand(), height = expand(),
                            colors = filledTonalButtonColors(), labelContent = { text("Mute".layoutString) }) }
                        buttonGroupItem { button(onClick = clickable(loadAction(), "key:ok"), width = expand(), height = expand(),
                            labelContent = { text("OK".layoutString) }) }
                    })
                    col.build()
                }
            }
        },
        bottomSlot = if (c.ready) { { textEdgeButton(onClick = openRemote, labelContent = { text("Remote".layoutString) }) } } else null,
    )
}

/** one show: its name and its app, in the app's color; tap = Play */
private fun MaterialScope.showButton(ctx: Context, s: Show, count: Int): LayoutElement {
    val bg = LayoutColor(s.color.toInt())
    val light = isLight(s.color)
    val fg = LayoutColor(if (light) 0xFF111111.toInt() else 0xFFFFFFFF.toInt())
    val sub = LayoutColor(if (light) 0xCC111111.toInt() else 0xCCFFFFFF.toInt())
    return button(
        onClick = clickable(launch(ctx, "play" to s.id), "play:" + s.id),
        width = expand(), height = expand(),
        colors = ButtonColors(bg, fg, fg, sub),
        iconContent = { icon(imageResource(androidImageResource(R.drawable.ic_play))) },
        labelContent = { text(s.name.layoutString, maxLines = 1) },
        secondaryLabelContent = if (count == 1) { { text(s.service.layoutString, maxLines = 1) } } else null,
    )
}

private fun isLight(c: Long): Boolean {
    val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
    return (0.299 * r + 0.587 * g + 0.114 * b) > 170
}

private fun launch(ctx: Context, vararg extras: Pair<String, String>): ActionBuilders.LaunchAction {
    val a = ActionBuilders.AndroidActivity.Builder().setPackageName(ctx.packageName).setClassName(MainActivity::class.java.name)
    extras.forEach { (k, v) -> a.addKeyToExtraMapping(k, ActionBuilders.AndroidStringExtra.Builder().setValue(v).build()) }
    return ActionBuilders.LaunchAction.Builder().setAndroidActivity(a.build()).build()
}
