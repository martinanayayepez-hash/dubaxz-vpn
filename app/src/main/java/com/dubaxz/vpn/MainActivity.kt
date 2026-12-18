package com.dubaxz.vpn

import android.annotation.SuppressLint
import android.app.Activity
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors

/**
 * dubaxz. vpn
 *
 * The screen is a web page bundled in assets/index.html. It talks to this activity
 * through the "DubaxzVpn" JavaScript bridge. The real VPN tunnel is WireGuard
 * (GoBackend), using one .conf file per US state.
 */
class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val backend by lazy { GoBackend(applicationContext) }

    private val tunnel = object : Tunnel {
        override fun getName() = "dubaxz"
        override fun onStateChange(newState: Tunnel.State) {
            if (newState == Tunnel.State.DOWN) emit(JSONObject().put("type", "disconnected"))
        }
    }

    private var pendingState: String? = null
    private var importState: String? = null

    // Android asks the user once to allow this app to create a VPN.
    private val vpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val state = pendingState
            pendingState = null
            if (result.resultCode == Activity.RESULT_OK && state != null) startTunnel(state)
            else emit(error("VPN permission was not allowed, so the app can't connect."))
        }

    // Lets the user pick a WireGuard .conf file for a state, right on the headset.
    private val pickConfig =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            val state = importState
            importState = null
            if (uri == null || state == null) return@registerForActivityResult
            io.execute {
                try {
                    val text = contentResolver.openInputStream(uri)!!.use {
                        it.readBytes().toString(Charsets.UTF_8)
                    }
                    Config.parse(text.byteInputStream()) // throws if the file isn't a valid config
                    File(serverDir(), "$state.conf").writeText(text)
                    emit(JSONObject().put("type", "servers").put("list", JSONArray(serverNames())))
                    emit(JSONObject().put("type", "notice").put("message", "Server added for $state."))
                } catch (e: Exception) {
                    emit(error("That file isn't a valid WireGuard config. ${e.message ?: ""}"))
                }
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.setBackgroundColor(0xFF0A0710.toInt())
        web.addJavascriptInterface(Bridge(), "DubaxzVpn")
        web.loadUrl("file:///android_asset/index.html")
        setContentView(web)
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    /** Methods the page can call. They run on a background thread, so heavy work is fine. */
    inner class Bridge {
        @JavascriptInterface
        fun servers(): String = JSONArray(serverNames()).toString()

        @JavascriptInterface
        fun connect(state: String) {
            main.post {
                val intent = VpnService.prepare(this@MainActivity)
                if (intent != null) {
                    pendingState = state
                    vpnPermission.launch(intent)
                } else {
                    startTunnel(state)
                }
            }
        }

        @JavascriptInterface
        fun disconnect() {
            io.execute {
                try {
                    backend.setState(tunnel, Tunnel.State.DOWN, null)
                    emit(JSONObject().put("type", "disconnected"))
                } catch (e: Exception) {
                    emit(error(e.message))
                }
            }
        }

        @JavascriptInterface
        fun importServer(state: String) {
            main.post {
                importState = state
                pickConfig.launch(arrayOf("*/*"))
            }
        }

        @JavascriptInterface
        fun measure() {
            io.execute { emit(measureNow()) }
        }
    }

    private fun startTunnel(state: String) {
        emit(JSONObject().put("type", "connecting").put("state", state))
        io.execute {
            try {
                val text = readConfig(state)
                    ?: throw IllegalStateException("No server is set up for $state yet. Add one first.")
                val config = Config.parse(text.byteInputStream())
                // If another state is already connected, GoBackend takes it down and brings this one up.
                backend.setState(tunnel, Tunnel.State.UP, config)
                emit(measureNow().put("type", "connected").put("state", state))
            } catch (e: Exception) {
                emit(error(e.message ?: "Could not connect."))
            }
        }
    }

    /** Real measurements: TCP round trip to Cloudflare, plus the public IP the internet now sees. */
    private fun measureNow(): JSONObject {
        val out = JSONObject().put("type", "measured")
        var best = Long.MAX_VALUE
        repeat(3) {
            try {
                Socket().use { s ->
                    val t0 = System.nanoTime()
                    s.connect(InetSocketAddress("1.1.1.1", 443), 3000)
                    best = minOf(best, (System.nanoTime() - t0) / 1_000_000)
                }
            } catch (_: Exception) {
            }
        }
        if (best != Long.MAX_VALUE) out.put("ping", best)
        try {
            val c = URL("https://1.1.1.1/cdn-cgi/trace").openConnection() as HttpURLConnection
            c.connectTimeout = 4000
            c.readTimeout = 4000
            c.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    when {
                        line.startsWith("ip=") -> out.put("ip", line.substring(3))
                        line.startsWith("loc=") -> out.put("loc", line.substring(4))
                        line.startsWith("colo=") -> out.put("colo", line.substring(5))
                    }
                }
            }
            c.disconnect()
        } catch (_: Exception) {
        }
        return out
    }

    private fun serverDir() = File(filesDir, "servers").apply { mkdirs() }

    /** States that have a config, from the app's bundled assets or ones imported on the device. */
    private fun serverNames(): List<String> {
        val bundled = (assets.list("servers") ?: emptyArray())
            .filter { it.endsWith(".conf") }.map { it.removeSuffix(".conf") }
        val imported = (serverDir().list() ?: emptyArray())
            .filter { it.endsWith(".conf") }.map { it.removeSuffix(".conf") }
        return (bundled + imported).distinct().sorted()
    }

    private fun readConfig(state: String): String? {
        val file = File(serverDir(), "$state.conf")
        if (file.exists()) return file.readText()
        return try {
            assets.open("servers/$state.conf").bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            null
        }
    }

    private fun error(message: String?) =
        JSONObject().put("type", "error").put("message", message ?: "Something went wrong.")

    private fun emit(o: JSONObject) {
        main.post { web.evaluateJavascript("window.dvpnEvent && window.dvpnEvent($o)", null) }
    }
}
