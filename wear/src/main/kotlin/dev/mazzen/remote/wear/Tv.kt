package dev.mazzen.remote.wear

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** The TV's remote buttons: Vizio key codes (codeset, code), same as the phone app. */
object Keys {
    val CODES = mapOf(
        "pow_on" to (11 to 1), "pow_off" to (11 to 0), "pow_toggle" to (11 to 2),
        "vol_up" to (5 to 1), "vol_down" to (5 to 0), "mute_toggle" to (5 to 4),
        "up" to (3 to 8), "down" to (3 to 0), "left" to (3 to 1), "right" to (3 to 7), "ok" to (3 to 2),
        "back" to (4 to 0), "menu" to (4 to 8), "home" to (4 to 15),
        "input_next" to (7 to 1), "exit" to (9 to 0),
        "play" to (2 to 3), "pause" to (2 to 2), "ffwd" to (2 to 0), "rewind" to (2 to 1),
    )
    val ALL = CODES.keys
}

/**
 * The watch's WiFi. A watch near its phone normally goes online through the phone (Bluetooth), which
 * can't reach a TV on your home WiFi, so the app asks Android for WiFi while it's being used (the
 * watch turns WiFi on for it) and lets it go a minute after you're done.
 */
object Net {
    /** tests only: talk to a fake TV over plain HTTP on this computer, without asking for WiFi */
    @Volatile var testDirect = false
    @Volatile private var wifi: Network? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var waiting = CompletableDeferred<Network>()
    private var releaseJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val lock = Any()

    /** the WiFi network, turning it on if needed (null if it doesn't come up in time) */
    suspend fun wifi(ctx: Context, waitMs: Long = 12000): Network? {
        hold(ctx)
        wifi?.let { return it }
        val w = synchronized(lock) { waiting }
        return withTimeoutOrNull(waitMs) { w.await() }
    }

    /** keep WiFi on (the app is open, or Play is running) */
    fun hold(ctx: Context) {
        releaseJob?.cancel(); releaseJob = null
        synchronized(lock) {
            if (callback != null) return
            val cm = ctx.applicationContext.getSystemService(ConnectivityManager::class.java)
            // already on WiFi (no phone nearby, or the watch is using WiFi anyway)
            cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }?.let { wifi = it }
            if (waiting.isCompleted) waiting = CompletableDeferred()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { wifi = network; synchronized(lock) { waiting.complete(network) } }
                override fun onLost(network: Network) { if (wifi == network) wifi = null; synchronized(lock) { if (waiting.isCompleted) waiting = CompletableDeferred() } }
            }
            callback = cb
            try {
                cm.requestNetwork(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), cb)
            } catch (e: Exception) { callback = null }
        }
    }

    /** done for now: let WiFi go a minute later (unless used again before then) */
    fun letGo(ctx: Context) {
        releaseJob?.cancel()
        releaseJob = scope.launch {
            delay(60_000)
            synchronized(lock) {
                val cb = callback ?: return@launch
                try { ctx.applicationContext.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } catch (e: Exception) {}
                callback = null; wifi = null
                if (waiting.isCompleted) waiting = CompletableDeferred()
            }
        }
    }
}

/** One answer from the TV. Vizio answers HTTP 200 even for errors; the real result is in STATUS.RESULT. */
data class Reply(val reached: Boolean, val ok: Boolean, val json: JSONObject?, val error: String?) {
    val authBad get() = error?.contains("auth", ignoreCase = true) == true
}

/** Talks to a Vizio TV's local SmartCast API (https://ip:7345, older TVs :9000), like the phone app. */
class TvClient(private val ctx: Context, private val tv: Tv) {
    companion object {
        private val ssl: SSLContext by lazy {
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            })
            SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }
        }
        // one factory and one name check: Android keeps the connection to the TV open between presses
        private val factory by lazy { ssl.socketFactory }
        private val anyName = HostnameVerifier { _, _ -> true }
        // presses reach the TV in the order you tap them
        private val order = Mutex()
        // the port that worked last, per TV
        private val ports = mutableMapOf<String, Int>()
    }

    suspend fun call(method: String, path: String, body: JSONObject? = null, timeoutMs: Int = 4000): Reply = order.withLock {
        val net = if (Net.testDirect) null else (Net.wifi(ctx) ?: return@withLock Reply(false, false, null, "wifi"))
        val pk = "${tv.id}|${tv.ip}|${tv.port}"
        val known = ports[pk] ?: tv.port.takeIf { it > 0 }
        val tryPorts = if (known != null) listOf(known) + listOf(7345, 9000).filter { it != known } else listOf(7345, 9000)
        var last = Reply(false, false, null, "unreachable")
        for ((i, port) in tryPorts.withIndex()) {
            last = withContext(Dispatchers.IO) { once(net, port, method, path, body, timeoutMs) }
            if (last.reached) { ports[pk] = port; return@withLock last }
            // only try the other port if the TV refused this one (a firmware update can change it)
            if (known != null && i == 0 && last.error?.contains("refused", true) != true) break
        }
        // one quick retry when it never got there (safe: it can't double-press)
        if (!last.reached) {
            delay(300)
            val port = ports[pk] ?: tryPorts.first()
            last = withContext(Dispatchers.IO) { once(net, port, method, path, body, timeoutMs) }
            if (last.reached) ports[pk] = port
        }
        last
    }

    private fun once(net: Network?, port: Int, method: String, path: String, body: JSONObject?, timeoutMs: Int): Reply = try {
        val conn = (if (net == null) URL("http://${tv.ip}:$port$path").openConnection() else net.openConnection(URL("https://${tv.ip}:$port$path"))) as HttpURLConnection
        if (conn is HttpsURLConnection) { conn.setSSLSocketFactory(factory); conn.setHostnameVerifier(anyName) }
        conn.requestMethod = method
        conn.connectTimeout = minOf(timeoutMs, 2500)
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("AUTH", tv.authToken)
        if (method == "PUT" || method == "POST") {
            conn.doOutput = true
            OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write((body ?: JSONObject()).toString()) }
        }
        val status = conn.responseCode
        val text = (if (status in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        val json = try { JSONObject(text) } catch (e: Exception) { null }
        val result = json?.optJSONObject("STATUS")?.optString("RESULT")
        val ok = status in 200..299 && (result.isNullOrEmpty() || result.equals("SUCCESS", true))
        Reply(true, ok, json, if (ok) null else (result ?: "HTTP $status").lowercase().replace('_', ' '))
    } catch (e: Exception) {
        Reply(false, false, null, (e.javaClass.simpleName + " " + (e.message ?: "")).trim())
    }

    suspend fun key(name: String): Reply {
        val (set, code) = Keys.CODES[name] ?: return Reply(false, false, null, "unknown key")
        val body = JSONObject().put("KEYLIST", JSONArray().put(JSONObject().put("CODESET", set).put("CODE", code).put("ACTION", "KEYPRESS")))
        return call("PUT", "/key_command/", body)
    }

    /** true = on, false = off, null = didn't say */
    suspend fun powerOn(timeoutMs: Int = 3000): Pair<Reply, Boolean?> {
        val r = call("GET", "/state/device/power_mode", timeoutMs = timeoutMs)
        val item = r.json?.optJSONArray("ITEMS")?.optJSONObject(0) ?: r.json?.optJSONObject("ITEM")
        return r to (if (r.ok && item != null) item.optInt("VALUE", 1) != 0 else null)
    }

    suspend fun currentApp(): AppRef? {
        val r = call("GET", "/app/current", timeoutMs = 2500)
        val item = r.json?.optJSONObject("ITEM") ?: return null
        val v = item.optJSONObject("VALUE") ?: item
        if (!v.has("APP_ID")) return null
        return AppRef(v.optString("APP_ID"), v.optInt("NAME_SPACE"), v.optString("MESSAGE").takeIf { it.isNotEmpty() && it != "null" })
    }

    suspend fun launch(app: AppRef): Reply {
        val value = JSONObject().put("APP_ID", app.appId).put("NAME_SPACE", app.nameSpace).put("MESSAGE", app.message ?: JSONObject.NULL)
        return call("PUT", "/app/launch", JSONObject().put("VALUE", value), timeoutMs = 6000)
    }
}

/** Shared bits about apps on the TV (same rules as the phone app). */
object Apps {
    fun same(a: AppRef?, b: AppRef?) = a != null && b != null && a.appId == b.appId && a.nameSpace == b.nameSpace
    /** the TV's own SmartCast home screen (what apps get bounced back to) */
    fun isHome(a: AppRef?) = a != null && (a.message?.contains("scfs/sctv", true) == true || (a.appId == "1" && a.nameSpace == 4))
    fun isApp(cur: AppRef?, app: AppRef, aliases: Map<String, List<String>>): Boolean {
        if (cur == null) return false
        if (same(cur, app)) return true
        return aliases["${app.nameSpace}:${app.appId}"]?.contains("${cur.nameSpace}:${cur.appId}") == true
    }
}
