package com.qr.receiver

import android.app.Activity
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.OpenableColumns
import android.content.ClipData
import android.content.ClipboardManager
import android.media.MediaMetadataRetriever
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
    private lateinit var preview: ImageView
    private lateinit var video: VideoView
    private lateinit var note: TextView
    private lateinit var wifiQr: ImageView
    private lateinit var wifiLabel: TextView
    private var hotspot: WifiManager.LocalOnlyHotspotReservation? = null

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
        preview = ImageView(this).apply { adjustViewBounds = true }
        video = VideoView(this).apply {
            visibility = View.GONE
            setOnClickListener { start() }
        }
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
                text = "Send file to sender"
                setOnClickListener {
                    startActivityForResult(Intent(Intent.ACTION_GET_CONTENT)
                        .setType("*/*").addCategory(Intent.CATEGORY_OPENABLE), 1)
                }
            }, -1, -2)
            addView(Button(this@MainActivity).apply {
                text = "Send text to sender"
                setOnClickListener { sendText() }
            }, -1, -2)
            addView(preview, -1, -2)
            addView(video, -1, 700)
            addView(note, -1, -2)
        }
        setContentView(ScrollView(this).apply { addView(box) })

        try {
            server = ReceiverServer(applicationContext) { uri, mime, msg -> runOnUiThread { show(uri, mime, msg) } }
                .apply { start(30_000, false) }
        } catch (e: Exception) {
            toast("Server failed: ${e.message}")
        }
    }

    // Re-read the IP after returning from Wi-Fi / hotspot settings
    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        hotspot?.close()
        server?.stop()
        super.onDestroy()
    }

    private fun refresh() {
        val (name, pass) = wifi()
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
        val ip = localIp()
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
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != 1 || resultCode != RESULT_OK || uri == null) return
        server?.share(Outgoing(uri = uri, name = nameOf(uri)))
        toast("Ready on sender page")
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
            .setNeutralButton("Auto hotspot") { _, _ -> autoHotspot() }
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                getPreferences(MODE_PRIVATE).edit()
                    .putString("ssid", name.text.toString())
                    .putString("pass", pass.text.toString())
                    .apply()
                refresh()
            }
            .show()
    }

    private fun autoHotspot() {
        val needed = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (checkSelfPermission(needed[0]) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(needed, 2)
        else startHotspot()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (code != 2) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) startHotspot()
        else toast("Permission denied")
    }

    @Suppress("DEPRECATION", "MissingPermission")
    private fun startHotspot() {
        if (hotspot != null) {
            refresh()
            return
        }
        val callback = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                hotspot = r
                val (name, pass) = if (Build.VERSION.SDK_INT >= 30)
                    r.softApConfiguration.let { it.ssid to it.passphrase }
                else r.wifiConfiguration.let { it?.SSID to it?.preSharedKey }
                getPreferences(MODE_PRIVATE).edit()
                    .putString("ssid", name ?: "")
                    .putString("pass", pass ?: "")
                    .apply()
                // the hotspot gets its IP a moment after starting
                qr.postDelayed({ refresh() }, 1500)
            }

            override fun onStopped() { hotspot = null }

            override fun onFailed(reason: Int) = toast("Hotspot failed: turn off system hotspot, then retry")
        }
        try {
            getSystemService(WifiManager::class.java).startLocalOnlyHotspot(callback, null)
        } catch (e: Exception) {
            toast("Hotspot failed: turn on Location and Wi-Fi, turn off system hotspot")
        }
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
        video.stopPlayback()
        video.visibility = View.GONE
        preview.setImageDrawable(null)
        note.text = msg ?: ""
        when {
            msg != null -> {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("QR Receiver", msg))
                toast("Text copied to clipboard")
            }
            mime.startsWith("video/") -> {
                video.visibility = View.VISIBLE
                video.setVideoURI(uri)
                video.start()
                toast("Saved to Movies/QRReceiver")
            }
            else -> {
                preview.setImageURI(uri)
                toast("Saved to Pictures/QRReceiver")
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}

class Outgoing(val uri: Uri? = null, val name: String = "", val text: String? = null) {
    val id = System.currentTimeMillis()
}

class ReceiverServer(
    private val context: Context,
    private val onItem: (Uri?, String, String?) -> Unit
) : NanoHTTPD(8080) {

    override fun serve(session: IHTTPSession): Response {
        val out = outgoing
        if (session.uri == "/info") return text(Response.Status.OK,
            if (out == null) "" else "${out.id}\n${if (out.text != null) "text" else "file"}\n${out.name}")
        if (session.uri == "/get" && out != null) return download(out)
        if (session.uri != "/") return text(Response.Status.NOT_FOUND, "Not found")
        if (session.method == Method.GET)
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", PAGE)
        if (session.method != Method.POST) return text(Response.Status.BAD_REQUEST, "Bad request")

        val size = session.headers["content-length"]?.toLongOrNull() ?: 0
        if (size > 500L * 1024 * 1024) return text(Response.Status.BAD_REQUEST, "File over 500 MB")

        return try {
            val files = HashMap<String, String>()
            session.parseBody(files)
            val msg = files["text"]
            if (msg != null) {
                // sent as a file part so non-English text stays UTF-8
                onItem(null, "text/plain", File(msg).readText())
            } else {
                save(File(files["file"] ?: error("Nothing received")))
            }
            text(Response.Status.OK, "Saved")
        } catch (e: Exception) {
            text(Response.Status.INTERNAL_ERROR, e.message ?: "Upload failed")
        }
    }

    @Volatile private var outgoing: Outgoing? = null

    fun share(item: Outgoing) { outgoing = item }

    private fun download(out: Outgoing): Response {
        out.text?.let { return text(Response.Status.OK, it) }
        return try {
            val resolver = context.contentResolver
            val type = resolver.getType(out.uri!!) ?: "application/octet-stream"
            newChunkedResponse(Response.Status.OK, type, resolver.openInputStream(out.uri)).apply {
                addHeader("Content-Disposition", "attachment; filename*=UTF-8''" + Uri.encode(out.name))
            }
        } catch (e: Exception) {
            text(Response.Status.INTERNAL_ERROR, "File no longer available")
        }
    }

    private fun videoMime(file: File): String? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.path)
            if (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == null) null
            else r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
        } catch (e: Exception) {
            null
        } finally {
            r.release()
        }
    }

    private fun save(file: File) {
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, info)
        val mime = info.outMimeType ?: videoMime(file) ?: error("Not an image or video")
        val isVideo = mime.startsWith("video/")
        val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            ?: if (isVideo) "mp4" else "jpg"
        val folder = if (isVideo) "Movies/QRReceiver" else "Pictures/QRReceiver"
        val target = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "qr_${System.currentTimeMillis()}.$ext")
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, folder)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(target, values)
            ?: error("Gallery insert failed")
        try {
            resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        onItem(uri, mime, null)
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
</style></head><body>
<label>Pick &amp; Send Photo / Video<input id="f" type="file" accept="image/*,video/*" hidden></label>
<button id="p">Paste &amp; Send from Clipboard</button>
<div id="box" contenteditable="true" hidden></div>
<textarea id="t" placeholder="Type or paste text"></textarea>
<button id="st">Send Text</button>
<p id="s"></p>
<div id="in" hidden><h3>From receiver</h3>
<textarea id="rt" readonly></textarea><button id="cp">Copy Text</button>
<a id="dl" href="/get" style="color:#3b82f6;font-size:20px"></a></div>
<script>
var f=document.getElementById('f'),s=document.getElementById('s'),box=document.getElementById('box');
function send(data,field){
  if(!data)return;
  var d=new FormData();d.append(field||'file',data,'upload');
  var x=new XMLHttpRequest();x.open('POST','/');
  x.upload.onprogress=function(e){if(e.lengthComputable)s.textContent='Sending '+Math.round(e.loaded*100/e.total)+'%';};
  x.onload=function(){s.textContent=x.status==200?'✅ Sent':'❌ '+x.responseText;};
  x.onerror=function(){s.textContent='❌ Receiver not reachable';};
  s.textContent='Sending…';x.send(d);
}
function sendText(v){if(v)send(new Blob([v],{type:'text/plain'}),'text');}
var t=document.getElementById('t');
document.getElementById('st').onclick=function(){sendText(t.value);};
f.onchange=function(){send(f.files[0]);f.value='';};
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
var last='',rt=document.getElementById('rt'),cp=document.getElementById('cp'),dl=document.getElementById('dl');
cp.onclick=function(){rt.select();document.execCommand('copy');cp.textContent='Copied';};
async function poll(){
  try{var a=(await (await fetch('/info',{cache:'no-store'})).text()).split('\n');
    if(a[0]&&a[0]!==last){
      var isText=a[1]==='text';
      if(isText){rt.value=await (await fetch('/get',{cache:'no-store'})).text();cp.textContent='Copy Text';}
      else dl.textContent='⬇ Download '+a[2];
      rt.hidden=cp.hidden=!isText;dl.hidden=isText;
      document.getElementById('in').hidden=false;last=a[0];
    }}catch(e){}
  setTimeout(poll,2000);
}
poll();
</script></body></html>"""
    }
}
