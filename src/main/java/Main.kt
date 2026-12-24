package com.qr.receiver

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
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

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        qr = ImageView(this)
        url = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
            setPadding(0, 24, 0, 24)
        }
        preview = ImageView(this).apply { adjustViewBounds = true }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(48, 48, 48, 48)
            addView(qr, 600, 600)
            addView(url, -1, -2)
            addView(preview, -1, -2)
        }
        setContentView(ScrollView(this).apply { addView(box) })

        try {
            server = ReceiverServer(applicationContext) { uri -> runOnUiThread { show(uri) } }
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
        server?.stop()
        super.onDestroy()
    }

    private fun refresh() {
        val ip = localIp()
        if (ip == null || server == null) {
            qr.setImageDrawable(null)
            url.text = if (server == null) "Server not running"
                else "Connect Wi-Fi or turn on Hotspot, then tap here"
            url.setOnClickListener { refresh() }
            return
        }
        val link = "http://$ip:8080"
        url.text = link
        url.setOnClickListener { refresh() }
        val m = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 600, 600)
        val px = IntArray(600 * 600) { if (m[it % 600, it / 600]) Color.BLACK else Color.WHITE }
        qr.setImageBitmap(Bitmap.createBitmap(px, 600, 600, Bitmap.Config.RGB_565))
    }

    private fun localIp(): String? =
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            // hotspot / Wi-Fi interfaces only; skips mobile data and VPN
            .filter { n -> listOf("swlan", "ap", "softap", "wlan", "eth").any { n.name.startsWith(it) } }
            .sortedBy { if (it.name.startsWith("wlan")) 1 else 0 } // hotspot first
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress

    private fun show(uri: Uri) {
        preview.setImageURI(uri)
        toast("Saved to Pictures/QRReceiver")
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}

class ReceiverServer(
    private val context: Context,
    private val onImage: (Uri) -> Unit
) : NanoHTTPD(8080) {

    override fun serve(session: IHTTPSession): Response {
        if (session.uri != "/") return text(Response.Status.NOT_FOUND, "Not found")
        if (session.method == Method.GET)
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", PAGE)
        if (session.method != Method.POST) return text(Response.Status.BAD_REQUEST, "Bad request")

        val size = session.headers["content-length"]?.toLongOrNull() ?: 0
        if (size > 25L * 1024 * 1024) return text(Response.Status.BAD_REQUEST, "Image over 25 MB")

        return try {
            val files = HashMap<String, String>()
            session.parseBody(files)
            val temp = File(files["image"] ?: error("No image"))
            onImage(save(temp))
            text(Response.Status.OK, "Saved")
        } catch (e: Exception) {
            text(Response.Status.INTERNAL_ERROR, e.message ?: "Upload failed")
        }
    }

    private fun save(file: File): Uri {
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, info)
        val mime = info.outMimeType ?: error("Not an image")
        val ext = mime.substringAfter('/').replace("jpeg", "jpg")

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "shot_${System.currentTimeMillis()}.$ext")
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/QRReceiver")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Gallery insert failed")
        try {
            resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }

    private fun text(status: Response.Status, body: String) =
        newFixedLengthResponse(status, "text/plain; charset=utf-8", body)

    private companion object {
        const val PAGE = """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Send Screenshot</title><style>
body{background:#111;color:#eee;font-family:sans-serif;text-align:center;padding:24px;margin:0}
button,label,#box{display:block;box-sizing:border-box;width:100%;margin:16px 0;padding:24px;border:0;border-radius:14px;font-size:20px}
label{background:#3b82f6;color:#fff}button{background:#333;color:#fff}
#box{border:2px dashed #555;min-height:80px}#box[hidden]{display:none}
</style></head><body>
<label>Pick &amp; Send Screenshot<input id="f" type="file" accept="image/*" hidden></label>
<button id="p">Paste &amp; Send from Clipboard</button>
<div id="box" contenteditable="true" hidden></div>
<p id="s"></p>
<script>
var f=document.getElementById('f'),s=document.getElementById('s'),box=document.getElementById('box');
async function send(file){
  if(!file)return;
  s.textContent='Sending…';
  var d=new FormData();d.append('image',file,'shot');
  try{var r=await fetch('/',{method:'POST',body:d});
    s.textContent=r.ok?'✅ Sent':'❌ '+await r.text();}
  catch(e){s.textContent='❌ Receiver not reachable';}
}
f.onchange=function(){send(f.files[0]);f.value='';};
function manual(){box.hidden=false;box.focus();s.textContent='Long-press the box and tap Paste';}
document.getElementById('p').onclick=async function(){
  if(!navigator.clipboard||!navigator.clipboard.read)return manual();
  try{for(var item of await navigator.clipboard.read()){
    var t=item.types.find(function(x){return x.startsWith('image/')});
    if(t)return send(await item.getType(t));}
    s.textContent='No image in clipboard';}
  catch(e){manual();}
};
box.onpaste=function(e){
  e.preventDefault();
  var i=Array.from(e.clipboardData.items).find(function(x){return x.type.startsWith('image/')});
  if(i)send(i.getAsFile());else s.textContent='No image pasted';
};
</script></body></html>"""
    }
}
