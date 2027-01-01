package com.example.cast

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.cast.core.PcDiscovery
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import kotlin.random.Random

/**
 * Lets a phone cast to this TV without a PC: the TV does the PC server's job itself.
 *
 * - A small WebSocket server speaks the same signaling protocol as server.js, with this TV as the receiver:
 *   the phone sends {"type":"join","code"}; a correct code gets {"type":"joined","name"}, a wrong one {"type":"error"}.
 *   After that, offer / candidate / audio-output / stats-visible / bye from the phone are handed to [onMessage], and [send] goes back.
 * - Every 2 seconds the TV announces itself with a UDP broadcast "NAVTV|<port>|<name>" to port 41234, which is how the
 *   phone app lists it next to the PCs.
 *
 * One phone at a time. A new 6-digit code is made each time a phone leaves. All callbacks run on the main thread.
 */
class PhoneHost(
    private val tvName: String,
    private val decoder: JSONObject?,                     // this TV's decoder limit, told to the phone so its stream fits
    private val onCode: (String) -> Unit,                 // the code to show on screen
    private val onMessage: (JSONObject) -> Unit,          // signaling messages from the paired phone
    private val onPhoneGone: () -> Unit,                  // the paired phone disconnected
    private val onFailed: (String) -> Unit,               // the server could not start
) {
    companion object {
        private const val TAG = "PhoneHost"
        private val PORTS = 41235..41244
    }

    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var code = newCode()
    @Volatile private var phone: WebSocket? = null
    @Volatile private var running = false
    private var server: Server? = null
    private var beacon: Thread? = null
    var port = 0; private set

    private fun newCode() = String.format("%06d", Random.nextInt(100000, 1000000))

    fun start() {
        running = true
        port = PORTS.firstOrNull { p -> try { ServerSocket(p).close(); true } catch (_: Exception) { false } } ?: 0
        if (port == 0) { onFailed("No free network port on this TV"); return }
        server = Server(InetSocketAddress(port)).apply {
            isReuseAddr = true
            connectionLostTimeout = 20          // drop a phone that vanished (Wi-Fi off) after ~20 s
            start()
        }
        onCode(code)
        beacon = Thread({ announce() }, "NavTvBeacon").apply { isDaemon = true; start() }
    }

    /** Sends a message to the paired phone (if any). */
    fun send(o: JSONObject) {
        val p = phone ?: return
        try { p.send(o.toString()) } catch (_: Exception) {}
    }

    fun stop() {
        running = false
        send(JSONObject().put("type", "bye"))
        beacon?.interrupt(); beacon = null
        val s = server; server = null; phone = null
        Thread({ try { s?.stop(800) } catch (_: Exception) {} }, "PhoneHostStop").start()   // stop() blocks: not on the UI thread
    }

    private inner class Server(addr: InetSocketAddress) : WebSocketServer(addr) {
        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) { Log.i(TAG, "phone connected: ${conn.remoteSocketAddress}") }

        override fun onMessage(conn: WebSocket, message: String) {
            val m = try { JSONObject(message) } catch (_: Exception) { return }
            if (m.optString("type") == "join") {
                val current = phone
                when {
                    m.optString("code") != code -> conn.send(JSONObject().put("type", "error").put("message", "Wrong code. Check the code on the TV.").toString())
                    current != null && current !== conn && current.isOpen ->
                        conn.send(JSONObject().put("type", "error").put("message", "The TV is already showing another device.").toString())
                    else -> {
                        phone = conn
                        conn.send(JSONObject().put("type", "joined").put("name", tvName).put("decoder", decoder).toString())
                        ui.post { if (running) onMessage(JSONObject().put("type", "sender-joined")) }
                    }
                }
                return
            }
            if (conn === phone) ui.post { if (running) onMessage(m) }
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) {
            if (conn !== phone) return
            phone = null
            this@PhoneHost.code = newCode()               // a fresh code for the next phone
            ui.post { if (running) { onPhoneGone(); onCode(this@PhoneHost.code) } }
        }

        override fun onError(conn: WebSocket?, ex: Exception) {
            Log.w(TAG, "server error", ex)
            if (conn == null) ui.post { if (running) onFailed("Could not start receiving (${ex.message})") }
        }

        override fun onStart() { Log.i(TAG, "listening on port $port") }
    }

    /** "NAVTV|port|name" to every network's broadcast address, every 2 seconds. */
    private fun announce() {
        try {
            DatagramSocket().use { sock ->
                sock.broadcast = true
                val msg = "${PcDiscovery.TV_TAG}|$port|${tvName.replace("|", " ").take(40)}".toByteArray()
                while (running) {
                    for (b in broadcastAddresses()) try { sock.send(DatagramPacket(msg, msg.size, b, PcDiscovery.PORT)) } catch (_: Exception) {}
                    Thread.sleep(2000)
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) { Log.w(TAG, "beacon stopped", e) }
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val out = ArrayList<InetAddress>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) if (ia.address is Inet4Address) ia.broadcast?.let { out.add(it) }
            }
        } catch (_: Exception) {}
        if (out.isEmpty()) out.add(InetAddress.getByName("255.255.255.255"))
        return out
    }
}
