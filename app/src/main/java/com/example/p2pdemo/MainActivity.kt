package com.example.p2pdemo

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.socket.client.IO
import io.socket.client.Socket
import org.json.JSONObject
import org.webrtc.*
import java.util.LinkedList

class MainActivity : AppCompatActivity() {

    // --- UI 控件 ---
    private lateinit var localView: SurfaceViewRenderer
    private lateinit var remoteView: SurfaceViewRenderer
    private lateinit var btnJoin: Button
    private lateinit var etRoomId: EditText

    // --- WebRTC 核心对象 ---
    private lateinit var rootEglBase: EglBase
    private lateinit var factory: PeerConnectionFactory
    private var peerConnection: PeerConnection? = null
    private var localVideoTrack: VideoTrack? = null
    private var localAudioTrack: AudioTrack? = null
    private var videoCapturer: VideoCapturer? = null

    // --- 信令相关 ---
    private var mSocket: Socket? = null
    private val SIGNALING_URL = "https://www.kellyrtc.cn" // 你的域名
    private var isInitiator = false // 是否是发起方(第1个人)
    private var roomId = "1001"

    // --- 权限相关 ---
    private val PERMISSION_REQUEST_CODE = 101

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // 1. 初始化控件
        localView = findViewById(R.id.local_view_renderer)
        remoteView = findViewById(R.id.remote_view_renderer)
        btnJoin = findViewById(R.id.btn_join)
        etRoomId = findViewById(R.id.et_room_id)

        // 2. 检查权限
        if (checkPermissions()) {
            initWebRTC()
        } else {
            requestPermissions()
        }

        // 3. 按钮点击：开始连接信令服务器
        btnJoin.setOnClickListener {
            roomId = etRoomId.text.toString()
            if (roomId.isNotEmpty()) {
                startSignaling() // <--- 入口
                btnJoin.isEnabled = false // 防止重复点击
                Toast.makeText(this, "正在连接房间: $roomId...", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // =========================================================================
    // 第一部分：WebRTC 基础初始化 (和你之前的一样，增加了 createPeerConnection)
    // =========================================================================
    private fun initWebRTC() {
        rootEglBase = EglBase.create()

        // 配置渲染器
        localView.init(rootEglBase.eglBaseContext, null)
        localView.setMirror(true)
        localView.setZOrderMediaOverlay(true) // 覆盖在远端画面之上

        remoteView.init(rootEglBase.eglBaseContext, null)
        remoteView.setMirror(false)

        // 初始化 Factory
        val initOptions = PeerConnectionFactory.InitializationOptions.builder(this)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(initOptions)

        val options = PeerConnectionFactory.Options()
        val encoderFactory = DefaultVideoEncoderFactory(rootEglBase.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(rootEglBase.eglBaseContext)

        factory = PeerConnectionFactory.builder()
            .setOptions(options)
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()

        // 启动本地预览
        startLocalMedia()
    }

    private fun startLocalMedia() {
        // 1. 视频
        videoCapturer = createCameraCapturer(Camera2Enumerator(this))
        val videoSource = factory.createVideoSource(false)
        videoCapturer?.initialize(SurfaceTextureHelper.create("CaptureThread", rootEglBase.eglBaseContext), applicationContext, videoSource.capturerObserver)
        videoCapturer?.startCapture(1280, 720, 30)
        localVideoTrack = factory.createVideoTrack("ARDAMSv0", videoSource)
        localVideoTrack?.addSink(localView) // 显示自己

        // 2. 音频
        val audioSource = factory.createAudioSource(MediaConstraints())
        localAudioTrack = factory.createAudioTrack("ARDAMSa0", audioSource)
    }

    // =========================================================================
    // 第二部分：信令逻辑 (Socket.io) - 连接与消息分发
    // =========================================================================
    private fun startSignaling() {
        try {
            val options = IO.Options()
            options.transports = arrayOf("websocket") // 强制 WebSocket

            mSocket = IO.socket(SIGNALING_URL, options)

            // 监听连接成功
            mSocket?.on(Socket.EVENT_CONNECT) {
                Log.d("P2P", "Socket Connected!")
                // 连接成功后，发送加入房间请求
                mSocket?.emit("join", roomId)
            }

            // 监听房间事件
            mSocket?.on("created") {
                isInitiator = true
                Log.d("P2P", "Room created, I am initiator")
                runOnUiThread { Toast.makeText(this, "房间创建，等待对方...", Toast.LENGTH_SHORT).show() }
            }

            mSocket?.on("joined") {
                isInitiator = false
                Log.d("P2P", "Room joined, I am follower")
                runOnUiThread { Toast.makeText(this, "已加入房间，准备通话", Toast.LENGTH_SHORT).show() }
            }

            mSocket?.on("ready") {
                Log.d("P2P", "Room Ready! Start P2P Handshake")
                // 房间人满，如果是发起者，开始呼叫
                if (isInitiator) {
                    createPeerConnection()
                    doCreateOffer()
                }
            }

            // 监听信令消息 (Offer, Answer, Candidate)
            mSocket?.on("message") { args ->
                val data = args[0] as JSONObject
                val type = data.optString("type")
                Log.d("P2P", "Received Message: $type")

                when (type) {
                    "offer" -> handleRemoteOffer(data)
                    "answer" -> handleRemoteAnswer(data)
                    "candidate" -> handleRemoteCandidate(data)
                }
            }

            mSocket?.connect()

        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // =========================================================================
    // 第三部分：核心 P2P 逻辑 (PeerConnection & SDP)
    // =========================================================================

    // 1. 创建连接对象
    private fun createPeerConnection() {
        if (peerConnection != null) return

        val iceServers = LinkedList<PeerConnection.IceServer>()
        // 使用 Google 免费的 STUN 服务器 (用于穿透 NAT)
        iceServers.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers)
        rtcConfig.tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
        rtcConfig.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        rtcConfig.rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        rtcConfig.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY

        // 创建 PeerConnection
        peerConnection = factory.createPeerConnection(rtcConfig, object : CustomPeerConnectionObserver() {
            // A. 当发现本地网络地址 (ICE Candidate) 时 -> 发送给对方
            override fun onIceCandidate(candidate: IceCandidate) {
                sendIceCandidate(candidate)
            }

            // B. 当收到对方的视频流时 -> 显示在 remoteView 上
            override fun onAddStream(stream: MediaStream) {
                if (stream.videoTracks.isNotEmpty()) {
                    val remoteVideoTrack = stream.videoTracks[0]
                    runOnUiThread {
                        remoteVideoTrack.addSink(remoteView)
                    }
                }
            }
        })

        // 将本地摄像头和麦克风添加到连接中
        peerConnection?.addTrack(localVideoTrack, listOf("stream1"))
        peerConnection?.addTrack(localAudioTrack, listOf("stream1"))
    }

    // 2. 发起呼叫 (Create Offer)
    private fun doCreateOffer() {
        peerConnection?.createOffer(object : CustomSdpObserver() {
            override fun onCreateSuccess(sdp: SessionDescription) {
                // 1. 设置本地 SDP
                peerConnection?.setLocalDescription(CustomSdpObserver(), sdp)
                // 2. 发送 Offer 给对方
                sendSdp("offer", sdp)
            }
        }, MediaConstraints())
    }

    // 3. 处理对方的 Offer (我是接收方)
    private fun handleRemoteOffer(data: JSONObject) {
        if (peerConnection == null) createPeerConnection()

        val sdpString = data.optString("sdp")
        val remoteSdp = SessionDescription(SessionDescription.Type.OFFER, sdpString)

        // 1. 设置远端 Offer
        peerConnection?.setRemoteDescription(CustomSdpObserver(), remoteSdp)

        // 2. 创建 Answer (应答)
        peerConnection?.createAnswer(object : CustomSdpObserver() {
            override fun onCreateSuccess(sdp: SessionDescription) {
                // 3. 设置本地 Answer
                peerConnection?.setLocalDescription(CustomSdpObserver(), sdp)
                // 4. 发送 Answer 给对方
                sendSdp("answer", sdp)
            }
        }, MediaConstraints())
    }

    // 4. 处理对方的 Answer (我是发起方)
    private fun handleRemoteAnswer(data: JSONObject) {
        val sdpString = data.optString("sdp")
        val remoteSdp = SessionDescription(SessionDescription.Type.ANSWER, sdpString)
        // 设置远端 Answer，握手完成
        peerConnection?.setRemoteDescription(CustomSdpObserver(), remoteSdp)
    }

    // 5. 处理对方的 ICE Candidate (网络路径)
    private fun handleRemoteCandidate(data: JSONObject) {
        val candidateStr = data.optString("candidate")
        val sdpMid = data.optString("id") // 注意：有的 socket 客户端可能发的是 sdpMid
        val sdpMLineIndex = data.optInt("label")

        val candidate = IceCandidate(sdpMid, sdpMLineIndex, candidateStr)
        peerConnection?.addIceCandidate(candidate)
    }

    // =========================================================================
    // 第四部分：辅助发送方法
    // =========================================================================
    private fun sendSdp(type: String, sdp: SessionDescription) {
        val json = JSONObject()
        json.put("type", type)
        json.put("sdp", sdp.description)

        val message = JSONObject()
        message.put("roomId", roomId)
        message.put("payload", json)

        mSocket?.emit("message", message)
    }

    private fun sendIceCandidate(candidate: IceCandidate) {
        val json = JSONObject()
        json.put("type", "candidate")
        json.put("label", candidate.sdpMLineIndex)
        json.put("id", candidate.sdpMid)
        json.put("candidate", candidate.sdp)

        val message = JSONObject()
        message.put("roomId", roomId)
        message.put("payload", json)

        mSocket?.emit("message", message)
    }

    // =========================================================================
    // 杂项：简化回调接口 (为了减少代码行数，避免满屏的TODO)
    // =========================================================================
    open class CustomPeerConnectionObserver : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) { Log.d("WebRTC", "IceConnectionState: $state") }
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
        override fun onIceCandidate(candidate: IceCandidate) {} // 外部重写
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onAddStream(stream: MediaStream) {} // 外部重写
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(channel: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
    }

    open class CustomSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {} // 外部重写
        override fun onSetSuccess() { Log.d("WebRTC", "Set SDP Success") }
        override fun onCreateFailure(s: String?) { Log.e("WebRTC", "Create SDP Failed: $s") }
        override fun onSetFailure(s: String?) { Log.e("WebRTC", "Set SDP Failed: $s") }
    }

    private fun createCameraCapturer(enumerator: CameraEnumerator): VideoCapturer? {
        val deviceNames = enumerator.deviceNames
        for (deviceName in deviceNames) {
            if (enumerator.isFrontFacing(deviceName)) {
                return enumerator.createCapturer(deviceName, null)
            }
        }
        for (deviceName in deviceNames) {
            if (!enumerator.isBackFacing(deviceName)) {
                return enumerator.createCapturer(deviceName, null)
            }
        }
        return null
    }

    private fun checkPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPermissions() {
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), PERMISSION_REQUEST_CODE)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            initWebRTC()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mSocket?.disconnect()
        peerConnection?.close()
        localView.release()
        remoteView.release()
        videoCapturer?.dispose()
        factory.dispose()
        rootEglBase.release()
    }
}