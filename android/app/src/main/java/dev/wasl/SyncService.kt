package dev.wasl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.net.ConnectivityManager
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.view.WindowManager
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.net.Inet6Address
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

class SyncService : Service() {
    companion object {
        var instance: SyncService? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    private lateinit var frames: Frames
    private lateinit var clipboard: ClipboardManager
    private lateinit var nsd: NsdManager

    private var socket: WebSocket? = null
    private var onLan = false
    private var lanUrl: String? = null // last address the Mac was seen at; kept even when Bonjour loses it
    private var useRelay = false
    private var attempt = 0
    private val reconnect = Runnable { connect() }
    private val network = object : ConnectivityManager.NetworkCallback() {
        // Wi-Fi back (or switched): discovery is tied to the old network, so restart it and reconnect now.
        override fun onAvailable(n: Network) {
            main.post {
                discover()
                attempt = 0
                connect()
            }
        }

        // No network at all: drop the dead socket now instead of waiting for a ping to time out.
        override fun onLost(n: Network) {
            main.post { connect() }
        }
    }
    private var lastText: String? = null // last text sent or received, stops echo loops
    private var discovery: NsdManager.DiscoveryListener? = null
    private var logcat: Process? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, notification("Connecting to Mac…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        instance = this
        val key = Prefs.key(this) ?: return START_NOT_STICKY.also { stopSelf() }
        frames = Frames(key)
        if (!::clipboard.isInitialized) { // first start
            clipboard = getSystemService(ClipboardManager::class.java)
            nsd = getSystemService(NsdManager::class.java)
            lanUrl = Prefs.lanUrl(this)
            clipboard.addPrimaryClipChangedListener(::onClipChanged)
            watchClipboardDenials()
            // Fires right away for the current network, which starts discovery and the first connect.
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
        } else {
            connect()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network) }
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        logcat?.destroy()
        socket?.cancel()
        socket = null
        main.removeCallbacksAndMessages(null)
    }

    // ---- Connection: LAN when the Mac is visible, else the relay ----

    private fun connect() {
        main.removeCallbacks(reconnect)
        socket?.cancel()
        socket = null
        val relay = Prefs.relayUrl(this)?.let { base ->
            val token = URLEncoder.encode(Prefs.relayToken(this), "UTF-8")
            "${base.trimEnd('/')}/ws?room=${frames.room}&token=$token"
        }
        // With both configured, alternate after each failure; whichever answers wins.
        val url = (if (useRelay) relay ?: lanUrl else lanUrl ?: relay)
            ?: return setStatus("Not connected to Mac").also { scheduleReconnect() }
        onLan = url == lanUrl
        if (attempt == 0) setStatus("Connecting to Mac…") // retries keep "Not connected" instead of flickering
        socket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                main.post {
                    if (socket !== webSocket) return@post
                    attempt = 0
                    setStatus(if (onLan) "Connected to Mac over Wi-Fi" else "Connected via relay")
                    NotifListener.instance?.let { send(it.snapshot()) }
                }
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val plain = frames.open(bytes.toByteArray()) ?: return webSocket.cancel()
                main.post { handle(JSONObject(String(plain))) }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(webSocket)
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket)
        })
    }

    private fun lost(ws: WebSocket) {
        main.post {
            if (socket !== ws) return@post // replaced on purpose
            socket = null
            setStatus("Not connected to Mac")
            if (lanUrl != null && Prefs.relayUrl(this) != null) useRelay = !useRelay
            scheduleReconnect()
        }
    }

    /** Always re-arms, so the service never gives up: 2s, 4s, 8s … capped at 60s. */
    private fun scheduleReconnect() {
        main.removeCallbacks(reconnect)
        main.postDelayed(reconnect, minOf(60_000L, 2_000L shl minOf(attempt++, 5)))
    }

    private fun discover() {
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                @Suppress("DEPRECATION") // registerServiceInfoCallback is API 34+
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onServiceResolved(r: NsdServiceInfo) {
                        val host = r.host ?: return
                        // ponytail: first Mac found wins; filter by service name once multiple Macs per LAN matter.
                        val addr = if (host is Inet6Address) "[${host.hostAddress?.substringBefore('%')}]" else host.hostAddress
                        val url = "ws://$addr:${r.port}"
                        main.post {
                            if (url == lanUrl && onLan && socket != null) return@post // already on it
                            lanUrl = url
                            Prefs.saveLanUrl(this@SyncService, url)
                            useRelay = false
                            attempt = 0
                            connect()
                        }
                    }
                    override fun onResolveFailed(info: NsdServiceInfo, code: Int) {}
                })
            }
            override fun onServiceLost(info: NsdServiceInfo) {} // keep the last address; it usually comes back
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) {}
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
        }
        nsd.discoverServices("_wasl._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
        discovery = listener
    }

    // ---- Messages ----

    private fun handle(msg: JSONObject) {
        when (msg.optString("t")) {
            "clip" -> {
                val text = msg.getString("text")
                lastText = text
                clipboard.setPrimaryClip(ClipData.newPlainText("wasl", text)) // writing works in background
            }
            "dismiss" -> NotifListener.instance?.cancelNotification(msg.getString("id"))
        }
    }

    fun send(msg: JSONObject) {
        socket?.send(frames.seal(msg.toString().toByteArray()).toByteString())
    }

    // ---- Clipboard ----

    private fun onClipChanged() {
        val clip = runCatching { clipboard.primaryClip }.getOrNull() ?: return
        if (clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true) return
        val text = clip.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString() ?: return
        if (text == lastText) return
        lastText = text
        send(JSONObject().put("t", "clip").put("text", text))
    }

    /**
     * Android 10+ only lets the focused app read the clipboard. ClipboardService logs every denial,
     * so (with READ_LOGS) we watch for ours, then add a 1px overlay to take focus and read it.
     * Same trick as KDE Connect. On Android 13+ the system asks once per service start to allow log access.
     */
    private fun watchClipboardDenials() {
        val needle = "Denying clipboard access to $packageName"
        thread(isDaemon = true) {
            val p = runCatching {
                Runtime.getRuntime().exec(arrayOf("logcat", "-T", "1", "ClipboardService:E", "*:S"))
            }.getOrNull() ?: return@thread
            logcat = p
            p.inputStream.bufferedReader().forEachLine { if (needle in it) main.post(::readWithFocus) }
        }
    }

    private var grabber: View? = null

    private fun readWithFocus() {
        if (grabber != null) return
        val wm = getSystemService(WindowManager::class.java)
        val v = object : View(this) {
            override fun onWindowFocusChanged(hasFocus: Boolean) {
                if (hasFocus) { onClipChanged(); remove() }
            }
            fun remove() {
                if (grabber === this) { grabber = null; wm.removeView(this) }
            }
        }
        val lp = WindowManager.LayoutParams(
            1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT,
        )
        if (runCatching { wm.addView(v, lp) }.isFailure) return // overlay permission missing
        grabber = v
        main.postDelayed({ v.remove() }, 1000) // never got focus
    }

    private fun notification(status: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("sync", "Sync", NotificationManager.IMPORTANCE_MIN))
        return Notification.Builder(this, "sync")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle(status)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun setStatus(status: String) {
        getSystemService(NotificationManager::class.java).notify(1, notification(status))
    }
}

/** AES-256-GCM frames: nonce(12) || ciphertext || tag(16). Matches CryptoKit's SealedBox.combined. */
class Frames(key: ByteArray) {
    private val spec = SecretKeySpec(key, "AES")
    private val rng = SecureRandom()

    val room: String = MessageDigest.getInstance("SHA-256")
        .digest("wasl-room".toByteArray() + key)
        .joinToString("") { "%02x".format(it) }.take(32)

    fun seal(plain: ByteArray): ByteArray {
        val nonce = ByteArray(12).also(rng::nextBytes)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, spec, GCMParameterSpec(128, nonce))
        return nonce + c.doFinal(plain)
    }

    fun open(frame: ByteArray): ByteArray? = runCatching {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, spec, GCMParameterSpec(128, frame, 0, 12))
        c.doFinal(frame, 12, frame.size - 12)
    }.getOrNull()
}

object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("wasl", Context.MODE_PRIVATE)
    fun key(c: Context): ByteArray? = p(c).getString("key", null)?.let { decodeKey(it) }
    fun relayUrl(c: Context): String? = p(c).getString("relayUrl", null)?.takeIf { it.isNotBlank() }
    fun relayToken(c: Context): String = p(c).getString("relayToken", "")!!
    fun lanUrl(c: Context): String? = p(c).getString("lanUrl", null)
    fun saveLanUrl(c: Context, url: String) = p(c).edit().putString("lanUrl", url).apply()

    fun decodeKey(b64: String): ByteArray? =
        runCatching { Base64.decode(b64.trim(), Base64.DEFAULT) }.getOrNull()?.takeIf { it.size == 32 }
}
