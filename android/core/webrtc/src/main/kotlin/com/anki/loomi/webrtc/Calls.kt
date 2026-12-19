package com.anki.loomi.webrtc

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.SystemClock
import android.view.View
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.decodeFromJsonElement
import org.webrtc.*
import java.nio.ByteBuffer
import java.util.UUID

/** 通话与实时陪伴控制面，不向界面暴露原生轨道或信令对象。 */
enum class Phase { Idle, Ringing, Connecting, Connected }
enum class SessionMode(val wire: String) {
    Voice("voice"),
    Video("video"),
    Listen("listen"),
    Watch("watch"),
    Sleep("sleep");

    companion object {
        fun fromWire(value: String, video: Boolean): SessionMode = when (value) {
            "listen" -> Listen
            "watch" -> Watch
            "video" -> Video
            else -> if (video) Video else Voice
        }
    }
}

data class Call(
    val phase: Phase = Phase.Idle,
    val mode: SessionMode = SessionMode.Voice,
    val isHost: Boolean = false,
    val video: Boolean = false,
    val error: String = "",
    val muted: Boolean = false,
    val speaker: Boolean = false,
    val sysAudioActive: Boolean = false,
    val sysAudioVolume: Float = 1f,
    val notice: String = "",
    /** 本次设备授权编号，普通来电为空。 */
    val sleepId: String = "",
    /** 定时挂断的单调时刻（毫秒），0 表示未启用。 */
    val endAt: Long = 0,
)

interface Calls {
    val sleep: SleepCalls
    val state: StateFlow<Call>
    fun dial(video: Boolean, focused: Boolean, urgent: Boolean)
    fun startCompanion(mode: SessionMode, projection: MediaProjection?, focused: Boolean, urgent: Boolean)
    fun accept()
    fun hangUp()
    fun toggleMute(): Unit
    fun toggleSpeaker(): Unit
    fun switchCamera(): Unit
    fun setSysAudioVolume(volume: Float): Unit
    fun setOnSessionEnded(callback: () -> Unit): Unit
    fun render(context: Context, self: Boolean): View
    fun detach(view: View)
    suspend fun receive(focused: () -> Boolean)
}

fun allowed(focused: Boolean, urgent: Boolean): Boolean = !focused || urgent

/** 所有原生回调串行移交主线程。每通会话使用独立 ID，拒绝上一代的迟到回调。 */
internal class Rtc(private val context: Context, private val api: Api, private val scope: CoroutineScope) : Calls {
    private val mutable = MutableStateFlow(Call())
    override val state: StateFlow<Call> = mutable.asStateFlow()
    private var connectionJob: Job? = null
    /** 独立控制同意和前台服务，仅在就绪后复用现有 WebRTC 语音协商。 */
    override val sleep: SleepCalls = SleepCalls(object : SleepMedia {
        override var call: Call
            get() = mutable.value
            set(value) { mutable.value = value }
        override fun open(offer: String?): Unit {
            val token = Signal(call.sleepId, "sleep", mode = "sleep", sdp = offer.orEmpty())
            active = token
            connect(token, offer != null, SessionMode.Sleep, call.isHost)
        }
        override fun answer(sdp: String): Unit {
            applyRemote(Signal(call.sleepId, "answer", sdp = sdp), false)
        }
        override fun ice(signal: Signal): Unit = addCandidate(signal)
        override fun release(error: String): Unit = releaseMedia(error)
    }, SystemClock::elapsedRealtime)

    private val egl by lazy { EglBase.create() }
    private val factory by lazy {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context)
            .createInitializationOptions())
        PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext)).createPeerConnectionFactory()
    }

    private var active: Signal? = null
    private var peer: PeerConnection? = null
    private var audio: AudioSource? = null
    private var mic: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var capturer: VideoCapturer? = null
    private var texture: SurfaceTextureHelper? = null
    private var local: VideoTrack? = null
    private var remote: VideoTrack? = null
    private var sysAudioChannel: DataChannel? = null
    private val sysAudioBridge = SystemAudioBridge()
    private var activeProjection: MediaProjection? = null
    private var onSessionEnded: (() -> Unit)? = null

    private val sinks = mutableMapOf<SurfaceViewRenderer, Boolean>()
    private val candidates = mutableListOf<IceCandidate>()
    private val outgoing = mutableListOf<Signal>()
    private var sentDescription = false
    private var remoteReady = false
    private var timeout: Job? = null

    override fun setOnSessionEnded(callback: () -> Unit) {
        onSessionEnded = callback
    }

    override fun render(context: Context, self: Boolean): View {
        val renderer = SurfaceViewRenderer(context)
        renderer.init(egl.eglBaseContext, null)
        renderer.setZOrderMediaOverlay(self)
        val cur = state.value
        val mirror = self && cur.mode == SessionMode.Video
        renderer.setMirror(mirror)
        if (cur.mode == SessionMode.Watch) {
            renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        }
        sinks[renderer] = self
        (if (self) local else remote)?.addSink(renderer)
        return renderer
    }

    override fun detach(view: View) {
        val sink = view as SurfaceViewRenderer
        (if (sinks.remove(sink) == true) local else remote)?.removeSink(sink)
        sink.release()
    }

    override suspend fun receive(focused: () -> Boolean) {
        try {
            api.events.filter { it.type == "webrtc.signal" }.collect { event ->
                val signal = try { codec.decodeFromJsonElement<Signal>(event.data) }
                catch (_: IllegalArgumentException) { return@collect }
                if (signal.callId.isBlank() || signal.mode == SessionMode.Sleep.wire) return@collect
                if (sleep.active) {
                    if (signal.kind == "offer" || signal.kind == "urgent") write(Signal(signal.callId, "busy"))
                    return@collect
                }
                if (signal.kind == "offer" || signal.kind == "urgent") {
                    if (active != null || !allowed(focused(), signal.kind == "urgent")) {
                        write(Signal(signal.callId, "busy"))
                    } else {
                        val mode = SessionMode.fromWire(signal.mode, signal.video)
                        begin(signal, Phase.Ringing, mode, isHost = false)
                    }
                } else if (active?.callId == signal.callId) {
                    when (signal.kind) {
                        "answer" -> applyRemote(signal, false)
                        "ice" -> addCandidate(signal)
                        "bye" -> finish()
                        "busy" -> finish("对方正在忙")
                    }
                }
            }
        } finally { finish() }
    }

    private fun addCandidate(signal: Signal): Unit {
        val ice = IceCandidate(signal.mid, signal.index, signal.candidate)
        if (remoteReady) peer?.addIceCandidate(ice) else candidates.add(ice)
    }

    private fun begin(signal: Signal, phase: Phase, mode: SessionMode, isHost: Boolean, notice: String = "") {
        active = signal
        val defaultMuted = mode == SessionMode.Listen || mode == SessionMode.Watch
        mutable.value = Call(
            phase = phase,
            mode = mode,
            isHost = isHost,
            video = signal.video,
            muted = defaultMuted,
            notice = notice,
        )
        timeout?.cancel()
        timeout = scope.launch {
            delay(60000)
            if (active == signal && state.value.phase != Phase.Connected) hangUp()
        }
    }

    override fun dial(video: Boolean, focused: Boolean, urgent: Boolean) {
        if (!allowed(focused, urgent) || active != null || sleep.active) return
        val mode = if (video) SessionMode.Video else SessionMode.Voice
        val call = Signal(UUID.randomUUID().toString(), if (urgent) "urgent" else "offer", video, mode = mode.wire)
        begin(call, Phase.Connecting, mode, isHost = true)
        connect(call, false, mode, isHost = true)
    }

    override fun startCompanion(mode: SessionMode, projection: MediaProjection?, focused: Boolean, urgent: Boolean) {
        if (!allowed(focused, urgent) || active != null || sleep.active || mode == SessionMode.Sleep) {
            runCatching { projection?.stop() }
            onSessionEnded?.invoke()
            return
        }
        activeProjection = projection
        val hasVideo = mode == SessionMode.Watch && projection != null
        val notice = when {
            mode == SessionMode.Listen && projection == null ->
                if (Build.VERSION.SDK_INT < 29) "当前系统版本低于 Android 10，仅支持麦克风连麦" else "未开启系统音频共享，已进入麦克风连麦"
            else -> ""
        }
        val call = Signal(UUID.randomUUID().toString(), if (urgent) "urgent" else "offer", hasVideo, mode = mode.wire)
        begin(call, Phase.Connecting, mode, isHost = true, notice = notice)
        connect(call, answer = false, mode = mode, isHost = true)
    }

    override fun accept() {
        val call = active ?: return
        if (state.value.phase != Phase.Ringing) return
        val mode = SessionMode.fromWire(call.mode, call.video)
        mutable.value = mutable.value.copy(phase = Phase.Connecting)
        connect(call, answer = true, mode = mode, isHost = false)
    }

    private fun connect(call: Signal, answer: Boolean, mode: SessionMode, isHost: Boolean) {
        connectionJob = scope.launch {
            try {
                val ice = api.ice().iceServers.map {
                    PeerConnection.IceServer.builder(it.urls).setUsername(it.username)
                        .setPassword(it.credential).createIceServer()
                }
                if (active !== call) return@launch
                if (mode == SessionMode.Sleep && !sleep.authorized(call.callId)) return@launch
                val pc = checkNotNull(factory.createPeerConnection(PeerConnection.RTCConfiguration(ice), Observer(call, mode, isHost)))
                peer = pc
                val source = factory.createAudioSource(MediaConstraints())
                audio = source
                val track = factory.createAudioTrack("mic", source)
                // 一起听/一起看默认闭麦不抢音，点击 🎤 可随时实时开麦混音
                if (mode == SessionMode.Listen || mode == SessionMode.Watch) {
                    track.setEnabled(false)
                }
                mic = track
                pc.addTrack(track, listOf("loomi"))

                if (isHost && (mode == SessionMode.Listen || mode == SessionMode.Watch)) {
                    val init = DataChannel.Init().apply { ordered = false; maxRetransmits = 0 }
                    val dc = pc.createDataChannel("sysaudio", init)
                    sysAudioChannel = dc
                    dc.registerObserver(object : DataChannel.Observer {
                        override fun onBufferedAmountChange(previousAmount: Long) = Unit
                        override fun onStateChange() {
                            if (dc.state() == DataChannel.State.OPEN) {
                                dispatch(call) { startHostSysAudio(dc) }
                            }
                        }
                        override fun onMessage(buffer: DataChannel.Buffer) = Unit
                    })
                }

                if (mode == SessionMode.Video && call.video) {
                    startCamera(pc)
                } else if (mode == SessionMode.Watch && isHost && activeProjection != null) {
                    startScreenShare(pc, activeProjection!!)
                }

                if (answer) applyRemote(call, true) else create(call, false)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (active === call) finish("连接失败，请检查权限与中继配置") }
        }
    }

    private fun startHostSysAudio(dc: DataChannel) {
        val proj = activeProjection ?: return
        val started = sysAudioBridge.startCapture(proj) { packet ->
            if (dc.state() == DataChannel.State.OPEN) {
                dc.send(DataChannel.Buffer(ByteBuffer.wrap(packet), true))
            }
        }
        mutable.value = mutable.value.copy(
            sysAudioActive = started,
            notice = if (started) mutable.value.notice else "未能开启系统音频内录，请点击开麦语音",
        )
    }

    private fun startCamera(pc: PeerConnection) {
        val cameras = Camera2Enumerator(context)
        val id = cameras.deviceNames.firstOrNull { cameras.isFrontFacing(it) } ?: cameras.deviceNames.first()
        val capture = checkNotNull(cameras.createCapturer(id, null))
        capturer = capture
        val source = factory.createVideoSource(false)
        videoSource = source
        texture = SurfaceTextureHelper.create("LoomiCamera", egl.eglBaseContext)
        capture.initialize(texture, context, source.capturerObserver)
        capture.startCapture(640, 480, 24)
        val track = factory.createVideoTrack("camera", source)
        local = track
        sinks.filterValues { it }.keys.forEach(track::addSink)
        pc.addTrack(track, listOf("loomi"))
    }

    private fun startScreenShare(pc: PeerConnection, projection: MediaProjection) {
        val metrics = context.resources.displayMetrics
        val rawW = metrics.widthPixels.coerceAtLeast(720)
        val rawH = metrics.heightPixels.coerceAtLeast(1280)
        val scale = (720f / minOf(rawW, rawH)).coerceAtMost(1f)
        val capW = ((rawW * scale).toInt() and 0xFFFE).coerceAtLeast(360)
        val capH = ((rawH * scale).toInt() and 0xFFFE).coerceAtLeast(640)

        val screenCapturer = ProjectionScreenCapturer(projection) {
            scope.launch { hangUp() }
        }
        capturer = screenCapturer
        val source = factory.createVideoSource(true)
        videoSource = source
        texture = SurfaceTextureHelper.create("LoomiScreen", egl.eglBaseContext)
        screenCapturer.initialize(texture, context, source.capturerObserver)
        screenCapturer.startCapture(capW, capH, 20)
        val track = factory.createVideoTrack("screen", source)
        local = track
        pc.addTrack(track, listOf("loomi"))
    }

    private fun write(signal: Signal, after: () -> Unit = {}) {
        if (signal.mode == SessionMode.Sleep.wire) {
            sleep.signal(signal)
            if (sleep.active) after()
            return
        }
        scope.launch {
            try {
                api.signal("webrtc.signal", signal)
                if (!sleep.active && active?.callId == signal.callId) after()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (!sleep.active && active?.callId == signal.callId) finish("信令连接中断") }
        }
    }

    private fun create(call: Signal, answer: Boolean) {
        val observer = Sdp(call, created = { description ->
            peer?.setLocalDescription(Sdp(call, applied = {
                write(Signal(call.callId, if (answer) "answer" else call.kind, call.video, description.description, mode = call.mode)) {
                    sentDescription = true
                    outgoing.forEach { write(it) }
                    outgoing.clear()
                }
            }), description)
        })
        if (answer) peer?.createAnswer(observer, MediaConstraints()) else peer?.createOffer(observer, MediaConstraints())
    }

    private fun applyRemote(signal: Signal, offer: Boolean) {
        val call = active ?: return
        val type = if (offer) SessionDescription.Type.OFFER else SessionDescription.Type.ANSWER
        peer?.setRemoteDescription(Sdp(call, applied = {
            remoteReady = true
            candidates.forEach { peer?.addIceCandidate(it) }
            candidates.clear()
            if (offer) create(call, true)
        }), SessionDescription(type, signal.sdp))
    }

    private fun dispatch(call: Signal, block: () -> Unit) {
        scope.launch { if (active === call) block() }
    }

    private inner class Sdp(private val call: Signal, val created: (SessionDescription) -> Unit = {},
        val applied: () -> Unit = {}) : SdpObserver {
        override fun onCreateSuccess(value: SessionDescription) = dispatch(call) { created(value) }
        override fun onSetSuccess() = dispatch(call, applied)
        override fun onCreateFailure(reason: String) = dispatch(call) { finish("无法协商媒体") }
        override fun onSetFailure(reason: String) = onCreateFailure(reason)
    }

    private inner class Observer(val call: Signal, val mode: SessionMode, val isHost: Boolean) : PeerConnection.Observer {
        override fun onConnectionChange(value: PeerConnection.PeerConnectionState) = dispatch(call) {
            if (value == PeerConnection.PeerConnectionState.CONNECTED) {
                if (mode == SessionMode.Sleep) sleep.connected(call.callId)
                else mutable.value = mutable.value.copy(phase = Phase.Connected)
            }
            if (value == PeerConnection.PeerConnectionState.FAILED ||
                (mode == SessionMode.Sleep && (value == PeerConnection.PeerConnectionState.DISCONNECTED ||
                    value == PeerConnection.PeerConnectionState.CLOSED))) finish("连接失败")
        }
        override fun onIceCandidate(ice: IceCandidate) = dispatch(call) {
            val signal = Signal(call.callId, "ice", candidate = ice.sdp, mid = ice.sdpMid.orEmpty(), index = ice.sdpMLineIndex, mode = call.mode)
            if (sentDescription) write(signal) else outgoing.add(signal)
        }
        override fun onTrack(transceiver: RtpTransceiver) = dispatch(call) {
            val track = transceiver.receiver.track() as? VideoTrack ?: return@dispatch
            remote = track
            sinks.filterValues { !it }.keys.forEach(track::addSink)
        }
        override fun onDataChannel(channel: DataChannel) {
            if (channel.label() != "sysaudio" || isHost || mode == SessionMode.Sleep) return
            sysAudioChannel = channel
            sysAudioBridge.startPlayback()
            dispatch(call) { mutable.value = mutable.value.copy(sysAudioActive = true) }
            channel.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                override fun onStateChange() = Unit
                override fun onMessage(buffer: DataChannel.Buffer) {
                    if (!buffer.binary) return
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    sysAudioBridge.feedPacket(bytes)
                }
            })
        }
        override fun onIceCandidatesRemoved(values: Array<out IceCandidate>) = Unit
        override fun onSignalingChange(value: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(value: PeerConnection.IceConnectionState) = Unit
        override fun onIceConnectionReceivingChange(value: Boolean) = Unit
        override fun onIceGatheringChange(value: PeerConnection.IceGatheringState) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    private val manager by lazy { context.getSystemService(AudioManager::class.java) }
    private var previousSpeaker: Boolean? = null

    override fun toggleMute() {
        val before = mutable.value
        if (mic?.setEnabled(before.muted) == true) mutable.value = before.copy(muted = !before.muted)
    }

    override fun setSysAudioVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        sysAudioBridge.setVolume(clamped)
        mutable.value = mutable.value.copy(sysAudioVolume = clamped)
    }

    /** 新系统使用应用级通信设备路由，旧系统记录并恢复原来的免提设置。 */
    @Suppress("DEPRECATION")
    override fun toggleSpeaker() {
        if (active == null) return
        val enable = !mutable.value.speaker
        if (Build.VERSION.SDK_INT >= 31) {
            if (enable) {
                val output = manager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                } ?: return
                if (!manager.setCommunicationDevice(output)) return
            } else manager.clearCommunicationDevice()
        } else {
            if (previousSpeaker == null) previousSpeaker = manager.isSpeakerphoneOn
            manager.isSpeakerphoneOn = enable
        }
        mutable.value = mutable.value.copy(speaker = enable)
    }

    override fun switchCamera() {
        val session = active ?: return
        (capturer as? CameraVideoCapturer)?.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(front: Boolean) = dispatch(session) {
                sinks.filterValues { it }.keys.forEach { it.setMirror(front) }
            }
            override fun onCameraSwitchError(reason: String) = Unit
        })
    }

    @Suppress("DEPRECATION")
    private fun restoreSpeaker() {
        if (Build.VERSION.SDK_INT >= 31) {
            if (mutable.value.speaker) manager.clearCommunicationDevice()
        } else previousSpeaker?.let { manager.isSpeakerphoneOn = it }
        previousSpeaker = null
    }

    override fun hangUp() {
        if (sleep.active) return sleep.end()
        active?.let { write(Signal(it.callId, "bye")) }
        finish()
    }

    private fun finish(error: String = "") {
        if (sleep.active) sleep.end(error) else releaseMedia(error)
    }

    /** 失效先于原生销毁，防止迟到的 SDP 或 ICE 进入下一通。 */
    private fun releaseMedia(error: String): Unit {
        active = null
        connectionJob?.cancel()
        connectionJob = null
        runCatching { restoreSpeaker() }
        timeout?.cancel()
        sysAudioBridge.stop()
        runCatching { sysAudioChannel?.close(); sysAudioChannel?.dispose() }
        sysAudioChannel = null
        runCatching { capturer?.stopCapture() }
        runCatching { capturer?.dispose() }
        capturer = null
        runCatching { activeProjection?.stop() }
        activeProjection = null
        onSessionEnded?.invoke()
        sinks.forEach { (sink, self) -> (if (self) local else remote)?.removeSink(sink) }
        remote = null
        runCatching { peer?.dispose() }
        peer = null
        runCatching { local?.dispose() }
        local = null
        runCatching { mic?.dispose() }
        mic = null
        runCatching { audio?.dispose() }
        audio = null
        runCatching { videoSource?.dispose() }
        videoSource = null
        runCatching { texture?.dispose() }
        texture = null
        remoteReady = false
        sentDescription = false
        candidates.clear()
        outgoing.clear()
        mutable.value = Call(error = error)
    }
}
