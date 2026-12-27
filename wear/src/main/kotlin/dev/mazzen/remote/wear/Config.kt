package dev.mazzen.remote.wear

import android.content.Context
import android.content.SharedPreferences
import androidx.wear.tiles.TileService
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.tasks.await
import org.json.JSONArray
import org.json.JSONObject

/** A TV paired in the phone app (the watch uses the same pairing code). */
data class Tv(val id: String, val name: String, val ip: String, val port: Int, val authToken: String)

/** How the TV opens a streaming app (Vizio's own launch codes, from the phone app). */
data class AppRef(val appId: String, val nameSpace: Int, val message: String?)

/** One recorded button press on the way to a show: the key, and how long to wait before it. */
data class Step(val key: String, val wait: Long)

data class Show(
    val id: String, val name: String, val service: String, val color: Long,
    val season: Int, val episode: Int,
    val mode: String,               // cast | steps | open
    val steps: List<Step>,
    val message: String?,           // a direct link the app accepts (Netflix), instead of steps
    val pauseAtStart: Boolean,
    val app: AppRef?,
) {
    /** what Play does on the watch, in a few words */
    val how: String get() = when {
        app == null -> "Pick the app on your phone first"
        mode == "steps" && (steps.isNotEmpty() || message != null) -> "Goes to the episode"
        else -> "Opens $service"
    }
}

data class Config(
    val tvs: List<Tv> = emptyList(),
    val active: String? = null,
    val shows: List<Show> = emptyList(),
    val patient: Boolean = false,
    val aliases: Map<String, List<String>> = emptyMap(),   // app -> other ids it reports while running
    val received: Long = 0,
) {
    val tv: Tv? get() = tvs.firstOrNull { it.id == active } ?: tvs.firstOrNull()
    val ready: Boolean get() = tv != null
}

/**
 * The copy of your TVs and shows that the phone app sends (whenever they change, and whenever the
 * phone app opens), plus the watch's own settings (which shows the tile has, which TV).
 */
object Store {
    private lateinit var prefs: SharedPreferences
    private val _config = MutableStateFlow(Config())
    val config: StateFlow<Config> get() = _config
    private val _tileShows = MutableStateFlow<List<String>?>(null)
    /** the shows on the tile (null = the first ones) */
    val tileShows: StateFlow<List<String>?> get() = _tileShows
    private val _tileCount = MutableStateFlow(1)
    /** how many shows the tile has room for (Settings: 1, the default, or 2) */
    val tileCount: StateFlow<Int> get() = _tileCount
    private var app: Context? = null

    fun init(ctx: Context) {
        if (app != null) return
        app = ctx.applicationContext
        prefs = ctx.applicationContext.getSharedPreferences("remote", Context.MODE_PRIVATE)
        _config.value = parse(prefs.getString("config", null), prefs.getLong("received", 0))
        _tileShows.value = prefs.getString("tileShows", null)?.split(",")?.filter { it.isNotEmpty() }
        _tileCount.value = prefs.getInt("tileCount", 1).coerceIn(1, 2)
    }

    /** a new copy from the phone */
    fun save(ctx: Context, json: String) {
        init(ctx)
        val now = System.currentTimeMillis()
        val c = parse(json, now)
        // keep the TV picked on the watch if it's still there
        val mine = prefs.getString("tv", null)
        prefs.edit().putString("config", json).putLong("received", now).apply()
        _config.value = if (mine != null && c.tvs.any { it.id == mine }) c.copy(active = mine) else c
        refreshTile(ctx)
    }

    /** the TV's address: where the watch last found it, or the phone's */
    fun ipFor(tv: Tv): String = if (::prefs.isInitialized) prefs.getString("ip:" + tv.id + ":" + tv.ip, null) ?: tv.ip else tv.ip
    /** the watch found the TV at a new address (kept until the phone sends a new copy) */
    fun moveTv(ctx: Context, id: String, ip: String, port: Int) {
        init(ctx)
        val tv = config.value.tvs.firstOrNull { it.id == id } ?: return
        prefs.edit().putString("ip:$id:${tv.ip}", ip).apply()
    }

    fun pickTv(ctx: Context, id: String) {
        prefs.edit().putString("tv", id).apply()
        _config.value = _config.value.copy(active = id)
        refreshTile(ctx)
    }

    fun setTileShows(ctx: Context, ids: List<String>) {
        prefs.edit().putString("tileShows", ids.joinToString(",")).apply()
        _tileShows.value = ids
        refreshTile(ctx)
    }

    fun setTileCount(ctx: Context, n: Int) {
        prefs.edit().putInt("tileCount", n).apply()
        _tileCount.value = n
        refreshTile(ctx)
    }

    /** the shows the tile shows: the ones picked in Settings (newest picks win), or the first ones */
    fun tileShowList(c: Config = config.value): List<Show> {
        val n = tileCount.value
        val picked = tileShows.value
        return if (picked == null) c.shows.take(n) else picked.mapNotNull { id -> c.shows.firstOrNull { it.id == id } }.takeLast(n)
    }

    /** ask the phone's last copy again (the data layer keeps it), e.g. on first start */
    suspend fun fetch(ctx: Context) {
        init(ctx)
        try {
            val items = Wearable.getDataClient(ctx).dataItems.await()
            try {
                for (item in items) {
                    if (item.uri.path != "/remote/config") continue
                    val json = DataMapItem.fromDataItem(item).dataMap.getString("json") ?: continue
                    if (json != prefs.getString("config", null)) save(ctx, json)
                }
            } finally { items.release() }
        } catch (e: Throwable) { /* no phone connection right now */ }
    }

    fun refreshTile(ctx: Context) {
        try { TileService.getUpdater(ctx).requestUpdate(RemoteTileService::class.java) } catch (e: Throwable) {}
    }

    fun parse(json: String?, received: Long): Config {
        if (json.isNullOrEmpty()) return Config()
        return try {
            val o = JSONObject(json)
            val tvs = o.optJSONArray("tvs").objs().map { t ->
                Tv(t.optString("id"), t.optString("name", "TV"), t.optString("ip"), t.optInt("port", 0), t.optString("authToken"))
            }.filter { it.ip.isNotEmpty() }
            val shows = o.optJSONArray("shows").objs().map { s ->
                val a = s.optJSONObject("app")
                Show(
                    id = s.optString("id"), name = s.optString("name", "Show"), service = s.optString("service"),
                    color = parseColor(s.optString("color")), season = s.optInt("season", 1), episode = s.optInt("episode", 1),
                    mode = s.optString("mode", "open"),
                    steps = s.optJSONArray("steps").objs().map { st -> Step(st.optString("key"), st.optLong("wait", 0)) }.filter { it.key in Keys.ALL },
                    message = s.optString("message").takeIf { it.isNotEmpty() && it != "null" },
                    pauseAtStart = s.optBoolean("pauseAtStart", true),
                    app = a?.let { AppRef(it.optString("APP_ID"), it.optInt("NAME_SPACE"), it.optString("MESSAGE").takeIf { m -> m.isNotEmpty() && m != "null" }) },
                )
            }
            val al = mutableMapOf<String, List<String>>()
            o.optJSONObject("aliases")?.let { m -> m.keys().forEach { k -> al[k] = m.optJSONArray(k).strings() } }
            Config(tvs, o.optString("active").takeIf { it.isNotEmpty() && it != "null" }, shows, o.optBoolean("patient"), al, received)
        } catch (e: Exception) { Config() }
    }

    private fun JSONArray?.objs(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }
    private fun parseColor(s: String): Long = try {
        val h = s.removePrefix("#"); if (h.length == 6) 0xFF000000L or h.toLong(16) else 0xFF6B7280L
    } catch (e: Exception) { 0xFF6B7280L }
}

/**
 * Receives the phone app's copy of your TVs and shows, even when the watch app isn't open,
 * and hears when the phone connects or disconnects (for Phone alert).
 */
class ConfigListener : WearableListenerService() {
    override fun onCapabilityChanged(info: com.google.android.gms.wearable.CapabilityInfo) {
        if (info.name != PhoneAlert.CAPABILITY) return
        PhoneAlert.log(this, "Phone app " + when { info.nodes.any { it.isNearby } -> "nearby"; info.nodes.isNotEmpty() -> "over WiFi only"; else -> "gone" })
        PhoneAlert.changed(this, info.nodes.any { it.isNearby }, info.nodes.isNotEmpty(), recheck = { PhoneAlert.ask(this) })
    }

    override fun onDataChanged(events: DataEventBuffer) {
        for (e in events) {
            val item = e.dataItem
            if (item.uri.path != "/remote/config") continue
            val json = DataMapItem.fromDataItem(item).dataMap.getString("json") ?: continue
            Store.save(this, json)
        }
    }

    override fun onMessageReceived(event: com.google.android.gms.wearable.MessageEvent) {
        if (event.path == "/remote/tv-reply") Relay.reply(event.data)
    }
}
