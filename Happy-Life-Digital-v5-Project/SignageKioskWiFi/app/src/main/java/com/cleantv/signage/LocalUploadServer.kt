package com.cleantv.signage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.concurrent.thread

interface RemoteCallbacks {
    fun onStateChanged()
    fun onRemoteCommand(cmd: String)
    fun getNowPlayingName(): String
    fun getNowPlayingFile(): File?
    fun isPaused(): Boolean
    fun setVolumePercent(percent: Int)
    fun getVolumePercent(): Int
}

class LocalUploadServer(
    private val context: Context,
    private val port: Int = 8080,
    private val callbacks: RemoteCallbacks
) {
    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun start() {
        if (running) return
        running = true
        thread(isDaemon = true, name = "HLDServer") {
            try {
                serverSocket = ServerSocket(port)
                while (running) {
                    val client = try { serverSocket?.accept() ?: break } catch (_: Exception) { break }
                    thread(isDaemon = true) { handleClient(client) }
                }
            } catch (_: Exception) {}
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    fun getLocalIpAddress(): String = try {
        NetworkInterface.getNetworkInterfaces()?.toList()
            ?.flatMap { it.inetAddresses.toList() }
            ?.firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
            ?.hostAddress ?: "TV-IP"
    } catch (_: Exception) { "TV-IP" }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 180_000
            val input = BufferedInputStream(s.getInputStream())
            val output = BufferedOutputStream(s.getOutputStream())
            val requestLine = readLineAscii(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val rawTarget = parts[1]

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLineAscii(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }

            val path = rawTarget.substringBefore('?')
            val query = if (rawTarget.contains('?')) rawTarget.substringAfter('?') else ""
            val params = parseQuery(query)
            val cookiePin = parseCookie(headers["cookie"].orEmpty())["hld_pin"]
            val authed = cookiePin == SignagePrefs.DEFAULT_PIN

            // Public logo asset for Login + Dashboard header
            if (method == "GET" && path == "/logo") {
                val bytes = getLogoBytes()
                if (bytes != null) sendRaw(output, 200, "OK", "image/png", bytes)
                else sendText(output, 404, "Not Found", "No logo")
                return
            }

            if (method == "POST" && path == "/login") {
                val len = headers["content-length"]?.toIntOrNull() ?: 0
                val pin = parseQuery(readBody(input, len))["pin"].orEmpty().trim()
                if (pin == SignagePrefs.DEFAULT_PIN) {
                    sendRaw(output, 200, "OK", "text/plain; charset=utf-8", "OK".toByteArray(),
                        "Set-Cookie: hld_pin=${SignagePrefs.DEFAULT_PIN}; Path=/; Max-Age=86400\r\n")
                } else {
                    sendText(output, 401, "Unauthorized", "Wrong PIN")
                }
                return
            }

            if (method == "GET" && path == "/") {
                if (!authed) sendHtml(output, 200, "OK", buildLoginPage())
                else sendHtml(output, 200, "OK", buildDashboardPage())
                return
            }

            if (!authed) {
                sendText(output, 401, "Unauthorized", "Login required")
                return
            }

            when {
                method == "GET" && path == "/thumb" -> {
                    val safe = sanitizeFileName(params["name"].orEmpty())
                    val f = File(SignagePrefs.adsDir(context), safe)
                    val bytes = makeThumbnail(f)
                    if (bytes != null) {
                        sendRaw(output, 200, "OK", "image/jpeg", bytes, "Cache-Control: max-age=3600\r\n")
                    } else {
                        sendText(output, 404, "Not Found", "No thumb")
                    }
                }
                method == "GET" && path == "/preview" -> {
                    val f = callbacks.getNowPlayingFile()
                    val bytes = if (f != null) makeThumbnail(f, 520) else null
                    if (bytes != null) {
                        sendRaw(output, 200, "OK", "image/jpeg", bytes, "Cache-Control: no-store\r\n")
                    } else {
                        sendText(output, 404, "Not Found", "No preview")
                    }
                }
                method == "GET" && path == "/status" -> {
                    val np = callbacks.getNowPlayingName().replace("\"", "\\\"")
                    val paused = callbacks.isPaused()
                    val vol = callbacks.getVolumePercent()
                    val usbCount = SignagePrefs.getUsbMediaFiles().size
                    val pk = (callbacks.getNowPlayingFile()?.name ?: "").replace("\"", "\\\"")
                    val json = "{\"nowPlaying\":\"$np\",\"previewKey\":\"$pk\",\"paused\":$paused,\"volume\":$vol,\"usbCount\":$usbCount}"
                    sendRaw(output, 200, "OK", "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))
                }
                method == "POST" && path == "/control" -> {
                    val cmd = params["cmd"].orEmpty()
                    if (cmd == "vol") {
                        val pct = params["val"]?.toIntOrNull()?.coerceIn(0, 100) ?: 50
                        mainHandler.post { callbacks.setVolumePercent(pct) }
                    } else {
                        mainHandler.post { callbacks.onRemoteCommand(cmd) }
                    }
                    sendText(output, 200, "OK", "OK")
                }
                method == "POST" && path == "/quick" -> {
                    val key = params["key"].orEmpty()
                    val v = params["val"] == "1"
                    when (key) {
                        "muted" -> SignagePrefs.setMuted(context, v)
                        "clock" -> SignagePrefs.setClockEnabled(context, v)
                        "tickerOn" -> SignagePrefs.setTickerEnabled(context, v)
                        "qrOn" -> SignagePrefs.setQrEnabled(context, v)
                    }
                    mainHandler.post { callbacks.onStateChanged() }
                    sendText(output, 200, "OK", "OK")
                }
                method == "POST" && path == "/liveSize" -> {
                    val key = params["key"].orEmpty()
                    val v = params["val"]?.toIntOrNull()
                    if (v != null) {
                        when (key) {
                            "clockSizeSp" -> SignagePrefs.setClockSizeSp(context, v)
                            "qrSizeDp" -> SignagePrefs.setQrSizeDp(context, v)
                        }
                        mainHandler.post { callbacks.onStateChanged() }
                    }
                    sendText(output, 200, "OK", "OK")
                }
                method == "POST" && path == "/upload" -> {
                    val safe = sanitizeFileName(params["name"].orEmpty().ifBlank { "media_${System.currentTimeMillis()}.mp4" })
                    val ext = safe.substringAfterLast('.', "").lowercase()
                    if (ext !in setOf("mp4", "jpg", "jpeg", "png")) {
                        sendText(output, 400, "Bad Request", "Only .mp4, .jpg, .jpeg, .png allowed")
                        return
                    }
                    val len = headers["content-length"]?.toLongOrNull() ?: 0L
                    if (len <= 0L) {
                        sendText(output, 400, "Bad Request", "Empty upload")
                        return
                    }
                    saveStream(input, File(SignagePrefs.adsDir(context), safe), len)
                    SignagePrefs.getOrderedInternalMediaFiles(context)
                    mainHandler.post { callbacks.onStateChanged() }
                    sendText(output, 200, "OK", "Uploaded: $safe")
                }
                method == "POST" && path == "/delete" -> {
                    val safe = sanitizeFileName(params["name"].orEmpty())
                    val f = File(SignagePrefs.adsDir(context), safe)
                    if (f.exists() && f.isFile) f.delete()
                    SignagePrefs.getOrderedInternalMediaFiles(context)
                    mainHandler.post { callbacks.onStateChanged() }
                    sendText(output, 200, "OK", "Deleted")
                }
                method == "POST" && path == "/move" -> {
                    val safe = sanitizeFileName(params["name"].orEmpty())
                    val dir = params["dir"].orEmpty()
                    SignagePrefs.moveItem(context, safe, if (dir == "up") -1 else 1)
                    mainHandler.post { callbacks.onStateChanged() }
                    sendText(output, 200, "OK", "Moved")
                }
                method == "POST" && path == "/settings" -> {
                    val len = headers["content-length"]?.toIntOrNull() ?: 0
                    val form = parseQuery(readBody(input, len))
                    SignagePrefs.setMuted(context, form["muted"] == "1")
                    SignagePrefs.setClockEnabled(context, form["clock"] == "1")
                    SignagePrefs.setTickerEnabled(context, form["tickerOn"] == "1")
                    form["tickerText"]?.let { SignagePrefs.setTickerText(context, it) }
                    form["imgSec"]?.toIntOrNull()?.let { SignagePrefs.setImageSeconds(context, it) }
                    form["transition"]?.let { SignagePrefs.setTransition(context, it) }
                    form["transMs"]?.toIntOrNull()?.let { SignagePrefs.setTransitionMs(context, it) }
                    SignagePrefs.setQrEnabled(context, form["qrOn"] == "1")
                    form["shopName"]?.let { SignagePrefs.setShopName(context, it) }
                    form["qrType"]?.let { SignagePrefs.setQrType(context, it) }
                    form["qrValue"]?.let { SignagePrefs.setQrValue(context, it) }
                    form["qrCaption"]?.let { SignagePrefs.setQrCaption(context, it) }
                    form["tickerSpeed"]?.let { SignagePrefs.setTickerSpeed(context, it) }
                    form["qrPos"]?.let { SignagePrefs.setQrPos(context, it) }
                    form["qrSize"]?.let { SignagePrefs.setQrSize(context, it) }
                    SignagePrefs.setQrShowText(context, form["qrShowText"] == "1")
                    form["clockSizeSp"]?.toIntOrNull()?.let { SignagePrefs.setClockSizeSp(context, it) }
                    form["qrSizeDp"]?.toIntOrNull()?.let { SignagePrefs.setQrSizeDp(context, it) }
                    mainHandler.post { callbacks.onStateChanged() }
                    sendText(output, 200, "OK", "Saved")
                }
                method == "POST" && path == "/logout" -> {
                    sendRaw(output, 200, "OK", "text/plain; charset=utf-8", "OK".toByteArray(),
                        "Set-Cookie: hld_pin=; Path=/; Max-Age=0\r\n")
                }
                else -> sendText(output, 404, "Not Found", "Not found")
            }
        }
    }

    private fun getLogoBytes(): ByteArray? {
        return try {
            val bmp = BitmapFactory.decodeResource(context.resources, R.drawable.hl_logo) ?: return null
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
            out.toByteArray()
        } catch (_: Exception) { null }
    }

    private fun makeThumbnail(file: File, maxDim: Int = 240): ByteArray? {
        if (!file.exists()) return null
        return try {
            val bmp: Bitmap? = if (SignagePrefs.isImageFile(file)) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                var sample = 1
                while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeFile(file.absolutePath, opts)
            } else if (SignagePrefs.isVideoFile(file)) {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(file.absolutePath)
                    val frame = mmr.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: mmr.frameAtTime
                    if (frame != null && (frame.width > maxDim || frame.height > maxDim)) {
                        val scale = maxDim.toFloat() / maxOf(frame.width, frame.height).toFloat()
                        val scaled = Bitmap.createScaledBitmap(frame, (frame.width * scale).toInt().coerceAtLeast(1), (frame.height * scale).toInt().coerceAtLeast(1), true)
                        if (scaled != frame) frame.recycle()
                        scaled
                    } else frame
                } finally {
                    try { mmr.release() } catch (_: Exception) {}
                }
            } else null
            if (bmp == null) return null
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 78, out)
            bmp.recycle()
            out.toByteArray()
        } catch (_: Exception) { null }
    }

    private fun readBody(input: BufferedInputStream, length: Int): String {
        if (length <= 0) return ""
        val buf = ByteArray(length)
        var readTotal = 0
        while (readTotal < length) {
            val r = input.read(buf, readTotal, length - readTotal)
            if (r == -1) break
            readTotal += r
        }
        return String(buf, 0, readTotal, Charsets.UTF_8)
    }

    private fun saveStream(input: BufferedInputStream, dest: File, length: Long) {
        val buf = ByteArray(16 * 1024)
        var rem = length
        FileOutputStream(dest).use { fos ->
            while (rem > 0) {
                val r = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                if (r == -1) break
                fos.write(buf, 0, r)
                rem -= r
            }
        }
    }

    private fun readLineAscii(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        return query.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
        }.toMap()
    }

    private fun parseCookie(cookieHeader: String): Map<String, String> {
        if (cookieHeader.isBlank()) return emptyMap()
        return cookieHeader.split(';').mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null
            else part.substring(0, idx).trim() to part.substring(idx + 1).trim()
        }.toMap()
    }

    private fun sanitizeFileName(name: String): String =
        File(name).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")

    private fun freeSpaceText(): String = try {
        val stat = StatFs(SignagePrefs.adsDir(context).path)
        val mb = (stat.availableBlocksLong * stat.blockSizeLong) / (1024.0 * 1024.0)
        if (mb >= 1024) String.format("%.1f GB ফ্রি", mb / 1024.0) else String.format("%.0f MB ফ্রি", mb)
    } catch (_: Exception) { "" }

    private fun escapeHtml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun buildLoginPage(): String = """
        <!DOCTYPE html>
        <html lang="bn">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width,initial-scale=1">
          <title>Happy Life Digital</title>
          <style>
            *{box-sizing:border-box}
            body{font-family:system-ui,-apple-system,sans-serif;background:radial-gradient(circle at top,#1e3a8a 0%,#0b1220 55%,#050914 100%);color:#f8fafc;margin:0;padding:24px;display:flex;align-items:center;min-height:100vh}
            .card{width:100%;max-width:360px;margin:auto;background:rgba(15,23,42,.72);backdrop-filter:blur(16px);border:1px solid rgba(148,163,184,.2);border-radius:24px;padding:28px 24px;text-align:center;box-shadow:0 24px 60px rgba(0,0,0,.55)}
            .logoBox{display:inline-block;background:#fff;border-radius:16px;padding:10px 18px;margin-bottom:14px}
            .logoBox img{height:52px;display:block}
            h2{margin:0;font-size:21px;font-weight:800}
            .sub{color:#94a3b8;font-size:12px;margin:6px 0 20px}
            input{width:100%;padding:14px;font-size:22px;text-align:center;letter-spacing:8px;border-radius:14px;border:1px solid rgba(148,163,184,.28);background:rgba(2,6,23,.65);color:#fff;outline:none}
            input:focus{border-color:#3b82f6;box-shadow:0 0 0 3px rgba(59,130,246,.2)}
            button{width:100%;margin-top:14px;padding:14px;border:0;border-radius:14px;background:linear-gradient(135deg,#dc2626,#b91c1c);color:#fff;font-size:16px;font-weight:700;cursor:pointer;box-shadow:0 10px 24px rgba(220,38,38,.35)}
            #msg{margin-top:12px;color:#f87171;font-size:13px;min-height:18px}
          </style>
        </head>
        <body>
          <div class="card">
            <div class="logoBox"><img src="/logo" alt="HL" /></div>
            <h2>Happy Life Digital</h2>
            <div class="sub">আপনার ডিজিটাল যাত্রার বিশ্বস্ত সঙ্গী · 01333512963</div>
            <input id="pin" type="password" inputmode="numeric" maxlength="6" placeholder="••••" />
            <button onclick="login()">লগইন করুন</button>
            <div id="msg"></div>
          </div>
          <script>
            async function login(){
              const pin=document.getElementById('pin').value.trim();
              const r=await fetch('/login',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:'pin='+encodeURIComponent(pin)});
              if(r.ok){location.reload();}else{document.getElementById('msg').textContent='ভুল PIN! আবার চেষ্টা করুন।';}
            }
            document.getElementById('pin').addEventListener('keydown',e=>{if(e.key==='Enter')login();});
            async function liveSize(key,val){
              try{ await fetch('/liveSize?key='+encodeURIComponent(key)+'&val='+encodeURIComponent(val),{method:'POST'}); }catch(e){}
            }
            function updateMiniPreview(){
              const qrDp=parseInt(document.getElementById('qrSizeDp').value)||48;
              const clkSp=parseInt(document.getElementById('clockSizeSp').value)||20;
              document.getElementById('qrSizeLbl').textContent=qrDp+'dp';
              document.getElementById('clockSizeLbl').textContent=clkSp+'sp';
              const miniClk=document.getElementById('miniClock');
              miniClk.style.display=document.getElementById('clock').checked?'block':'none';
              miniClk.style.fontSize=Math.max(6,Math.round(clkSp*0.42))+'px';
              const qbox=document.getElementById('miniQrBox');
              const qpx=Math.max(12,Math.round(qrDp*0.36));
              qbox.style.width=qpx+'px';qbox.style.height=qpx+'px';
              document.getElementById('miniQrTxt').style.display=document.getElementById('qrShowText').checked?'block':'none';
              const mq=document.getElementById('miniQr');
              mq.style.top='';mq.style.bottom='';mq.style.left='';mq.style.right='';mq.style.transform='';
              const pos=document.getElementById('qrPos').value;
              if(pos==='top-left'){mq.style.top='8px';mq.style.left='8px';}
              else if(pos==='top-center'){mq.style.top='8px';mq.style.left='50%';mq.style.transform='translateX(-50%)';}
              else if(pos==='top-right'){mq.style.top='30px';mq.style.right='8px';}
              else if(pos==='bottom-center'){mq.style.bottom='14px';mq.style.left='50%';mq.style.transform='translateX(-50%)';}
              else if(pos==='bottom-right'){mq.style.bottom='30px';mq.style.right='8px';}
              else{mq.style.bottom='14px';mq.style.left='8px';}
            }
            updateMiniPreview();
          </script>
        </body>
        </html>
    """.trimIndent()

    private fun buildDashboardPage(): String {
        val files = SignagePrefs.getOrderedInternalMediaFiles(context)
        val usbFiles = SignagePrefs.getUsbMediaFiles()
        val mutedOn = SignagePrefs.isMuted(context)
        val clockOn = SignagePrefs.isClockEnabled(context)
        val tickerOn = SignagePrefs.isTickerEnabled(context)
        val qrOn = SignagePrefs.isQrEnabled(context)
        val tickerText = escapeHtml(SignagePrefs.getTickerText(context))
        val imgSec = SignagePrefs.getImageSeconds(context)
        val trans = SignagePrefs.getTransition(context)
        val transMs = SignagePrefs.getTransitionMs(context)
        val shopName = escapeHtml(SignagePrefs.getShopName(context))
        val qrType = SignagePrefs.getQrType(context)
        val qrValue = escapeHtml(SignagePrefs.getQrValue(context))
        val qrCaption = escapeHtml(SignagePrefs.getQrCaption(context))
        val tickerSpeed = SignagePrefs.getTickerSpeed(context)
        val qrPos = SignagePrefs.getQrPos(context)
        val qrSize = SignagePrefs.getQrSize(context)
        val qrShowText = SignagePrefs.isQrShowText(context)
        val clockSizeSp = SignagePrefs.getClockSizeSp(context)
        val qrSizeDp = SignagePrefs.getQrSizeDp(context)
        val freeText = freeSpaceText()
        val nowPlaying = escapeHtml(callbacks.getNowPlayingName())
        val vol = callbacks.getVolumePercent()

        fun sel(cur: String, t: String) = if (cur == t) "selected" else ""
        fun cls(on: Boolean) = if (on) "qpill on" else "qpill"
        fun chk(on: Boolean) = if (on) "checked" else ""

        val mediaRows = if (files.isEmpty()) {
            "<div class='empty'>কোনো ভিডিও বা ছবি আপলোড করা হয়নি।</div>"
        } else {
            files.mapIndexed { idx, f ->
                val isImg = SignagePrefs.isImageFile(f)
                val sizeMb = String.format("%.1f MB", f.length() / 1048576.0)
                val enc = URLEncoder.encode(f.name, "UTF-8")
                val upDis = if (idx == 0) "disabled" else ""
                val dnDis = if (idx == files.lastIndex) "disabled" else ""
                val thumbHtml = if (isImg) {
                    "<img class='thumb' src='/thumb?name=$enc' loading='lazy' alt='' />"
                } else {
                    "<div class='thumb vid'>🎬</div>"
                }
                val kind = if (isImg) "ছবি" else "ভিডিও"
                """
                <div class="mrow">
                  $thumbHtml
                  <div class="minfo">
                    <div class="mname">${escapeHtml(f.name)}</div>
                    <div class="mmeta">$kind · $sizeMb</div>
                  </div>
                  <div class="mbtns">
                    <button class="ic" $upDis onclick="mv('$enc','up')">▲</button>
                    <button class="ic" $dnDis onclick="mv('$enc','down')">▼</button>
                    <button class="ic del" onclick="delItem('$enc')">✕</button>
                  </div>
                </div>
                """.trimIndent()
            }.joinToString("")
        }

        val usbBanner = if (usbFiles.isEmpty()) {
            "<div class='usbChip'>USB: <span>পেনড্রাইভ নেই</span></div>"
        } else {
            "<div class='usbChip active'>USB: <span>${usbFiles.size}টি ফাইল চলছে</span></div>"
        }

        return """
        <!DOCTYPE html>
        <html lang="bn">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
          <title>Happy Life Digital</title>
          <style>
            *{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
            body{font-family:system-ui,-apple-system,sans-serif;background:radial-gradient(circle at top,#172554 0%,#0b1220 48%,#050914 100%);color:#f8fafc;margin:0;padding:0 0 88px;min-height:100vh}
            .topbar{position:sticky;top:0;z-index:20;display:flex;align-items:center;justify-content:space-between;padding:12px 14px;background:rgba(11,18,32,.82);backdrop-filter:blur(14px);border-bottom:1px solid rgba(148,163,184,.16)}
            .brand{display:flex;align-items:center;gap:10px}
            .brand img{height:30px;background:#fff;border-radius:8px;padding:3px 6px}
            .btitle{font-weight:800;font-size:15px;line-height:1.1}
            .bsub{font-size:11px;color:#22c55e;display:flex;align-items:center;gap:5px;margin-top:2px}
            .dot{width:7px;height:7px;border-radius:99px;background:#22c55e;display:inline-block}
            .topRight{display:flex;align-items:center;gap:7px}
            .storePill{background:rgba(30,58,138,.65);border:1px solid rgba(96,165,250,.28);color:#e2e8f0;font-size:11px;padding:5px 9px;border-radius:99px;white-space:nowrap}
            .logoutBtn{background:rgba(220,38,38,.18);border:1px solid rgba(248,113,113,.35);color:#fca5a5;border-radius:10px;padding:5px 9px;font-size:12px;font-weight:700}

            .wrap{max-width:560px;margin:0 auto;padding:14px}
            .tab{display:none}
            .tab.show{display:block}
            .card{background:rgba(17,28,50,.68);backdrop-filter:blur(14px);border:1px solid rgba(148,163,184,.18);border-radius:20px;padding:16px;margin-bottom:12px;box-shadow:0 12px 32px rgba(0,0,0,.3)}
            h3{margin:0 0 10px;font-size:15px;font-weight:700;color:#e2e8f0}

            .npBox{background:linear-gradient(135deg,rgba(30,58,138,.45),rgba(15,23,42,.8));border:1px solid rgba(96,165,250,.25);border-radius:16px;padding:14px}
            .npLabel{font-size:11px;text-transform:uppercase;letter-spacing:.08em;color:#93c5fd}
            .npName{font-size:16px;font-weight:700;margin-top:4px;word-break:break-word}
            .npState{font-size:12px;color:#cbd5e1;margin-top:4px}
            .usbChip{display:inline-block;margin-top:10px;font-size:11px;padding:4px 10px;border-radius:99px;background:rgba(15,23,42,.7);border:1px solid rgba(148,163,184,.2);color:#94a3b8}
            .usbChip.active{color:#4ade80;border-color:rgba(74,222,128,.35)}

            .remote{display:grid;grid-template-columns:1fr 1.35fr 1fr;gap:10px;margin-top:12px}
            .rbtn{border:0;border-radius:14px;padding:14px 8px;font-size:14px;font-weight:700;color:#fff;background:rgba(30,58,138,.75);border:1px solid rgba(148,163,184,.18);cursor:pointer}
            .rbtn.main{background:linear-gradient(135deg,#dc2626,#b91c1c);box-shadow:0 8px 20px rgba(220,38,38,.35);border:0}
            .volRow{display:flex;align-items:center;gap:10px;margin-top:14px}
            .volRow input[type=range]{flex:1;accent-color:#3b82f6}

            .quickGrid{display:grid;grid-template-columns:1fr 1fr;gap:9px}
            .qpill{border:1px solid rgba(148,163,184,.22);background:rgba(15,23,42,.65);color:#cbd5e1;border-radius:14px;padding:12px;font-size:13px;font-weight:700;text-align:center;cursor:pointer}
            .qpill.on{background:rgba(34,197,94,.16);border-color:rgba(74,222,128,.45);color:#86efac}

            .dropZone{border:2px dashed rgba(96,165,250,.4);border-radius:16px;padding:16px;text-align:center;background:rgba(2,6,23,.35)}
            .dropZone input[type=file]{width:100%;margin-bottom:10px;color:#cbd5e1;font-size:13px}
            .primaryBtn{width:100%;border:0;border-radius:13px;padding:13px;font-size:15px;font-weight:700;color:#fff;background:linear-gradient(135deg,#dc2626,#b91c1c);cursor:pointer;box-shadow:0 8px 18px rgba(220,38,38,.3)}
            .blueBtn{width:100%;border:0;border-radius:13px;padding:13px;font-size:15px;font-weight:700;color:#fff;background:linear-gradient(135deg,#2563eb,#1e3a8a);cursor:pointer}
            .progWrap{display:none;background:#020617;border-radius:99px;overflow:hidden;margin-top:10px;height:20px;border:1px solid rgba(148,163,184,.25)}
            .progBar{height:100%;width:0%;background:linear-gradient(90deg,#22c55e,#4ade80);color:#052e16;font-size:11px;font-weight:800;line-height:20px;text-align:center;transition:width .15s}

            .mrow{display:flex;align-items:center;gap:10px;padding:10px 0;border-bottom:1px solid rgba(148,163,184,.12)}
            .mrow:last-child{border-bottom:0}
            .thumb{width:54px;height:40px;border-radius:10px;object-fit:cover;background:#0f172a;border:1px solid rgba(148,163,184,.2);flex-shrink:0}
            .thumb.vid{display:flex;align-items:center;justify-content:center;font-size:20px}
            .minfo{flex:1;min-width:0}
            .mname{font-size:13px;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
            .mmeta{font-size:11px;color:#94a3b8;margin-top:2px}
            .mbtns{display:flex;gap:5px;flex-shrink:0}
            .ic{border:0;border-radius:9px;padding:7px 9px;font-size:12px;font-weight:700;background:rgba(30,41,59,.9);color:#e2e8f0;cursor:pointer}
            .ic:disabled{opacity:.3}
            .ic.del{background:rgba(220,38,38,.85);color:#fff}
            .empty{color:#94a3b8;font-size:13px;text-align:center;padding:16px 0}

            .lbl{font-size:12px;color:#cbd5e1;margin:8px 0 4px}
            input[type=text],input[type=number],select{width:100%;padding:11px 12px;border-radius:12px;border:1px solid rgba(148,163,184,.24);background:rgba(2,6,23,.55);color:#fff;font-size:14px;outline:none}
            .twoCol{display:grid;grid-template-columns:1fr 1fr;gap:10px}
            .chk{display:flex;align-items:center;gap:9px;margin:8px 0;font-size:14px}
            .note{font-size:12px;color:#38bdf8;margin-top:8px;min-height:16px}
            .fixedNote{text-align:center;font-size:11px;color:#94a3b8;margin-top:6px}

            .nav{position:fixed;bottom:0;left:0;right:0;z-index:30;display:grid;grid-template-columns:1fr 1fr 1fr;background:rgba(11,18,32,.92);backdrop-filter:blur(16px);border-top:1px solid rgba(148,163,184,.18);padding:8px 10px}
            .nbtn{border:0;background:transparent;color:#94a3b8;font-size:12px;font-weight:700;padding:8px 4px;border-radius:12px;cursor:pointer}
            .nbtn.active{color:#fff;background:rgba(30,58,138,.55)}
          </style>
        </head>
        <body>
          <div class="topbar">
            <div class="brand">
              <img src="/logo" alt="HL" />
              <div>
                <div class="btitle">Happy Life Digital</div>
                <div class="bsub"><span class="dot"></span> Live · 01333512963</div>
              </div>
            </div>
            <div class="topRight">
              <span class="storePill">$freeText</span>
              <button class="logoutBtn" onclick="logout()">লগআউট</button>
            </div>
          </div>

          <div class="wrap">
            <!-- TAB 1: REMOTE CONTROL -->
            <div id="tab-remote" class="tab show">
              <div class="card">
                <div class="npBox">
                  <div class="npLabel">এখন টিভিতে চলছে (লাইভ প্রিভিউ)</div>
                  <img id="pvImg" src="/preview" alt="" style="width:100%;max-height:175px;object-fit:cover;border-radius:10px;margin:8px 0;background:#020617;display:none" onload="this.style.display='block'" onerror="this.style.display='none'" />
                  <div class="npName" id="np">$nowPlaying</div>
                  <div class="npState" id="ps">চলছে...</div>
                  $usbBanner
                </div>
                <div class="remote">
                  <button class="rbtn" onclick="cmd('prev')">⏮ আগের</button>
                  <button class="rbtn main" onclick="cmd('toggle')">⏯ থামান / চালান</button>
                  <button class="rbtn" onclick="cmd('next')">পরের ⏭</button>
                </div>
                <div class="volRow">
                  <span style="font-size:13px">🔊</span>
                  <input id="vol" type="range" min="0" max="100" value="$vol" oninput="document.getElementById('volTxt').textContent=this.value+'%'" onchange="setVol(this.value)" />
                  <b id="volTxt" style="font-size:13px;width:40px;text-align:right">$vol%</b>
                </div>
              </div>

              <div class="card">
                <h3>কুইক কন্ট্রোল</h3>
                <div class="quickGrid">
                  <button id="q-clock" class="${cls(clockOn)}" onclick="quickToggle('clock',this)">🕒 সময়</button>
                  <button id="q-tickerOn" class="${cls(tickerOn)}" onclick="quickToggle('tickerOn',this)">📰 Ticker বার</button>
                  <button id="q-qrOn" class="${cls(qrOn)}" onclick="quickToggle('qrOn',this)">▣ ক্লায়েন্ট QR</button>
                  <button id="q-muted" class="${cls(mutedOn)}" onclick="quickToggle('muted',this)">🔇 সাউন্ড Mute</button>
                </div>
              </div>

              <div class="card">
                <h3>TV গার্ড ও শর্টকাট</h3>
                <div class="quickGrid">
                  <button class="qpill" onclick="cmd('openAccessibility')">♿ Accessibility</button>
                  <button class="qpill" onclick="cmd('openOverlay')">📱 Overlay অনুমতি</button>
                </div>
                <button class="rbtn" style="width:100%;margin-top:8px;border-color:#dc2626;color:#fca5a5" onclick="if(confirm('টিভির অ্যাপ থেকে বের হতে চান?'))cmd('exitApp')">🚪 টিভির অ্যাপ থেকে বের হন</button>
                <div class="note" style="margin-top:6px">Accessibility ON করলে রিমোটের Home চাপলেও অ্যাপ নিজেই ফিরে আসবে।</div>
              </div>
            </div>

            <!-- TAB 2: MEDIA & UPLOAD -->
            <div id="tab-media" class="tab">
              <div class="card">
                <h3>ভিডিও বা ছবি আপলোড</h3>
                <div class="dropZone">
                  <input id="file" type="file" accept="video/mp4,image/jpeg,image/png,.mp4,.jpg,.jpeg,.png" />
                  <button class="primaryBtn" onclick="upload()">আপলোড করুন (.mp4, .jpg, .png)</button>
                </div>
                <div class="progWrap" id="pw"><div class="progBar" id="pb">0%</div></div>
                <div id="status" class="note"></div>
              </div>

              <div class="card">
                <h3>প্লেলিস্ট (${files.size}টি ফাইল)</h3>
                $mediaRows
              </div>
            </div>

            <!-- TAB 3: BRANDING & SETTINGS -->
            <div id="tab-settings" class="tab">
              <div class="card">
                <h3>ট্রানজিশন ও স্লাইডশো</h3>
                <div class="twoCol">
                  <div>
                    <div class="lbl">ট্রানজিশনের ধরন:</div>
                    <select id="transition">
                      <option value="crossfade" ${sel(trans, "crossfade")}>Crossfade (মিশে যাবে)</option>
                      <option value="slide" ${sel(trans, "slide")}>Slide (স্লাইড)</option>
                      <option value="fadezoom" ${sel(trans, "fadezoom")}>Fade + Zoom</option>
                    </select>
                  </div>
                  <div>
                    <div class="lbl">গতি (Speed):</div>
                    <select id="transMs">
                      <option value="500" ${sel(transMs.toString(), "500")}>দ্রুত (0.5s)</option>
                      <option value="800" ${sel(transMs.toString(), "800")}>মাঝারি (0.8s)</option>
                      <option value="1200" ${sel(transMs.toString(), "1200")}>ধীর (1.2s)</option>
                      <option value="1500" ${sel(transMs.toString(), "1500")}>অতি স্মুথ (1.5s)</option>
                    </select>
                  </div>
                </div>
                <div class="lbl">প্রতিটি ছবি কত সেকেন্ড দেখাবে:</div>
                <input id="imgSec" type="number" min="2" max="120" value="$imgSec" />
              </div>

              <div class="card">
                <h3>ক্লায়েন্টের দোকানের নাম ও QR কোড</h3>
                <label class="chk"><input id="qrOn" type="checkbox" ${chk(qrOn)} /> টিভিতে QR কোড দেখান (নিচে-বামে)</label>
                <div class="lbl">দোকানের নাম:</div>
                <input id="shopName" type="text" value="$shopName" placeholder="যেমন: রহমান ইলেকট্রনিক্স" />
                <div class="lbl">QR-এর ধরন:</div>
                <select id="qrType">
                  <option value="whatsapp" ${sel(qrType, "whatsapp")}>WhatsApp নম্বর</option>
                  <option value="facebook" ${sel(qrType, "facebook")}>Facebook পেজ লিংক</option>
                  <option value="phone" ${sel(qrType, "phone")}>ফোন কল নম্বর</option>
                  <option value="link" ${sel(qrType, "link")}>যেকোনো ওয়েবসাইট / মেনু লিংক</option>
                </select>
                <div class="lbl">নম্বর বা লিংক:</div>
                <input id="qrValue" type="text" value="$qrValue" placeholder="যেমন: 017XXXXXXXX বা https://..." />
                <div class="lbl">ছোট ক্যাপশন:</div>
                <input id="qrCaption" type="text" value="$qrCaption" placeholder="স্ক্যান করুন" />
                <div class="lbl">QR কোডের অবস্থান (টিভির কোন কোণায় থাকবে):</div>
                <select id="qrPos" onchange="updateMiniPreview()">
                  <option value="bottom-left" ${sel(qrPos, "bottom-left")}>নিচে-বামে (ডিফল্ট)</option>
                  <option value="bottom-center" ${sel(qrPos, "bottom-center")}>নিচে-মাঝে</option>
                  <option value="bottom-right" ${sel(qrPos, "bottom-right")}>নিচে-ডানে (ব্যাজের ওপরে)</option>
                  <option value="top-left" ${sel(qrPos, "top-left")}>উপরে-বামে</option>
                  <option value="top-center" ${sel(qrPos, "top-center")}>উপরে-মাঝে</option>
                  <option value="top-right" ${sel(qrPos, "top-right")}>উপরে-ডানে</option>
                </select>
                <div class="lbl">লাইভ মিনি টিভি প্রিভিউ (স্লাইডার নাড়ালেই পরিবর্তন দেখবেন):</div>
                <div id="miniTv" style="position:relative;width:100%;aspect-ratio:16/9;background:linear-gradient(135deg,#0f172a,#1e293b);border:1px solid #334155;border-radius:10px;overflow:hidden;margin:6px 0 10px 0">
                  <div style="position:absolute;inset:0;display:flex;align-items:center;justify-content:center;color:#475569;font-size:11px;font-weight:700;letter-spacing:1px">TV PREVIEW 16:9</div>
                  <div id="miniClock" style="position:absolute;top:8px;right:8px;background:rgba(15,23,42,.85);color:#fff;padding:2px 8px;border-radius:99px;font-weight:700">12:30 PM</div>
                  <div id="miniQr" style="position:absolute;background:rgba(255,255,255,.92);padding:3px;border-radius:5px;display:flex;align-items:center;gap:4px">
                    <div id="miniQrBox" style="background:repeating-conic-gradient(#0f172a 0 25%,#fff 0 50%) 0 0/6px 6px;border:1px solid #cbd5e1;border-radius:2px"></div>
                    <div id="miniQrTxt" style="font-size:7px;color:#0f172a;font-weight:700;line-height:1.1;max-width:44px;overflow:hidden;white-space:nowrap">QR</div>
                  </div>
                  <div style="position:absolute;right:6px;bottom:14px;background:#fff;color:#1e3a8a;font-size:6px;font-weight:800;padding:2px 5px;border-radius:99px">HL 01333512963</div>
                  <div style="position:absolute;left:0;right:0;bottom:0;height:10px;background:rgba(15,23,42,.92)"></div>
                </div>
                <div class="lbl">QR সাইজ স্লাইডার: <b id="qrSizeLbl">${qrSizeDp}dp</b></div>
                <input id="qrSizeDp" type="range" min="36" max="120" value="$qrSizeDp" oninput="updateMiniPreview()" onchange="liveSize('qrSizeDp',this.value)" />
                <div class="lbl">সময়ের (Clock) সাইজ স্লাইডার: <b id="clockSizeLbl">${clockSizeSp}sp</b></div>
                <input id="clockSizeSp" type="range" min="12" max="42" value="$clockSizeSp" oninput="updateMiniPreview()" onchange="liveSize('clockSizeSp',this.value)" />
                <label class="chk"><input id="qrShowText" type="checkbox" ${chk(qrShowText)} onchange="updateMiniPreview()" /> QR-এর পাশে নাম ও ক্যাপশন দেখান</label>
              </div>

              <div class="card">
                <h3>স্ক্রলিং টেক্সট (Ticker) ও ডিসপ্লে</h3>
                <label class="chk"><input id="tickerOn" type="checkbox" ${chk(tickerOn)} /> নিচে Ticker বার চালু</label>
                <div class="lbl">স্ক্রলিং লেখা:</div>
                <input id="tickerText" type="text" value="$tickerText" />
                <div class="lbl">Ticker গতি:</div>
                <select id="tickerSpeed">
                  <option value="slow" ${sel(tickerSpeed, "slow")}>ধীর (বাংলা পড়ার জন্য সেরা)</option>
                  <option value="medium" ${sel(tickerSpeed, "medium")}>মাঝারি</option>
                  <option value="fast" ${sel(tickerSpeed, "fast")}>দ্রুত</option>
                </select>
                <label class="chk"><input id="clock" type="checkbox" onchange="updateMiniPreview()" ${chk(clockOn)} /> ওপরে শুধু সময় দেখান</label>
                <label class="chk"><input id="muted" type="checkbox" ${chk(mutedOn)} /> সাউন্ড বন্ধ (Mute)</label>
                <button class="blueBtn" style="margin-top:10px" onclick="saveSettings()">সব সেটিংস সেভ করুন</button>
                <div id="smsg" class="note"></div>
              </div>

              <div class="fixedNote">নিচে-ডান কোণার Happy Life ব্র্যান্ডিং ফিক্সড (বন্ধ করা যাবে না)</div>
            </div>
          </div>

          <div class="nav">
            <button class="nbtn active" onclick="openTab('remote',this)">🎛 কন্ট্রোল</button>
            <button class="nbtn" onclick="openTab('media',this)">🎞 মিডিয়া</button>
            <button class="nbtn" onclick="openTab('settings',this)">⚙ ডিজাইন</button>
          </div>

          <script>
            function openTab(name,btn){
              document.querySelectorAll('.tab').forEach(t=>t.classList.remove('show'));
              document.querySelectorAll('.nbtn').forEach(b=>b.classList.remove('active'));
              document.getElementById('tab-'+name).classList.add('show');
              btn.classList.add('active');
            }
            async function refreshStatus(){
              try{
                const r=await fetch('/status');
                if(!r.ok)return;
                const d=await r.json();
                document.getElementById('np').textContent=d.nowPlaying || 'কিছুই চলছে না';
                document.getElementById('ps').textContent=d.paused ? '⏸ থামানো আছে' : '▶ এখন চলছে';
                if(window._lastPvKey!==d.previewKey){
                  window._lastPvKey=d.previewKey;
                  const img=document.getElementById('pvImg');
                  if(d.previewKey){img.src='/preview?k='+encodeURIComponent(d.previewKey)+'&t='+Date.now();}
                  else{img.style.display='none';}
                }
              }catch(e){}
            }
            setInterval(refreshStatus,2500);
            refreshStatus();

            async function cmd(c){
              await fetch('/control?cmd='+encodeURIComponent(c),{method:'POST'});
              setTimeout(refreshStatus,300);
            }
            async function setVol(v){
              await fetch('/control?cmd=vol&val='+encodeURIComponent(v),{method:'POST'});
            }
            async function quickToggle(key,el){
              const next=!el.classList.contains('on');
              el.classList.toggle('on',next);
              const cb=document.getElementById(key);
              if(cb)cb.checked=next;
              await fetch('/quick?key='+key+'&val='+(next?'1':'0'),{method:'POST'});
            }
            function upload(){
              const input=document.getElementById('file'),st=document.getElementById('status'),pw=document.getElementById('pw'),pb=document.getElementById('pb');
              if(!input.files.length){st.textContent='আগে একটি .mp4, .jpg বা .png ফাইল সিলেক্ট করুন।';return;}
              const file=input.files[0];
              pw.style.display='block';pb.style.width='0%';pb.textContent='0%';
              st.textContent='আপলোড হচ্ছে: '+file.name;
              const xhr=new XMLHttpRequest();
              xhr.open('POST','/upload?name='+encodeURIComponent(file.name),true);
              xhr.upload.onprogress=e=>{if(e.lengthComputable){const p=Math.round((e.loaded/e.total)*100);pb.style.width=p+'%';pb.textContent=p+'%';}};
              xhr.onload=()=>{if(xhr.status===200){pb.style.width='100%';pb.textContent='100%';st.textContent='সফল! টিভিতে আপডেট হয়ে গেছে।';setTimeout(()=>location.reload(),700);}else{st.textContent='আপলোড ব্যর্থ: '+xhr.responseText;}};
              xhr.onerror=()=>{st.textContent='নেটওয়ার্ক এরর!';};
              xhr.send(file);
            }
            async function delItem(enc){if(!confirm('এই ফাইলটি ডিলিট করবেন?'))return;await fetch('/delete?name='+enc,{method:'POST'});location.reload();}
            async function mv(enc,dir){await fetch('/move?name='+enc+'&dir='+dir,{method:'POST'});location.reload();}
            async function saveSettings(){
              const body='muted='+(document.getElementById('muted').checked?'1':'0')
                +'&clock='+(document.getElementById('clock').checked?'1':'0')
                +'&tickerOn='+(document.getElementById('tickerOn').checked?'1':'0')
                +'&tickerText='+encodeURIComponent(document.getElementById('tickerText').value)
                +'&imgSec='+encodeURIComponent(document.getElementById('imgSec').value)
                +'&transition='+encodeURIComponent(document.getElementById('transition').value)
                +'&transMs='+encodeURIComponent(document.getElementById('transMs').value)
                +'&qrOn='+(document.getElementById('qrOn').checked?'1':'0')
                +'&shopName='+encodeURIComponent(document.getElementById('shopName').value)
                +'&qrType='+encodeURIComponent(document.getElementById('qrType').value)
                +'&qrValue='+encodeURIComponent(document.getElementById('qrValue').value)
                +'&qrCaption='+encodeURIComponent(document.getElementById('qrCaption').value)
                +'&tickerSpeed='+encodeURIComponent(document.getElementById('tickerSpeed').value)
                +'&qrPos='+encodeURIComponent(document.getElementById('qrPos').value)
                +'&qrSizeDp='+encodeURIComponent(document.getElementById('qrSizeDp').value)
                +'&clockSizeSp='+encodeURIComponent(document.getElementById('clockSizeSp').value)
                +'&qrShowText='+(document.getElementById('qrShowText').checked?'1':'0');
              const r=await fetch('/settings',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body});
              document.getElementById('smsg').textContent=r.ok?'সেভ হয়েছে! টিভিতে সাথে সাথে আপডেট হয়েছে।':'সেভ ব্যর্থ!';
              ['clock','tickerOn','qrOn','muted'].forEach(k=>{
                const b=document.getElementById('q-'+k),cb=document.getElementById(k);
                if(b&&cb)b.classList.toggle('on',cb.checked);
              });
            }
            async function logout(){await fetch('/logout',{method:'POST'});location.reload();}
          </script>
        </body>
        </html>
        """.trimIndent()
    }

    private fun sendHtml(out: BufferedOutputStream, code: Int, reason: String, html: String) =
        sendRaw(out, code, reason, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))

    private fun sendText(out: BufferedOutputStream, code: Int, reason: String, text: String) =
        sendRaw(out, code, reason, "text/plain; charset=utf-8", text.toByteArray(Charsets.UTF_8))

    private fun sendRaw(out: BufferedOutputStream, code: Int, reason: String, type: String, bytes: ByteArray, extraHeaders: String = "") {
        out.write("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\n${extraHeaders}Connection: close\r\n\r\n".toByteArray())
        out.write(bytes)
        out.flush()
    }
}
