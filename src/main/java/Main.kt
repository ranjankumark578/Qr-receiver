package com.qr.receiver

import android.app.Activity
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.util.Size
import android.os.Build
import android.provider.OpenableColumns
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : Activity() {
    private var server: ReceiverServer? = null
    private lateinit var qr: ImageView
    private lateinit var url: TextView
    private lateinit var received: LinearLayout
    private lateinit var sent: LinearLayout
    private lateinit var note: TextView
    private lateinit var wifiQr: ImageView
    private lateinit var wifiLabel: TextView
    private val p2p by lazy { getSystemService(WifiP2pManager::class.java) }
    private var channel: WifiP2pManager.Channel? = null
    private var groupReady = false
    private lateinit var screenButton: Button
    private lateinit var screenLink: TextView
    private lateinit var screenQr: ImageView
    private val screenChanged = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = showScreen()
    }
    private val held = mutableSetOf<Uri>() // received but not downloaded yet

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        qr = ImageView(this)
        wifiQr = ImageView(this)
        wifiLabel = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 16)
        }
        url = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
            setPadding(0, 24, 0, 24)
        }
        received = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        note = TextView(this).apply { textSize = 16f; setTextIsSelectable(true) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(48, 48, 48, 48)
            addView(wifiLabel, -1, -2)
            addView(wifiQr, 450, 450)
            addView(View(this@MainActivity), -1, 120) // gap so a camera reads one code at a time
            addView(url, -1, -2)
            addView(qr, 450, 450)
            addView(Button(this@MainActivity).apply {
                text = "Set Wi-Fi / Hotspot details"
                setOnClickListener { editWifi() }
            }, -1, -2)
            addView(Button(this@MainActivity).apply {
                text = "Send files to sender"
                setOnClickListener {
                    startActivityForResult(Intent(Intent.ACTION_GET_CONTENT)
                        .setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 1)
                }
            }, -1, -2)
            addView(Button(this@MainActivity).apply {
                text = "Zip & send files"
                setOnClickListener {
                    startActivityForResult(Intent(Intent.ACTION_GET_CONTENT)
                        .setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 4)
                }
            }, -1, -2)
            addView(Button(this@MainActivity).apply {
                text = "Send text to sender"
                setOnClickListener { sendText() }
            }, -1, -2)
            screenButton = Button(this@MainActivity).apply { setOnClickListener { toggleScreen() } }
            addView(screenButton, -1, -2)
            screenLink = TextView(this@MainActivity).apply { gravity = Gravity.CENTER; setTextIsSelectable(true) }
            addView(screenLink, -1, -2)
            screenQr = ImageView(this@MainActivity)
            addView(screenQr, 450, 450)
            addView(Button(this@MainActivity).apply {
                text = "Clear all"
                setOnClickListener { clearAll() }
            }, -1, -2)
            addView(note, -1, -2)
            addView(Button(this@MainActivity).apply {
                text = "Stop sharing & exit"
                setOnClickListener { finishAndRemoveTask() }
            }, -1, -2)
            addView(heading("Received files"), -1, -2)
            addView(received, -1, -2)
            addView(heading("Sent files"), -1, -2)
            addView(sent, -1, -2)
        }
        setContentView(ScrollView(this).apply { addView(box) })
        val filter = android.content.IntentFilter("com.qr.receiver.SCREEN")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenChanged, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(screenChanged, filter)

        try {
            server = ReceiverServer(applicationContext) { uri, mime, msg -> runOnUiThread { show(uri, mime, msg) } }
                .apply { start(120_000, false) }
        } catch (e: Exception) {
            toast("Server failed: ${e.message}")
        }
        // Android 9 and older need storage permission; ask for everything at once
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE,
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 2)
        else if (direct()) startDirect()
    }

    // Back only hides the app, so transfers keep running
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        moveTaskToBack(true)
    }

    // Re-read the IP after returning from Wi-Fi / hotspot settings
    override fun onResume() {
        super.onResume()
        // started from the foreground, as Android requires
        val keep = Intent(this, KeepAliveService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(keep) else startService(keep)
        refresh()
        showScreen()
    }

    private fun toggleScreen() {
        if (ScreenService.key != null) {
            stopService(Intent(this, ScreenService::class.java))
        } else if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            toast("Allow notifications, then tap Share screen again")
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 6)
        } else {
            val manager = getSystemService(android.media.projection.MediaProjectionManager::class.java)
            startActivityForResult(manager.createScreenCaptureIntent(), 5)
        }
    }

    private fun showScreen() {
        val key = ScreenService.key
        screenButton.text = if (key == null) "Share screen" else "Stop screen sharing"
        screenQr.visibility = if (key == null) View.GONE else View.VISIBLE
        val ip = if (direct()) "192.168.49.1" else localIp()
        if (key == null || ip == null) {
            screenLink.text = ""
            screenQr.setImageDrawable(null)
            return
        }
        val link = "http://$ip:8080/screen?k=$key"
        screenLink.text = "Open only on a device you trust:\n$link"
        draw(screenQr, link)
    }

    override fun onDestroy() {
        unregisterReceiver(screenChanged)
        stopService(Intent(this, ScreenService::class.java))
        stopService(Intent(this, KeepAliveService::class.java))
        channel?.let { p2p?.removeGroup(it, null) }
        server?.stop()
        super.onDestroy()
    }

    private fun refresh() {
        val (name, pass) = if (direct()) directWifi() else wifi()
        if (direct() && !groupReady) {
            wifiQr.visibility = View.GONE
            qr.setImageDrawable(null)
            wifiLabel.text = "Permanent QR"
            url.text = "Turn Wi-Fi on, then tap here"
            url.setOnClickListener { startDirect() }
            return
        }
        if (name.isEmpty()) {
            wifiLabel.text = "1. Wi-Fi QR: set details below"
            wifiQr.visibility = View.GONE
        } else {
            wifiLabel.text = "1. Scan to join $name"
            wifiQr.visibility = View.VISIBLE
            val type = if (pass.isEmpty()) "nopass" else "WPA"
            draw(wifiQr, "WIFI:T:$type;S:${esc(name)};P:${esc(pass)};;")
        }
        url.setOnClickListener { refresh() }
        // a Wi-Fi Direct group owner always has this address
        val ip = if (direct()) "192.168.49.1" else localIp()
        if (ip == null || server == null) {
            qr.setImageDrawable(null)
            url.text = if (server == null) "Server not running"
                else "Connect Wi-Fi or turn on Hotspot, then tap here"
            return
        }
        val link = "http://$ip:8080"
        url.text = "2. Then scan to open\n$link"
        draw(qr, link)
    }

    private fun draw(target: ImageView, data: String) {
        val m = QRCodeWriter().encode(data, BarcodeFormat.QR_CODE, 450, 450)
        val px = IntArray(450 * 450) { if (m[it % 450, it / 450]) Color.BLACK else Color.WHITE }
        target.setImageBitmap(Bitmap.createBitmap(px, 450, 450, Bitmap.Config.RGB_565))
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 5) {
            if (resultCode == RESULT_OK && data != null) {
                val start = Intent(this, ScreenService::class.java).putExtra("code", resultCode).putExtra("data", data)
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(start) else startService(start)
            }
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
        if ((requestCode != 1 && requestCode != 4) || resultCode != RESULT_OK || data == null) return
        val picked = data.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } }
            ?: listOfNotNull(data.data)
        if (requestCode == 4) return zipAndShare(picked)
        picked.forEach { uri ->
            val name = nameOf(uri)
            server?.share(Outgoing(uri = uri, name = name))
            addFile(uri, contentResolver.getType(uri) ?: "*/*", name, "Sent")
        }
        if (picked.isNotEmpty()) toast("${picked.size} ready on sender page")
    }

    private fun zipAndShare(picked: List<Uri>) {
        if (picked.isEmpty()) return
        toast("Zipping ${picked.size} files\u2026")
        Thread {
            val zip = File(cacheDir, "files_${System.currentTimeMillis()}.zip")
            try {
                java.util.zip.ZipOutputStream(zip.outputStream().buffered()).use { out ->
                    out.setLevel(java.util.zip.Deflater.NO_COMPRESSION) // fastest
                    val used = HashSet<String>()
                    picked.forEachIndexed { i, uri ->
                        var name = nameOf(uri).replace('/', '_')
                        while (!used.add(name)) name = "${i}_$name"
                        out.putNextEntry(java.util.zip.ZipEntry(name))
                        contentResolver.openInputStream(uri)!!.use { it.copyTo(out, 256 * 1024) }
                        out.closeEntry()
                    }
                }
                runOnUiThread {
                    val uri = Uri.fromFile(zip)
                    server?.share(Outgoing(uri = uri, name = zip.name))
                    addFile(uri, "application/zip", zip.name, "Sent")
                    toast("Zip ready on sender page")
                }
            } catch (e: Exception) {
                zip.delete()
                runOnUiThread { toast("Zip failed: ${e.message}") }
            }
        }.start()
    }

    private fun nameOf(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "file"

    private fun sendText() {
        val input = EditText(this).apply { hint = "Text for sender" }
        android.app.AlertDialog.Builder(this)
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Send") { _, _ ->
                server?.share(Outgoing(text = input.text.toString()))
            }
            .show()
    }

    private fun draw(data: String) {
        val m = QRCodeWriter().encode(data, BarcodeFormat.QR_CODE, 600, 600)
        val px = IntArray(600 * 600) { if (m[it % 600, it / 600]) Color.BLACK else Color.WHITE }
        qr.setImageBitmap(Bitmap.createBitmap(px, 600, 600, Bitmap.Config.RGB_565))
    }

    private fun esc(v: String) = v.replace(Regex("""([\\;,:"])"""), """\\$1""")

    private fun wifi(): Pair<String, String> {
        val p = getPreferences(MODE_PRIVATE)
        return p.getString("ssid", "")!! to p.getString("pass", "")!!
    }

    private fun editWifi() {
        val (oldName, oldPass) = wifi()
        val name = EditText(this).apply { hint = "Network name (SSID)"; setText(oldName) }
        val pass = EditText(this).apply { hint = "Password (empty if open)"; setText(oldPass) }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(name)
            addView(pass)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Wi-Fi details")
            .setView(form)
            .setNeutralButton("Permanent QR") { _, _ ->
                getPreferences(MODE_PRIVATE).edit().putBoolean("manual", false).apply()
                startDirect()
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                getPreferences(MODE_PRIVATE).edit()
                    .putString("ssid", name.text.toString())
                    .putString("pass", pass.text.toString())
                    .putBoolean("manual", true)
                    .apply()
                groupReady = false
                channel?.let { p2p?.removeGroup(it, null) }
                refresh()
            }
            .show()
    }

    private fun direct() = !getPreferences(MODE_PRIVATE).getBoolean("manual", false)

    // Generated once per install and reused, so both QR codes never change
    private fun directWifi(): Pair<String, String> {
        val p = getPreferences(MODE_PRIVATE)
        p.getString("dName", null)?.let { return it to p.getString("dPass", "")!! }
        val chars = ('a'..'z') + ('2'..'9')
        val rnd = java.security.SecureRandom()
        fun pick(n: Int) = String(CharArray(n) { chars[rnd.nextInt(chars.size)] })
        val name = "DIRECT-qr-" + pick(6)
        val pass = pick(12)
        p.edit().putString("dName", name).putString("dPass", pass).apply()
        return name to pass
    }

    private fun startDirect() {
        val needed = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.POST_NOTIFICATIONS)
            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if ((Build.VERSION.SDK_INT >= 33 || checkSelfPermission(needed.last()) != PackageManager.PERMISSION_GRANTED) &&
            checkSelfPermission(needed.first()) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(needed, 2)
        else createGroup()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (code != 2) return
        val wifiPermission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION
        if (checkSelfPermission(wifiPermission) != PackageManager.PERMISSION_GRANTED) toast("Permission denied")
        else if (direct()) createGroup()
    }

    @Suppress("MissingPermission")
    private fun createGroup() {
        val manager = p2p ?: return toast("Wi-Fi Direct not supported")
        val ch = channel ?: manager.initialize(this, mainLooper, null).also { channel = it }
        val failed = "Could not start: turn on Wi-Fi (and Location), turn off hotspot"
        if (Build.VERSION.SDK_INT < 29) {
            // older Android picks the name and password itself, so read them back
            val read = {
                manager.requestGroupInfo(ch) { group ->
                    if (group == null) toast(failed)
                    else {
                        getPreferences(MODE_PRIVATE).edit()
                            .putString("dName", group.networkName)
                            .putString("dPass", group.passphrase).apply()
                        groupReady = true
                        refresh()
                    }
                }
            }
            val listener = object : WifiP2pManager.ActionListener {
                override fun onSuccess() { qr.postDelayed({ read() }, 2000) }
                // busy usually means our group is already running
                override fun onFailure(reason: Int) { read() }
            }
            manager.createGroup(ch, listener)
            return
        }
        val (name, pass) = directWifi()
        val config = WifiP2pConfig.Builder()
            .setNetworkName(name)
            .setPassphrase(pass)
            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
            .build()
        val create = {
            manager.createGroup(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    groupReady = true
                    qr.postDelayed({ refresh() }, 1500)
                }
                override fun onFailure(reason: Int) = toast(failed)
            })
        }
        // clear a group left over from an earlier run, then create ours
        manager.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { create() }
            override fun onFailure(reason: Int) { create() }
        })
    }

    private fun localIp(): String? =
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            // hotspot / Wi-Fi interfaces only; skips mobile data and VPN
            .filter { n -> listOf("swlan", "ap", "softap", "wlan", "eth").any { n.name.startsWith(it) } }
            .sortedBy { if (it.name == "wlan0") 1 else 0 } // hotspot first
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress

    private fun show(uri: Uri?, mime: String, msg: String?) {
        if (msg != null) {
            note.text = msg
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("QR Receiver", msg))
            toast("Text copied to clipboard")
        } else if (uri != null) {
            addFile(uri, mime, nameOf(uri), "Received")
        }
    }

    private fun heading(title: String) = TextView(this).apply {
        text = title
        textSize = 18f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, 32, 0, 8)
    }

    private fun clearAll() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Clear all?")
            .setMessage("Files not downloaded yet will be deleted. Downloaded files are kept.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Clear") { _, _ -> wipe() }
            .show()
    }

    private fun wipe() {
        held.forEach { try { contentResolver.delete(it, null, null) } catch (e: Exception) {} }
        held.clear()
        server?.clear()
        cacheDir.listFiles()?.filter { it.name.endsWith(".zip") }?.forEach { it.delete() }
        received.removeAllViews()
        sent.removeAllViews()
        note.text = ""
    }

    private fun addFile(uri: Uri, mime: String, name: String, tag: String) {
        if (tag == "Received") held.add(uri)
        val thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(android.R.drawable.ic_menu_save)
        }
        val label = TextView(this).apply {
            text = "$name\n$tag" + if (tag == "Received") " • ⬇ Tap to download" else ""
            textSize = 15f
            setPadding(24, 0, 0, 0)
        }
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 16, 0, 16)
            addView(thumb, 144, 144)
            addView(label, LinearLayout.LayoutParams(0, -2, 1f))
            if (tag == "Received") setOnClickListener {
                try {
                    server?.publish(uri)
                    held.remove(uri)
                    label.text = "$name\n$tag • ✅ Downloaded"
                    setOnClickListener(null)
                } catch (e: Exception) {
                    toast("Could not download: ${e.message}")
                }
            }
        }
        (if (tag == "Received") received else sent).addView(row, 0, LinearLayout.LayoutParams(-1, -2))
        Thread {
            val bmp = thumbnail(this, uri)
            if (bmp != null) runOnUiThread { thumb.setImageBitmap(bmp) }
        }.start()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}

fun thumbnail(context: Context, uri: Uri): Bitmap? =
    try {
        if (Build.VERSION.SDK_INT >= 29) context.contentResolver.loadThumbnail(uri, Size(160, 160), null)
        else oldThumbnail(context, uri)
    } catch (e: Exception) {
        null
    }

private fun oldThumbnail(context: Context, uri: Uri): Bitmap? {
    val resolver = context.contentResolver
    val type = resolver.getType(uri) ?: return null
    if (type.startsWith("image/")) {
        val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, options) }
        options.inSampleSize = maxOf(1, maxOf(options.outWidth, options.outHeight) / 160)
        options.inJustDecodeBounds = false
        return resolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, options) }
    }
    if (!type.startsWith("video/")) return null
    val r = android.media.MediaMetadataRetriever()
    return try {
        r.setDataSource(context, uri)
        r.frameAtTime?.let { Bitmap.createScaledBitmap(it, 160, maxOf(1, 160 * it.height / it.width), true) }
    } finally {
        r.release()
    }
}

class Outgoing(val uri: Uri? = null, val name: String = "", val text: String? = null) {
    // unique even when several files are added in the same millisecond
    val id = lastId.updateAndGet { maxOf(System.currentTimeMillis(), it + 1) }
}

private val lastId = java.util.concurrent.atomic.AtomicLong()

// Keeps the process, CPU and Wi-Fi awake while the app is in the background or the screen is off
class KeepAliveService : android.app.Service() {
    private var cpu: android.os.PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): android.os.IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val open = android.app.PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            android.app.PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(android.app.NotificationManager::class.java).createNotificationChannel(
                android.app.NotificationChannel("share", "Sharing", android.app.NotificationManager.IMPORTANCE_LOW))
            android.app.Notification.Builder(this, "share")
        } else @Suppress("DEPRECATION") android.app.Notification.Builder(this)
        val notification = builder.setContentTitle("QR Receiver is sharing")
            .setContentText("Tap to open")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, notification,
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(1, notification)
        if (cpu == null) {
            cpu = getSystemService(android.os.PowerManager::class.java)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "qr:share").apply { acquire() }
            @Suppress("DEPRECATION")
            wifi = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "qr:share").apply { acquire() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cpu?.release()
        wifi?.release()
        super.onDestroy()
    }
}

class ReceiverServer(
    private val context: Context,
    private val onItem: (Uri?, String, String?) -> Unit
) : NanoHTTPD(8080) {

    override fun serve(session: IHTTPSession): Response {
        if (session.uri == "/screen" || session.uri == "/frame") return screen(session)
        val out = outgoing
        val wanted = session.parameters["id"]?.firstOrNull()?.toLongOrNull()
        val item = if (wanted == null) out else shared[wanted]
        if (session.uri == "/info") {
            val after = session.parameters["after"]?.firstOrNull()?.toLongOrNull() ?: 0L
            val next = queue.higherEntry(after)?.value
            return text(Response.Status.OK,
                if (next == null) "" else "${next.id}\n${if (next.text != null) "text" else "file"}\n${next.name}")
        }
        if (session.uri == "/get" && item != null)
            return download(item, session.parameters.containsKey("view"), session.headers["range"])
        if (session.uri == "/thumb" && item?.uri != null) return thumb(item.uri)
        if (session.uri == "/up" && session.method == Method.POST) return receive(session)
        if (session.uri == "/offset") return text(Response.Status.OK,
            have(session.parameters["key"]?.firstOrNull() ?: "").toString())
        if (session.uri != "/") return text(Response.Status.NOT_FOUND, "Not found")
        if (session.method == Method.GET)
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", PAGE)
        if (session.method != Method.POST) return text(Response.Status.BAD_REQUEST, "Bad request")

        val size = session.headers["content-length"]?.toLongOrNull() ?: 0
        if (size > 10L * 1024 * 1024) return text(Response.Status.BAD_REQUEST, "Text too large")
                .apply { closeConnection(true) }

        return try {
            val files = HashMap<String, String>()
            session.parseBody(files)
            // sent as a file part so non-English text stays UTF-8
            onItem(null, "text/plain", File(files["text"] ?: error("Nothing received")).readText())
            text(Response.Status.OK, "Saved")
        } catch (e: Exception) {
            text(Response.Status.INTERNAL_ERROR, e.message ?: "Upload failed")
        }
    }

    private fun screen(session: IHTTPSession): Response {
        val key = ScreenService.key
        if (key == null || session.parameters["k"]?.firstOrNull() != key)
            return text(Response.Status.FORBIDDEN, "Screen sharing is off")
        if (session.uri == "/screen")
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8",
                """<!doctype html><meta name="viewport" content="width=device-width"><body style="margin:0;background:#000;text-align:center"><img id="s" style="max-width:100%;max-height:100vh"><script>
var i=document.getElementById('s');function n(){i.src='/frame?k=$key&t='+Date.now()}
i.onload=function(){setTimeout(n,100)};i.onerror=function(){setTimeout(n,1000)};n()</script>""")
        val bytes = ScreenService.frame ?: return text(Response.Status.NOT_FOUND, "No frame yet")
        return newFixedLengthResponse(Response.Status.OK, "image/jpeg", bytes.inputStream(), bytes.size.toLong())
            .apply { addHeader("Cache-Control", "no-store") }
    }

    @Volatile private var outgoing: Outgoing? = null

    private val shared = java.util.concurrent.ConcurrentHashMap<Long, Outgoing>()

    private val queue = java.util.concurrent.ConcurrentSkipListMap<Long, Outgoing>()

    fun clear() {
        queue.clear()
        outgoing = null
        shared.clear()
    }

    fun share(item: Outgoing) {
        shared[item.id] = item
        queue[item.id] = item
        outgoing = item
    }

    private fun thumb(uri: Uri): Response {
        val bmp = thumbnail(context, uri) ?: return text(Response.Status.NOT_FOUND, "No thumbnail")
        val bytes = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, bytes)
        return newFixedLengthResponse(Response.Status.OK, "image/jpeg",
            bytes.toByteArray().inputStream(), bytes.size().toLong())
    }

    private fun download(out: Outgoing, view: Boolean, range: String?): Response {
        out.text?.let { return text(Response.Status.OK, it) }
        return try {
            val resolver = context.contentResolver
            val type = resolver.getType(out.uri!!) ?: "application/octet-stream"
            val length = resolver.openAssetFileDescriptor(out.uri, "r")?.use { it.length } ?: -1L
            val input = resolver.openInputStream(out.uri)
            // "bytes=start-" or "bytes=start-end" is how a browser resumes
            val match = range?.let { Regex("""bytes=(\d+)-(\d*)""").matchEntire(it) }
            val start = match?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val end = minOf(match?.groupValues?.get(2)?.toLongOrNull() ?: (length - 1), length - 1)
            val partial = match != null && length > 0 && start <= end
            val response = if (partial) {
                var skip = start
                while (skip > 0) {
                    val n = input!!.skip(skip)
                    if (n <= 0) error("Cannot seek")
                    skip -= n
                }
                newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, type, input, end - start + 1).apply {
                    addHeader("Content-Range", "bytes $start-$end/$length")
                }
            } else if (length >= 0) newFixedLengthResponse(Response.Status.OK, type, input, length)
                else newChunkedResponse(Response.Status.OK, type, input)
            if (length >= 0) {
                response.addHeader("Accept-Ranges", "bytes")
                response.addHeader("ETag", "\"${out.id}\"")
            }
            response.apply {
                addHeader("Content-Disposition", (if (view) "inline" else "attachment") + "; filename*=UTF-8''" + Uri.encode(out.name))
            }
        } catch (e: Exception) {
            text(Response.Status.INTERNAL_ERROR, "File no longer available")
        }
    }

    // Unfinished uploads survive dropped links and app restarts
    private val partials = context.getSharedPreferences("partials", Context.MODE_PRIVATE)
    private val owners = HashMap<String, Long>()

    private fun partial(key: String): Pair<Uri, String>? =
        partials.getString(key, null)?.split('\n')?.let { Uri.parse(it[0]) to it[1] }

    // bytes already saved for this file, or -1 if there is nothing to resume
    private fun length(uri: Uri): Long =
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        } catch (e: Exception) {
            -1L
        }

    private fun have(key: String): Long = partial(key)?.let { maxOf(length(it.first), 0L) } ?: 0L

    private fun fail(status: Response.Status, message: String) =
        // unread body is left on the socket, so it can't be reused
        text(status, message).apply { closeConnection(true) }

    private fun receive(session: IHTTPSession): Response {
        fun param(n: String) = session.parameters[n]?.firstOrNull() ?: ""
        return try {
            val key = param("key")
            val size = param("size").toLongOrNull() ?: 0L
            val offset = param("offset").toLongOrNull() ?: 0L
            val body = session.headers["content-length"]?.toLongOrNull() ?: -1L
            if (key.isEmpty() || size <= 0 || body != size - offset)
                return fail(Response.Status.BAD_REQUEST, "Bad upload")

            val types = android.webkit.MimeTypeMap.getSingleton()
            val original = param("name").replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_")
            // the extension is more reliable than the browser's type
            val mime = types.getMimeTypeFromExtension(original.substringAfterLast('.', "").lowercase())
                ?: param("type").ifEmpty { "application/octet-stream" }
            val free = android.os.StatFs(android.os.Environment.getExternalStorageDirectory().path).availableBytes
            if (body > free - 100L * 1024 * 1024)
                return fail(Response.Status.BAD_REQUEST, "Not enough storage on receiver")

            val resolver = context.contentResolver
            val me = System.nanoTime()
            // taking ownership stops an older, stalled request from writing to the same file
            val (uri, name) = synchronized(owners) {
                owners[key] = me
                var found = partial(key)
                if (found != null && length(found.first) !in 0..size) {
                    resolver.delete(found.first, null, null)
                    found = null
                }
                val saved = found?.let { length(it.first) } ?: 0L
                if (saved != offset) return fail(Response.Status.CONFLICT, "Retrying")
                found ?: create(mime, original).also {
                    partials.edit().putString(key, "${it.first}\n${it.second}").apply()
                }
            }

            resolver.openOutputStream(uri, "wa")!!.use { out ->
                val buffer = ByteArray(256 * 1024)
                var left = body
                while (left > 0) {
                    val n = session.inputStream.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                    if (n < 0) error("Connection lost")
                    synchronized(owners) {
                        if (owners[key] != me) error("Replaced by a newer upload")
                        out.write(buffer, 0, n)
                    }
                    left -= n
                }
            }
            // stays hidden until the receiver taps "Tap to download"
            partials.edit().remove(key).apply()
            onItem(uri, mime, null)
            // lets the sender page fetch the thumbnail and the file back by id
            val item = Outgoing(uri = uri, name = name)
            shared[item.id] = item
            text(Response.Status.OK, "${item.id}\n$name")
        } catch (e: Exception) {
            // the partial file is kept so the sender can continue from here
            fail(Response.Status.INTERNAL_ERROR, e.message ?: "Upload failed")
        }
    }

    @Suppress("DEPRECATION")
    fun publish(uri: Uri) {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= 29) {
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } else {
            // Android 9 and older: move the file out of the hidden folder
            val path = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: error("File missing")
            val held = File(path)
            val dir = held.parentFile!!.parentFile!!
            var visible = File(dir, held.name)
            if (visible.exists()) visible = File(dir, "${System.currentTimeMillis()}_${held.name}")
            if (!held.renameTo(visible)) error("Cannot save file")
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.DATA, visible.path) }, null, null)
            android.media.MediaScannerConnection.scanFile(context, arrayOf(visible.path), null, null)
        }
    }

    @Suppress("DEPRECATION")
    private fun create(mime: String, original: String): Pair<Uri, String> {
        val (folder, target) = when (mime.substringBefore('/')) {
            "image" -> "Pictures" to MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            "video" -> "Movies" to MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            "audio" -> "Music" to MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else -> "Download" to if (Build.VERSION.SDK_INT >= 29) MediaStore.Downloads.EXTERNAL_CONTENT_URI
                else MediaStore.Files.getContentUri("external")
        }
        val name = original.ifEmpty {
            val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"
            "qr_${System.currentTimeMillis()}.$ext"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/QRReceiver")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            } else {
                val dir = File(android.os.Environment.getExternalStoragePublicDirectory(folder), "QRReceiver/.held")
                if (!dir.isDirectory && !dir.mkdirs()) error("Allow storage permission on receiver")
                var file = File(dir, name)
                if (file.exists()) file = File(dir, "${System.currentTimeMillis()}_$name")
                File(dir, ".nomedia").createNewFile()
                file.createNewFile()
                put(MediaStore.MediaColumns.DATA, file.path)
            }
        }
        val uri = context.contentResolver.insert(
            if (Build.VERSION.SDK_INT >= 29) target else MediaStore.Files.getContentUri("external"), values) ?: error("Gallery insert failed")
        return uri to name
    }

    private fun text(status: Response.Status, body: String) =
        newFixedLengthResponse(status, "text/plain; charset=utf-8", body)

    private companion object {
        const val PAGE = """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Send to phone</title><style>
body{background:#111;color:#eee;font-family:sans-serif;text-align:center;padding:24px;margin:0}
button,label,#box,textarea{display:block;box-sizing:border-box;width:100%;margin:16px 0;padding:24px;border:0;border-radius:14px;font-size:20px}
label{background:#3b82f6;color:#fff}button{background:#333;color:#fff}
#box{border:2px dashed #555;min-height:80px}textarea{background:#222;color:#eee;min-height:120px}[hidden]{display:none!important}
.row{display:flex;align-items:center;gap:12px;background:#222;border-radius:14px;padding:12px;margin:12px 0;color:#eee;text-decoration:none;text-align:left}
.row>.th{width:56px;height:56px;flex:none;object-fit:cover;border-radius:8px;background:#333;display:flex;align-items:center;justify-content:center;font-size:28px;overflow:hidden}
.row>span{min-width:0;word-break:break-word}.row small{display:inline-block;margin-top:8px;padding:8px 14px;border-radius:8px;background:#3b82f6;color:#fff;font-size:16px}
#sent:not(:empty)::before{content:"Sent files";display:block;font-weight:bold;font-size:19px;margin-top:20px}
</style></head><body>
<label>Pick &amp; Send Files<input id="f" type="file" multiple hidden></label>
<label>Zip &amp; Send Files<input id="z" type="file" multiple hidden></label>
<button id="p">Paste &amp; Send from Clipboard</button>
<div id="box" contenteditable="true" hidden></div>
<textarea id="t" placeholder="Type or paste text"></textarea>
<button id="st">Send Text</button>
<p id="s"></p>
<button id="ca">Clear All</button>
<div id="sent"></div>
<div id="in" hidden><h3>Received from receiver</h3>
<textarea id="rt" readonly hidden></textarea><button id="cp" hidden>Copy Text</button>
<div id="got"></div></div>
<script>
var f=document.getElementById('f'),s=document.getElementById('s'),box=document.getElementById('box');
var queue=[],busy=false;
function next(){if(!busy&&queue.length){busy=true;upload(queue.shift());}}
function post(url,body,progress,done){
  var x=new XMLHttpRequest(),timer;
  function watch(){clearTimeout(timer);timer=setTimeout(function(){x.abort();},30000);}
  x.open('POST',url);
  x.upload.onprogress=function(e){watch();if(progress)progress(e.loaded);};
  x.onloadend=function(){clearTimeout(timer);done(x.status,x.responseText);};
  watch();x.send(body);
  return x;
}
function send(data,field){
  if(!data)return;
  if(field){
    var d=new FormData();d.append(field,data,'upload');s.textContent='Sending…';
    post('/',d,null,function(code,r){s.textContent=code==200?'✅ Sent':'❌ '+(r||'Receiver not reachable');});
    return;
  }
  queue.push(data);next();
}
function upload(data){
  // the same file picked again gets the same key, so it continues where it stopped
  var key=data.name&&data.lastModified?[data.name,data.size,data.lastModified].join('|'):'p'+Date.now()+Math.random();
  function retry(){s.textContent='Connection lost, resuming…';setTimeout(start,3000);}
  async function start(){
    var offset,stop=new AbortController(),timer=setTimeout(function(){stop.abort();},10000);
    try{var res=await fetch('/offset?key='+encodeURIComponent(key),{cache:'no-store',signal:stop.signal});
      if(!res.ok)return retry();offset=Number(await res.text());}
    catch(e){return retry();}
    finally{clearTimeout(timer);}
    if(offset>data.size)offset=0;
    var url='/up?key='+encodeURIComponent(key)+'&name='+encodeURIComponent(data.name||'')+
      '&type='+encodeURIComponent(data.type||'')+'&size='+data.size+'&offset='+offset;
    post(url,data.slice(offset),function(n){
      s.textContent='Sending '+Math.floor((offset+n)*100/data.size)+'%'+(queue.length?' ('+queue.length+' more)':'');
    },function(code,r){
      if(code==200){var a=r.split('\n');received(a[0],a[1],'sent');s.textContent='✅ Sent';}
      else if(code==400){s.textContent='❌ '+r;row(document.getElementById('sent'),icon(),data.name||'File','❌ '+r);}
      else return retry();
      busy=false;next();
    });
  }
  s.textContent='Sending…';start();
}
function sendText(v){if(v)send(new Blob([v],{type:'text/plain'}),'text');}
function row(box,th,name,hint){
  var a=document.createElement('a'),i=document.createElement('span'),h=document.createElement('small');
  a.className='row';a.target='_blank';th.className='th';i.textContent=name;h.textContent=hint;
  i.appendChild(h);a.appendChild(th);a.appendChild(i);box.insertBefore(a,box.firstChild);
  return {a:a,hint:h};
}
function icon(){var d=document.createElement('div');d.textContent='📄';return d;}
function received(id,name,list){
  var th=document.createElement('img');
  th.onerror=function(){var d=icon();d.className='th';th.replaceWith(d);};
  th.src='/thumb?id='+id;
  var r=row(document.getElementById(list),th,name,list==='got'?'⬇ Tap to download':'✅ Sent');
  if(list!=='got')return;
  r.a.href='/get?id='+id;r.a.setAttribute('download',name);
  r.a.onclick=function(){setTimeout(function(){
    r.hint.textContent='✅ Downloaded';},300);};
}
var t=document.getElementById('t');
function wipe(){
  ['sent','got'].forEach(function(n){document.getElementById(n).textContent='';});
  ['in','rt','cp'].forEach(function(n){document.getElementById(n).hidden=true;});
  document.getElementById('rt').value='';t.value='';s.textContent='';
}
document.getElementById('ca').onclick=function(){
  if(!confirm('Clear all items on this device? Downloaded files are kept.'))return;
  wipe();
};
// Store-only ZIP built in the browser: the Blob points at the files, so nothing is copied into memory
var crcTable=[];
for(var n=0;n<256;n++){var c=n;for(var k=0;k<8;k++)c=c&1?0xEDB88320^(c>>>1):c>>>1;crcTable[n]=c>>>0;}
async function crc32(file){
  var c=0xFFFFFFFF;
  for(var at=0;at<file.size;at+=4194304){
    var b=new Uint8Array(await file.slice(at,at+4194304).arrayBuffer());
    for(var i=0;i<b.length;i++)c=crcTable[(c^b[i])&255]^(c>>>8);
  }
  return (c^0xFFFFFFFF)>>>0;
}
function bytes(list){
  var a=[];list.forEach(function(p){for(var i=0;i<p[1];i++)a.push(Math.floor(p[0]/Math.pow(256,i))%256);});
  return new Uint8Array(a);
}
async function zip(files){
  var parts=[],dir=[],offset=0,dirSize=0,used={},stamp=0;
  var total=files.reduce(function(t,f){return t+f.size;},0);
  if(total>4000000000||files.length>65000)throw new Error('Too large to zip (4 GB limit)');
  for(var i=0;i<files.length;i++){
    var f=files[i],name=f.name;
    while(used[name])name=i+'_'+name;
    used[name]=1;stamp=Math.max(stamp,f.lastModified);
    s.textContent='Zipping '+(i+1)+' of '+files.length+'…';
    var nb=new TextEncoder().encode(name),crc=await crc32(f);
    var common=[[20,2],[0x800,2],[0,2],[0,2],[33,2],[crc,4],[f.size,4],[f.size,4],[nb.length,2],[0,2]];
    var head=bytes([[0x04034b50,4]].concat(common));
    var entry=bytes([[0x02014b50,4],[20,2]].concat(common,[[0,2],[0,2],[0,2],[0,4],[offset,4]]));
    parts.push(head,nb,f);dir.push(entry,nb);
    offset+=head.length+nb.length+f.size;dirSize+=entry.length+nb.length;
  }
  var end=bytes([[0x06054b50,4],[0,2],[0,2],[files.length,2],[files.length,2],[dirSize,4],[offset,4],[0,2]]);
  return new File(parts.concat(dir,[end]),'files_'+files.length+'.zip',{type:'application/zip',lastModified:stamp});
}
var z=document.getElementById('z');
z.onchange=async function(){
  var picked=Array.from(z.files);z.value='';
  if(!picked.length)return;
  try{send(await zip(picked));}catch(e){s.textContent='❌ '+e.message;}
};
document.getElementById('st').onclick=function(){sendText(t.value);};
f.onchange=function(){Array.from(f.files).forEach(function(x){send(x);});f.value='';};
function manual(){box.hidden=false;box.focus();s.textContent='Long-press the box and tap Paste';}
document.getElementById('p').onclick=async function(){
  if(!navigator.clipboard||!navigator.clipboard.read)return manual();
  try{for(var item of await navigator.clipboard.read()){
    var k=item.types.find(function(x){return x.startsWith('image/')});
    if(k)return send(await item.getType(k));
    if(item.types.includes('text/plain'))return sendText(await (await item.getType('text/plain')).text());}
    s.textContent='Clipboard is empty';}
  catch(e){manual();}
};
box.onpaste=function(e){
  e.preventDefault();
  var i=Array.from(e.clipboardData.items).find(function(x){return x.type.startsWith('image/')});
  if(i)return send(i.getAsFile());
  var v=e.clipboardData.getData('text');
  if(v)sendText(v);else s.textContent='Nothing pasted';
};
var last='',rt=document.getElementById('rt'),cp=document.getElementById('cp');
cp.onclick=function(){rt.select();document.execCommand('copy');cp.textContent='Copied';};
async function poll(){
  var wait=2000;
  try{var a=(await (await fetch('/info?after='+(last||0),{cache:'no-store'})).text()).split('\n');
    if(a[0]&&a[0]!==last){
      var isText=a[1]==='text';wait=200;
      if(isText){rt.value=await (await fetch('/get?id='+a[0],{cache:'no-store'})).text();cp.textContent='Copy Text';}
      else received(a[0],a[2],'got');
      if(isText)rt.hidden=cp.hidden=false;
      document.getElementById('in').hidden=false;last=a[0];
    }}catch(e){}
  setTimeout(poll,wait);
}
poll();
</script></body></html>"""
    }
}
