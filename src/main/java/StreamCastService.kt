package com.qr.receiver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import java.io.DataOutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class StreamCastService : Service() {
    companion object {
        const val EXTRA_MODE = "mode"      // "screen" or "camera"
        const val EXTRA_TARGET_IP = "ip"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val MODE_SCREEN = "screen"
        const val MODE_CAMERA = "camera"

        @Volatile var running = false
            private set
    }

    private var projection: MediaProjection? = null
    private var codec: MediaCodec? = null
    private var virtualDisplay: android.hardware.display.VirtualDisplay? = null
    private var cameraDevice: CameraDevice? = null
    private var cameraSession: CameraCaptureSession? = null
    private var socket: Socket? = null
    private var out: DataOutputStream? = null
    private val stopping = AtomicBoolean(false)
    private var worker: HandlerThread? = null
    private var handler: Handler? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        if (intent.action == "stop") { stopSelf(); return START_NOT_STICKY }
        foreground()
        val mode = intent.getStringExtra(EXTRA_MODE)
        val ip = intent.getStringExtra(EXTRA_TARGET_IP)
        if (ip.isNullOrBlank()) { toastAndStop("No target device IP"); return START_NOT_STICKY }

        worker = HandlerThread("cast-worker").apply { start() }
        handler = Handler(worker!!.looper)
        handler!!.post {
            try {
                val sock = Socket()
                sock.connect(java.net.InetSocketAddress(ip, VideoLink.PORT), 5000)
                socket = sock
                out = DataOutputStream(sock.getOutputStream())
                when (mode) {
                    MODE_SCREEN -> startScreen(intent)
                    MODE_CAMERA -> startCamera()
                    else -> toastAndStop("Unknown mode")
                }
            } catch (e: Exception) {
                toastAndStop("Could not connect: ${e.message}")
            }
        }
        running = true
        return START_NOT_STICKY
    }

    // ---------- Screen capture ----------
    private fun startScreen(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_RESULT_DATA)
        if (data == null) { toastAndStop("Screen capture was not approved"); return }

        val metrics = DisplayMetrics()
        val wm = getSystemService(WindowManager::class.java)
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(metrics)
        // Cap resolution so the encoder and network stay comfortable; keep aspect ratio.
        val scale = minOf(1f, 1280f / maxOf(metrics.widthPixels, metrics.heightPixels))
        val width = (metrics.widthPixels * scale).toInt() / 2 * 2
        val height = (metrics.heightPixels * scale).toInt() / 2 * 2

        val mgr = getSystemService(MediaProjectionManager::class.java)
        val proj = mgr.getMediaProjection(resultCode, data)
        if (proj == null) { toastAndStop("Could not start screen capture"); return }
        projection = proj

        val surface = buildEncoder(width, height)
        virtualDisplay = proj.createVirtualDisplay(
            "cast", width, height, metrics.densityDpi,
            android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface, null, handler)
        out?.writeInt(width); out?.writeInt(height)
        drainLoop()
    }

    // ---------- Camera capture ----------
    private fun startCamera() {
        val width = 1280
        val height = 720
        val surface = buildEncoder(width, height)
        val camMgr = getSystemService(CameraManager::class.java)
        val camId = camMgr.cameraIdList.firstOrNull { id ->
            camMgr.getCameraCharacteristics(id)
                .get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) ==
                android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
        } ?: camMgr.cameraIdList.firstOrNull()
        if (camId == null) { toastAndStop("No camera available"); return }
        if (checkSelfPermission(android.Manifest.permission.CAMERA) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            toastAndStop("Camera permission not granted"); return
        }
        out?.writeInt(width); out?.writeInt(height)
        camMgr.openCamera(camId, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                cameraDevice = device
                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    addTarget(surface)
                }
                device.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        cameraSession = session
                        session.setRepeatingRequest(req.build(), null, handler)
                        drainLoop()
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        toastAndStop("Camera session failed")
                    }
                }, handler)
            }
            override fun onDisconnected(device: CameraDevice) { stopSelf() }
            override fun onError(device: CameraDevice, error: Int) { toastAndStop("Camera error $error") }
        }, handler)
    }

    // ---------- Shared encoder + network drain ----------
    private fun buildEncoder(width: Int, height: Int): Surface {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000) // higher quality priority
            setInteger(MediaFormat.KEY_FRAME_RATE, 24)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        val mc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = mc.createInputSurface()
        mc.start()
        codec = mc
        return surface
    }

    private fun drainLoop() {
        val mc = codec ?: return
        Thread {
            val info = MediaCodec.BufferInfo()
            try {
                while (!stopping.get()) {
                    val idx = mc.dequeueOutputBuffer(info, 10_000)
                    if (idx >= 0) {
                        val buf = mc.getOutputBuffer(idx)
                        if (buf != null && info.size > 0) {
                            val data = ByteArray(info.size)
                            buf.position(info.offset); buf.limit(info.offset + info.size)
                            buf.get(data)
                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            synchronized(this) {
                                out?.writeInt(data.size + 1)
                                out?.writeByte(if (isConfig) 1 else 0)
                                out?.write(data)
                                out?.flush()
                            }
                        }
                        mc.releaseOutputBuffer(idx, false)
                    }
                }
            } catch (e: Exception) {
                toastAndStop("Stream ended: ${e.message}")
            }
        }.start()
    }

    private fun foreground() {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("cast", "Live sharing", NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, "cast")
        } else @Suppress("DEPRECATION") Notification.Builder(this)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, StreamCastService::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = builder.setContentTitle("Sharing live to other device")
            .setContentText("Tap Stop to end")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(2, notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        else if (Build.VERSION.SDK_INT >= 29) startForeground(2, notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(2, notification)
    }

    private fun toastAndStop(msg: String) {
        handler?.post {
            android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
        } ?: android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
        stopSelf()
    }

    override fun onDestroy() {
        stopping.set(true)
        running = false
        try { cameraSession?.close() } catch (e: Exception) {}
        try { cameraDevice?.close() } catch (e: Exception) {}
        try { virtualDisplay?.release() } catch (e: Exception) {}
        try { projection?.stop() } catch (e: Exception) {}
        try { codec?.stop(); codec?.release() } catch (e: Exception) {}
        try { out?.close() } catch (e: Exception) {}
        try { socket?.close() } catch (e: Exception) {}
        worker?.quitSafely()
        super.onDestroy()
    }
}
