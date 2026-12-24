package com.qr.receiver

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import java.io.ByteArrayOutputStream

class ScreenService : Service() {
    companion object {
        @Volatile var frame: ByteArray? = null
        @Volatile var key: String? = null // null = not sharing
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var last = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == "stop") { stopSelf(); return START_NOT_STICKY }
        if (projection != null) return START_NOT_STICKY
        val stop = PendingIntent.getService(this, 1,
            Intent(this, ScreenService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("screen", "Screen sharing", NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, "screen")
        } else @Suppress("DEPRECATION") Notification.Builder(this)
        val note = builder.setContentTitle("Your screen is being shared")
            .setContentText("Tap to stop")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentIntent(stop)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(2, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(2, note)

        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>("data") ?: run { stopSelf(); return START_NOT_STICKY }
        val p = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(intent.getIntExtra("code", Activity.RESULT_CANCELED), data)
            ?: run { stopSelf(); return START_NOT_STICKY }
        projection = p
        val worker = HandlerThread("screen").apply { start() }
        thread = worker
        val handler = Handler(worker.looper)
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() = stopSelf()
        }, handler)

        val m = resources.displayMetrics
        val w = m.widthPixels / 2
        val h = m.heightPixels / 2
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = r
        r.setOnImageAvailableListener({ source ->
            val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                // the first frame is always kept, so a still screen still shows
                if (frame == null || now - last >= 100) {
                    last = now
                    val plane = image.planes[0]
                    val full = Bitmap.createBitmap(plane.rowStride / plane.pixelStride, h, Bitmap.Config.ARGB_8888)
                    full.copyPixelsFromBuffer(plane.buffer)
                    val cut = Bitmap.createBitmap(full, 0, 0, w, h)
                    val out = ByteArrayOutputStream()
                    cut.compress(Bitmap.CompressFormat.JPEG, 60, out)
                    frame = out.toByteArray()
                }
            } finally {
                image.close()
            }
        }, handler)
        key = java.util.UUID.randomUUID().toString().replace("-", "")
        display = p.createVirtualDisplay("share", w, h, m.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler)
        sendBroadcast(Intent("com.qr.receiver.SCREEN").setPackage(packageName))
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        key = null
        frame = null
        display?.release()
        reader?.close()
        projection?.stop()
        thread?.quitSafely()
        sendBroadcast(Intent("com.qr.receiver.SCREEN").setPackage(packageName))
        super.onDestroy()
    }
}
