package com.example.cast

import android.app.Activity
import android.graphics.Color
import android.content.Context
import android.media.AudioAttributes
import android.net.wifi.WifiManager
import android.os.Build
import android.media.AudioManager
import android.media.MediaCodecList
import android.util.Log
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.example.cast.core.BackdropView
import com.example.cast.core.Glass
import com.example.cast.core.SdpAdapter
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.TimeUnit

/**
 * Native receiver: same signaling protocol as receiver.html, but video goes through the
 * MediaCodec hardware decoder straight onto a SurfaceView (no browser in the way).
 *
 * Two modes:
 * - PC (default): connects to the PC's server at [MainActivity.EXTRA_ADDR] and gets a code from it.
 * - Phone ([MainActivity.EXTRA_MODE] = "phone"): no PC involved. [PhoneHost] runs the pairing server on this TV and
 *   announces it, and the phone app connects straight to it.
 */
class ReceiverActivity : TvActivity() {
    private val ui = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().pingInterval(15, TimeUnit.SECONDS).build()

    private lateinit var addr: String
    private lateinit var egl: EglBase
    private lateinit var factory: PeerConnectionFactory
    private lateinit var renderer: SurfaceViewRenderer
    private lateinit var backdrop: View
    private lateinit var idle: LinearLayout
    private lateinit var codeView: TextView
    private lateinit var statusView: TextView
    private lateinit var headerView: TextView
    private lateinit var hintView: TextView
    private lateinit var pcLabel: String      // the PC's name, shown so it's clear which PC this TV is paired with

    /** This TV's name, shown on the PC ("Casting to …"). */
    private fun tvName(): String =
        (try { android.provider.Settings.Global.getString(contentResolver, "device_name") } catch (_: Exception) { null })
            ?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL ?: "Fire TV"

    /**
     * The biggest picture this TV's H.264 hardware decoder takes, e.g. {"w":1920,"h":1088} on a Fire TV Stick (2nd gen).
     * Sent to the PC / phone so they never send a bigger stream (the picture would stay black). WebRTC only uses hardware
     * H.264 decoders here, so the software ones (OMX.google.*, c2.android.*) are left out.
     */
    private val decoderLimit: JSONObject? by lazy {
        try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { c -> !c.isEncoder && !c.name.startsWith("OMX.google.") && !c.name.startsWith("c2.android.") &&
                    c.supportedTypes.any { it.equals("video/avc", ignoreCase = true) } }
                .mapNotNull { it.getCapabilitiesForType("video/avc").videoCapabilities }
                .maxByOrNull { it.supportedWidths.upper.toLong() * it.supportedHeights.upper }
                ?.let { JSONObject().put("w", it.supportedWidths.upper).put("h", it.supportedHeights.upper) }
        } catch (e: Exception) { null }.also { Log.i("Receiver", "H.264 decoder limit: $it") }
    }

    private var ws: WebSocket? = null
    private var host: PhoneHost? = null                 // phone mode only
    private var phoneMode = false
    private var pc: PeerConnection? = null
    private var videoTrack: VideoTrack? = null
    private var audioTrack: AudioTrack? = null
    private val pendingIce = ArrayList<IceCandidate>()
    private var remoteSet = false

    private var tvMuted = false          // controlled from the PC's sound panel; default: sound on
    private var tvVolume = 1.0
    private var failures = 0
    private var closed = false
    private val wifiLocks = ArrayList<WifiManager.WifiLock>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        holdWifi()
        phoneMode = intent.getStringExtra(MainActivity.EXTRA_MODE) == MainActivity.MODE_PHONE
        addr = intent.getStringExtra(MainActivity.EXTRA_ADDR) ?: if (phoneMode) "" else run { finish(); return }
        pcLabel = intent.getStringExtra(MainActivity.EXTRA_NAME) ?: addr

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions()
        )
        egl = EglBase.create()

        // Play as normal MEDIA (movie/music). WebRTC's default is "voice call" audio, which makes Bluetooth
        // switch to its low-quality hands-free profile (mono, 8-16 kHz) = tinny audio.
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        am.mode = AudioManager.MODE_NORMAL
        @Suppress("DEPRECATION") run { am.isSpeakerphoneOn = false }
        val adm = JavaAudioDeviceModule.builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setUseStereoOutput(true)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .createAudioDeviceModule()

        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .createPeerConnectionFactory()

        showStats = getSharedPreferences(OnboardingActivity.PREFS, MODE_PRIVATE).getBoolean("statsOn", false)
        buildUi()
        connect()
        ui.postDelayed(statsTick, 2000)
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        backdrop = BackdropView(this)
        root.addView(backdrop, FrameLayout.LayoutParams(-1, -1))   // shown while waiting; hidden during video (plain black bars)

        renderer = SurfaceViewRenderer(this).apply {
            init(egl.eglBaseContext, null)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            setEnableHardwareScaler(true)
            visibility = View.INVISIBLE
        }
        // Sized to the picture's own shape and centred, so it always fits inside the screen (black bars where the shapes
        // differ). A full-screen view would crop instead: SurfaceViewRenderer fills its view, cutting off the top and bottom
        // of a portrait phone or the sides of a wide one. It re-measures itself when the picture changes shape (rotation).
        root.addView(renderer, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        // Waiting screen: a centred glass card with the pairing code.
        idle = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        val d = Glass.dp(this, 1)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            background = Glass.panel(this@ReceiverActivity, 48)
            setPadding(72 * d, 48 * d, 72 * d, 48 * d)
        }
        card.addView(Glass.chip(this, if (phoneMode) "Cast from your phone" else "Connected to $pcLabel").also { headerView = it }, LinearLayout.LayoutParams(-2, -2))
        hintView = TextView(this).apply {
            text = if (phoneMode) "On your phone open Nav Cast, choose ${tvName()} and enter this code"
                   else "On $pcLabel open Nav Cast and enter this code"
            textSize = 22f; setTextColor(Glass.SUB); gravity = Gravity.CENTER
            setPadding(0, 28 * d, 0, 8 * d)
        }
        card.addView(hintView, LinearLayout.LayoutParams(-2, -2))
        codeView = TextView(this).apply {
            text = "------"; textSize = 112f; setTextColor(Glass.TEXT); letterSpacing = 0.18f
            typeface = Glass.light; gravity = Gravity.CENTER
        }
        card.addView(codeView, LinearLayout.LayoutParams(-2, -2))
        card.addView(TextView(this).apply {
            text = if (!phoneMode) addr else Glass.wifi(this@ReceiverActivity).first.let { net ->
                "The phone and this TV must be on the same Wi-Fi" + if (net == "Wi-Fi" || net.isBlank()) "" else " ($net)" }
            textSize = 18f; setTextColor(Glass.FAINT); gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-2, -2))
        idle.addView(card, LinearLayout.LayoutParams(-2, -2))
        root.addView(idle, FrameLayout.LayoutParams(-1, -1))

        statusView = TextView(this).apply {
            textSize = 16f; setTextColor(Glass.SUB); gravity = Gravity.END
            setShadowLayer(6f, 0f, 0f, Color.BLACK)     // stays readable over the video
        }
        root.addView(statusView, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, 32, 20) })
        setContentView(root)
        setStatus("connecting…")
    }

    private fun setStatus(t: String) { statusView.text = t }

    // ---------------- signaling ----------------

    private fun send(o: JSONObject) { host?.send(o) ?: ws?.send(o.toString()) }

    private fun connect() {
        if (closed) return
        if (phoneMode) { startPhoneHost(); return }
        val socket = http.newWebSocket(Request.Builder().url("ws://$addr").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                ui.post {
                    if (webSocket !== ws) return@post
                    failures = 0
                    setStatus("ready")
                    send(JSONObject().put("type", "register").put("name", tvName()).put("decoder", decoderLimit))
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                ui.post { if (webSocket === ws) handle(JSONObject(text)) }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { dropped(webSocket) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { dropped(webSocket) }
        })
        ws = socket
    }

    /** Phone mode: this TV is the server. */
    private fun startPhoneHost() {
        host = PhoneHost(tvName(), decoderLimit,
            onCode = { codeView.text = it; setStatus("ready") },
            onMessage = { handle(it) },
            onPhoneGone = { resetPeer() },
            onFailed = { setStatus(it) },
        ).also { it.start() }
    }

    private fun dropped(webSocket: WebSocket) {
        ui.post {
            if (webSocket !== ws || closed) return@post
            ws = null
            resetPeer()
            failures++
            if (failures >= 6) {            // PC probably moved or restarted: go back and rediscover
                finish()
                return@post
            }
            setStatus("reconnecting…")
            ui.postDelayed({ connect() }, 2000)
        }
    }

    private fun handle(m: JSONObject) {
        when (m.optString("type")) {
            "registered" -> {
                codeView.text = m.getString("code")
                val pcName = m.optString("pcName", pcLabel)
                headerView.text = "Connected to $pcName"
                hintView.text = "On $pcName open Nav Cast and enter this code"
            }
            "sender-joined" -> setStatus("sender connected")
            "offer" -> handleOffer(m.getJSONObject("offer"))
            "candidate" -> addRemoteCandidate(m.getJSONObject("candidate"))
            "stats-visible" -> setStats(m.optBoolean("show", true), announce = false)
            "audio-output" -> {
                tvMuted = m.optBoolean("muted", false)
                tvVolume = m.optDouble("volume", 1.0).coerceIn(0.0, 1.0)
                applyAudio()
            }
            "bye" -> resetPeer()
        }
    }

    // ---------------- WebRTC ----------------

    private fun handleOffer(offer: JSONObject) {
        resetPeer()
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN   // LAN only, no STUN/TURN
        }
        val p = factory.createPeerConnection(config, observer) ?: return
        pc = p
        val desc = SessionDescription(SessionDescription.Type.OFFER, offer.getString("sdp"))
        p.setRemoteDescription(object : SdpAdapter() {
            override fun onSetSuccess() {
                ui.post {
                    if (pc !== p) return@post
                    remoteSet = true
                    pendingIce.forEach { p.addIceCandidate(it) }
                    pendingIce.clear()
                    p.createAnswer(object : SdpAdapter() {
                        override fun onCreateSuccess(created: SessionDescription) {
                            // Accept stereo Opus (music quality) in the answer.
                            val sdp = created.description.replace(
                                Regex("(a=fmtp:\\d+ [^\\r\\n]*useinbandfec=1)"), "$1;stereo=1;sprop-stereo=1")
                            val answer = SessionDescription(SessionDescription.Type.ANSWER, sdp)
                            p.setLocalDescription(object : SdpAdapter() {
                                override fun onSetSuccess() {
                                    ui.post {
                                        send(JSONObject().put("type", "answer").put("answer",
                                            JSONObject().put("type", "answer").put("sdp", answer.description)))
                                    }
                                }
                            }, answer)
                        }
                    }, MediaConstraints())
                }
            }
        }, desc)
    }

    private fun addRemoteCandidate(c: JSONObject) {
        val sdp = c.optString("candidate")
        if (sdp.isEmpty()) return
        val ice = IceCandidate(c.optString("sdpMid", "0"), c.optInt("sdpMLineIndex", 0), sdp)
        val p = pc
        if (p != null && remoteSet) p.addIceCandidate(ice) else pendingIce.add(ice)
    }

    private val observer = object : PeerConnection.Observer {
        override fun onIceCandidate(c: IceCandidate) {
            ui.post {
                send(JSONObject().put("type", "candidate").put("candidate",
                    JSONObject().put("candidate", c.sdp).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex)))
            }
        }
        override fun onTrack(transceiver: RtpTransceiver) {
            val track = transceiver.receiver.track()
            ui.post {
                when (track) {
                    is VideoTrack -> {
                        videoTrack = track
                        track.addSink(renderer)
                        renderer.visibility = View.VISIBLE
                        idle.visibility = View.GONE
                        backdrop.visibility = View.GONE
                        setStatus("")
                    }
                    is AudioTrack -> { audioTrack = track; applyAudio() }
                }
            }
        }
        override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
            ui.post {
                when (s) {
                    PeerConnection.PeerConnectionState.FAILED,
                    PeerConnection.PeerConnectionState.CLOSED -> resetPeer()
                    PeerConnection.PeerConnectionState.CONNECTED -> setStatus("")
                    else -> {}
                }
            }
        }
        override fun onSignalingChange(s: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
        override fun onAddStream(s: MediaStream) {}
        override fun onRemoveStream(s: MediaStream) {}
        override fun onDataChannel(d: DataChannel) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(r: RtpReceiver, s: Array<out MediaStream>) {}
    }

    private fun applyAudio() {
        audioTrack?.setEnabled(!tvMuted)
        audioTrack?.setVolume(tvVolume)              // WebRTC volume is a gain: 1.0 = unchanged (>1 amplifies and distorts)
        send(JSONObject().put("type", "audio-state")
            .put("volume", Math.round(tvVolume * 100).toInt())
            .put("unlocked", true).put("muted", tvMuted)
            .put("audioTracks", if (audioTrack != null) 1 else 0).put("trackLive", audioTrack != null))
    }

    // ---------------- stats overlay (OK/Select button toggles it) ----------------

    // Stream info at the bottom of the screen. Select/OK toggles it; the choice is remembered.
    private var showStats = false
    /** OK on the remote. The sender is told too, so its Stream info switch shows the same. */
    private fun toggleStats() {
        setStats(!showStats, announce = true)
        send(JSONObject().put("type", "stats-visible").put("show", showStats))
    }
    /** [announce]: show a short message (when toggled from the remote). The PC tickbox sets it silently. */
    private fun setStats(on: Boolean, announce: Boolean) {
        showStats = on
        getSharedPreferences(OnboardingActivity.PREFS, MODE_PRIVATE).edit().putBoolean("statsOn", on).apply()
        if (videoTrack == null) return
        if (announce) {
            statusView.text = if (on) "Stream info on" else "Stream info hidden · press OK to show"
            ui.postDelayed({ if (!showStats) statusView.text = "" }, 2500)
        } else if (!on) statusView.text = ""
    }
    private val statsTick = object : Runnable {
        override fun run() {
            val p = pc
            if (p != null && showStats && videoTrack != null) {
                p.getStats { report ->
                    var line = ""
                    var audio = ""
                    for (s in report.statsMap.values) {
                        if (s.type == "inbound-rtp" && s.members["kind"] == "audio") {
                            val total = (s.members["totalSamplesReceived"] as? Number)?.toDouble() ?: 0.0
                            val concealed = (s.members["concealedSamples"] as? Number)?.toDouble() ?: 0.0
                            val jitterMs = ((s.members["jitter"] as? Number)?.toDouble() ?: 0.0) * 1000
                            audio = "\naudio: concealed ${if (total > 0) Math.round(concealed * 100 / total) else 0}% · " +
                                "jitter ${Math.round(jitterMs)} ms · lost ${s.members["packetsLost"] ?: 0}"
                        }
                        if (s.type == "inbound-rtp" && s.members["kind"] == "video") {
                            val codec = (report.statsMap[s.members["codecId"]]?.members?.get("mimeType") ?: "?").toString().removePrefix("video/")
                            line = "$codec · ${s.members["decoderImplementation"] ?: "?"} · " +
                                "${s.members["frameWidth"] ?: 0}x${s.members["frameHeight"] ?: 0} · " +
                                "${(s.members["framesPerSecond"] as? Number)?.toInt() ?: 0} fps · " +
                                "lost ${s.members["packetsLost"] ?: 0} · dropped ${s.members["framesDropped"] ?: 0}"
                        }
                    }
                    ui.post { if (videoTrack != null && showStats) statusView.text = line + audio }
                }
            } else if (!showStats && videoTrack != null && statusView.text.startsWith("Stream info").not()) statusView.text = ""
            ui.postDelayed(this, 2000)
        }
    }

    private fun resetPeer() {
        videoTrack?.removeSink(renderer)
        videoTrack = null; audioTrack = null
        pendingIce.clear(); remoteSet = false
        pc?.let { it.close(); it.dispose() }
        pc = null
        if (!closed) {
            renderer.clearImage()
            renderer.visibility = View.INVISIBLE
            idle.visibility = View.VISIBLE
            backdrop.visibility = View.VISIBLE
            if (ws != null || host != null) setStatus("ready")
        }
    }

    /**
     * Keep the Wi-Fi radio fully awake while this screen is open. With power saving, the radio naps between packets and
     * the router has to hold bursts for it: on a TV stick that means late or lost packets, i.e. stutter and blocky video.
     */
    private fun holdWifi() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        @Suppress("DEPRECATION")
        val modes = if (Build.VERSION.SDK_INT >= 29) listOf(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WifiManager.WIFI_MODE_FULL_LOW_LATENCY)
                    else listOf(WifiManager.WIFI_MODE_FULL_HIGH_PERF)
        for (mode in modes) try { wifiLocks.add(wm.createWifiLock(mode, "nav-cast-receiver-$mode").apply { setReferenceCounted(false); acquire() }) } catch (_: Exception) {}
    }

    // ---------------- lifecycle ----------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            toggleStats()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU) {
            finish()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        closed = true
        ui.removeCallbacksAndMessages(null)
        for (l in wifiLocks) try { l.release() } catch (_: Exception) {}
        wifiLocks.clear()
        ws?.close(1000, null); ws = null
        host?.stop(); host = null              // tells the phone the cast is over
        resetPeer()
        renderer.release()
        factory.dispose()
        egl.release()
        http.dispatcher.executorService.shutdown()
        super.onDestroy()
    }
}
