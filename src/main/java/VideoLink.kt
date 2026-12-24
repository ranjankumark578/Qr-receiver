package com.qr.receiver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket

/**
 * One fixed TCP port used for live screen/camera streaming between two copies of this app.
 * Whichever device calls startListening() will accept an incoming stream and show it full
 * screen; whichever device calls StreamCastService will push one.
 */
object VideoLink {
    const val PORT = 8766

    @Volatile var incoming: IncomingStream? = null
        private set

    private var server: ServerSocket? = null
    @Volatile private var listening = false

    class IncomingStream(val socket: Socket, val input: DataInputStream, val width: Int, val height: Int)

    // Safe to call repeatedly; only the first call actually opens the socket.
    fun startListening(context: Context) {
        if (listening) return
        listening = true
        Thread {
            try {
                val s = ServerSocket(PORT).also { server = it }
                while (listening) {
                    val client = try { s.accept() } catch (e: Exception) { break }
                    try {
                        val input = DataInputStream(client.getInputStream())
                        val width = input.readInt()
                        val height = input.readInt()
                        incoming = IncomingStream(client, input, width, height)
                        notifyAndOpen(context)
                    } catch (e: Exception) {
                        try { client.close() } catch (e2: Exception) {}
                    }
                }
            } catch (e: Exception) {
                // port busy or network unavailable; nothing else listens on this device
            }
        }.start()
    }

    fun clearIncoming() {
        incoming?.let { try { it.socket.close() } catch (e: Exception) {} }
        incoming = null
    }

    private fun notifyAndOpen(context: Context) {
        val open = Intent(context, StreamViewerActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        // Works immediately if this app is foreground or has a running foreground service
        // (KeepAliveService does, once paired); the notification below is the fallback
        // for when Android's background-activity-start limits block that.
        try { context.startActivity(open) } catch (e: Exception) {}

        val pending = PendingIntent.getActivity(context, 2, open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("stream", "Incoming screen/camera share", NotificationManager.IMPORTANCE_HIGH))
            Notification.Builder(context, "stream")
        } else @Suppress("DEPRECATION") Notification.Builder(context)
        val notification = builder.setContentTitle("Incoming live share")
            .setContentText("Tap to view")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(pending)
            .setFullScreenIntent(pending, true)
            .setAutoCancel(true)
            .setPriority(Notification.PRIORITY_HIGH)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(3, notification)
    }
}
