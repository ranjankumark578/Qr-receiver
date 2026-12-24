package com.qr.receiver

import android.app.Activity
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import java.io.EOFException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class StreamViewerActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var surfaceView: SurfaceView
    private lateinit var status: TextView
    private var decoder: MediaCodec? = null
    private val running = AtomicBoolean(true)
    private var reader: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        surfaceView = SurfaceView(this)
        status = TextView(this).apply {
            setTextColor(android.graphics.Color.WHITE)
            textSize = 16f
            setPadding(24, 24, 24, 24)
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
            addView(status, FrameLayout.LayoutParams(-2, -2))
        })
        surfaceView.holder.addCallback(this)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val stream = VideoLink.incoming
        if (stream == null) { status.text = "No incoming stream"; return }
        reader = Thread {
            try {
                val configBytes = java.io.ByteArrayOutputStream()
                var codec: MediaCodec? = null
                var started = false
                while (running.get()) {
                    val len = stream.input.readInt()
                    if (len <= 1) continue
                    val flag = stream.input.readByte()
                    val data = ByteArray(len - 1)
                    stream.input.readFully(data)
                    if (flag.toInt() == 1) {
                        configBytes.write(data)
                        continue
                    }
                    if (!started) {
                        val format = MediaFormat.createVideoFormat(
                            MediaFormat.MIMETYPE_VIDEO_AVC, stream.width, stream.height)
                        format.setByteBuffer("csd-0", ByteBuffer.wrap(configBytes.toByteArray()))
                        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        codec.configure(format, holder.surface, null, 0)
                        codec.start()
                        decoder = codec
                        started = true
                        runOnUiThread { status.text = "" }
                    }
                    feed(codec!!, data)
                }
            } catch (e: EOFException) {
                runOnUiThread { status.text = "Stream ended"; status.postDelayed({ finish() }, 1200) }
            } catch (e: Exception) {
                runOnUiThread { status.text = "Stream error: ${e.message}" }
            }
        }.also { it.start() }
    }

    private fun feed(codec: MediaCodec, data: ByteArray) {
        val idx = codec.dequeueInputBuffer(10_000)
        if (idx < 0) return
        val buf = codec.getInputBuffer(idx) ?: return
        buf.clear(); buf.put(data)
        codec.queueInputBuffer(idx, 0, data.size, System.nanoTime() / 1000, 0)
        var outIdx = codec.dequeueOutputBuffer(MediaCodec.BufferInfo(), 0)
        while (outIdx >= 0) {
            codec.releaseOutputBuffer(outIdx, true)
            outIdx = codec.dequeueOutputBuffer(MediaCodec.BufferInfo(), 0)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopAll()
    }

    override fun onBackPressed() {
        stopAll()
        super.onBackPressed()
    }

    override fun onDestroy() {
        stopAll()
        super.onDestroy()
    }

    private fun stopAll() {
        if (!running.getAndSet(false)) return
        try { decoder?.stop(); decoder?.release() } catch (e: Exception) {}
        VideoLink.clearIncoming()
    }
}
