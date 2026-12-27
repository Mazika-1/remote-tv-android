package dev.mazzen.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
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

/**
 * The watch's backup route to the TV. The watch normally talks to the TV over WiFi, but a watch next
 * to its phone is usually on Bluetooth, and turning its WiFi on takes a few seconds (or fails). So the
 * watch can also hand a button press to this phone over Bluetooth; this service (which Android wakes
 * when a message arrives, even with the app closed) sends it to the TV over the phone's WiFi and hands
 * the answer back. Path "/remote/tv" in, "/remote/tv-reply" out.
 */
class WatchRelay : WearableListenerService() {
    companion object {
        private val ssl: SSLContext by lazy {
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            })
            SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }
        }
        private val factory by lazy { ssl.socketFactory }
        private val anyName = HostnameVerifier { _, _ -> true }

        private fun wifi(ctx: Context): Network? = try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.allNetworks.firstOrNull { n ->
                cm.getNetworkCapabilities(n)?.let { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) } == true
            }
        } catch (e: Exception) { null }

        /** one request to the TV; the answer as {reached, status, body, error} */
        fun send(ctx: Context, ip: String, port: Int, token: String, method: String, path: String, body: String?, timeoutMs: Int): JSONObject = try {
            val url = URL("https://$ip:$port$path")
            val conn = (wifi(ctx)?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            if (conn is HttpsURLConnection) { conn.setSSLSocketFactory(factory); conn.setHostnameVerifier(anyName) }
            conn.requestMethod = method
            conn.connectTimeout = minOf(timeoutMs, 2500)
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("Content-Type", "application/json")
            if (token.isNotEmpty()) conn.setRequestProperty("AUTH", token)
            if (method == "PUT" || method == "POST") {
                conn.doOutput = true
                OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(body ?: "{}") }
            }
            val status = conn.responseCode
            val text = (if (status in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            JSONObject().put("reached", true).put("status", status).put("body", text)
        } catch (e: Exception) {
            JSONObject().put("reached", false).put("error", (e.javaClass.simpleName + " " + (e.message ?: "")).trim())
        }
    }

    override fun onMessageReceived(event: MessageEvent) {
        if (event.path != "/remote/tv") return
        val req = try { JSONObject(String(event.data, Charsets.UTF_8)) } catch (e: Exception) { return }
        val ports = mutableListOf(req.optInt("port", 7345)).apply { listOf(7345, 9000).forEach { if (it !in this) add(it) } }
        var out = JSONObject()
        for ((i, port) in ports.withIndex()) {
            out = send(this, req.optString("ip"), port, req.optString("token"), req.optString("method", "GET"), req.optString("path"),
                req.optString("body").takeIf { it.isNotEmpty() }, req.optInt("timeout", 4000))
            if (out.optBoolean("reached")) { out.put("port", port); break }
            if (i == 0 && out.optString("error").contains("refused", true).not()) break   // only try the other port if refused
        }
        out.put("id", req.optString("id"))
        try {
            Wearable.getMessageClient(this).sendMessage(event.sourceNodeId, "/remote/tv-reply", out.toString().toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {}
    }
}
