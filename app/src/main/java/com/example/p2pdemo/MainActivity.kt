//package com.example.p2pdemo
//
//import android.os.Bundle
//import androidx.activity.ComponentActivity
//import androidx.activity.compose.setContent
//import androidx.activity.enableEdgeToEdge
//import androidx.compose.foundation.layout.fillMaxSize
//import androidx.compose.foundation.layout.padding
//import androidx.compose.material3.Scaffold
//import androidx.compose.material3.Text
//import androidx.compose.runtime.Composable
//import androidx.compose.ui.Modifier
//import androidx.compose.ui.tooling.preview.Preview
//import com.example.p2pdemo.ui.theme.P2pdemoTheme
//
//class MainActivity : ComponentActivity() {
//    override fun onCreate(savedInstanceState: Bundle?) {
//        super.onCreate(savedInstanceState)
//        enableEdgeToEdge()
//        setContent {
//            P2pdemoTheme {
//                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
//                    Greeting(
//                        name = "Android",
//                        modifier = Modifier.padding(innerPadding)
//                    )
//                }
//            }
//        }
//    }
//}
//
//@Composable
//fun Greeting(name: String, modifier: Modifier = Modifier) {
//    Text(
//        text = "Hello $name!",
//        modifier = modifier
//    )
//}
//
//@Preview(showBackground = true)
//@Composable
//fun GreetingPreview() {
//    P2pdemoTheme {
//        Greeting("Android")
//    }
//}





//package com.example.webrtcdemo // ⚠️请将这一行改成你自己项目实际的包名！
package com.example.p2pdemo

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.webrtc.*

class MainActivity : AppCompatActivity() {

    // UI 控件
    private lateinit var localView: SurfaceViewRenderer
    private lateinit var remoteView: SurfaceViewRenderer
    private lateinit var btnJoin: Button
    private lateinit var etRoomId: EditText

    // WebRTC 核心对象
    private lateinit var rootEglBase: EglBase
    private lateinit var factory: PeerConnectionFactory
    private var videoCapturer: VideoCapturer? = null
    private var localVideoTrack: VideoTrack? = null
    private var localAudioTrack: AudioTrack? = null

    // 权限请求码
    private val PERMISSION_REQUEST_CODE = 101

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // 1. 绑定 UI
        localView = findViewById(R.id.local_view_renderer)
        remoteView = findViewById(R.id.remote_view_renderer)
        btnJoin = findViewById(R.id.btn_join)
        etRoomId = findViewById(R.id.et_room_id)

        // 2. 检查权限，如果有权限则初始化 WebRTC，否则去申请
        if (checkPermissions()) {
            initWebRTC()
        } else {
            requestPermissions()
        }

        // 3. 按钮点击事件（暂时留空，后面写信令逻辑）
        btnJoin.setOnClickListener {
            val roomId = etRoomId.text.toString()
            Toast.makeText(this, "准备加入房间: $roomId", Toast.LENGTH_SHORT).show()
        }
    }

    private fun initWebRTC() {
        // --- A. 初始化 EglBase (用于处理视频渲染的 OpenGL 上下文) ---
        rootEglBase = EglBase.create()

        // --- B. 初始化 SurfaceViewRenderer ---
        // 本地画面：开启镜像，Z轴置顶
        localView.init(rootEglBase.eglBaseContext, null)
        localView.setMirror(true)
        localView.setZOrderMediaOverlay(true)

        // 远端画面
        remoteView.init(rootEglBase.eglBaseContext, null)
        remoteView.setMirror(false)

        // --- C. 初始化 PeerConnectionFactory ---
        val initOptions = PeerConnectionFactory.InitializationOptions.builder(this)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(initOptions)

        val options = PeerConnectionFactory.Options()

        // 使用默认的编解码工厂
        val videoEncoderFactory = DefaultVideoEncoderFactory(rootEglBase.eglBaseContext, true, true)
        val videoDecoderFactory = DefaultVideoDecoderFactory(rootEglBase.eglBaseContext)

        factory = PeerConnectionFactory.builder()
            .setOptions(options)
            .setVideoEncoderFactory(videoEncoderFactory)
            .setVideoDecoderFactory(videoDecoderFactory)
            .createPeerConnectionFactory()

        // --- D. 创建本地媒体流 ---
        startLocalVideo()
        startLocalAudio()
    }

    private fun startLocalVideo() {
        // 1. 获取视频采集器 (Camera2)
        videoCapturer = createCameraCapturer(Camera2Enumerator(this))

        if (videoCapturer == null) {
            Toast.makeText(this, "未找到摄像设备", Toast.LENGTH_LONG).show()
            return
        }

        // 2. 创建 VideoSource
        // isScreencast: false (因为是摄像头，不是录屏)
        val videoSource = factory.createVideoSource(false)

        // 3. 开始采集 (宽, 高, 帧率)
        videoCapturer?.initialize(
            SurfaceTextureHelper.create("CaptureThread", rootEglBase.eglBaseContext),
            applicationContext,
            videoSource.capturerObserver
        )
        videoCapturer?.startCapture(1280, 720, 30)

        // 4. 创建 VideoTrack
        localVideoTrack = factory.createVideoTrack("ARDAMSv0", videoSource)

        // 5. 将 VideoTrack 绑定到 UI 控件上进行预览
        localVideoTrack?.addSink(localView)
    }

    private fun startLocalAudio() {
        val audioSource = factory.createAudioSource(MediaConstraints())
        localAudioTrack = factory.createAudioTrack("ARDAMSa0", audioSource)
    }

    /**
     * 辅助方法：遍历设备寻找合适的摄像头
     * 优先前置，其次后置
     */
    private fun createCameraCapturer(enumerator: CameraEnumerator): VideoCapturer? {
        val deviceNames = enumerator.deviceNames

        // 1. 尝试找前置摄像头
        for (deviceName in deviceNames) {
            if (enumerator.isFrontFacing(deviceName)) {
                val capturer = enumerator.createCapturer(deviceName, null)
                if (capturer != null) return capturer
            }
        }

        // 2. 如果没有前置，找后置摄像头
        for (deviceName in deviceNames) {
            if (!enumerator.isBackFacing(deviceName)) {
                val capturer = enumerator.createCapturer(deviceName, null)
                if (capturer != null) return capturer
            }
        }
        return null
    }

    // --- 权限相关逻辑 ---

    private fun checkPermissions(): Boolean {
        val camera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
        val audio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
        return camera == PackageManager.PERMISSION_GRANTED && audio == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPermissions() {
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
            PERMISSION_REQUEST_CODE
        )
    }

    // 用户处理完权限弹窗后的回调
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                // 权限都给了，初始化 WebRTC
                initWebRTC()
            } else {
                Toast.makeText(this, "必须授予相机和录音权限才能使用", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // 记得释放资源，防止内存泄漏
        videoCapturer?.dispose()
        localView.release()
        remoteView.release()
        // 实际开发中还需要释放 PeerConnectionFactory 等，这里简化处理
    }
}