package com.cleantv.signage

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.concurrent.thread

class LocalUploadServer(
    private val context: Context,
    private val port: Int = 8080,
    private val onStateChanged: () -> Unit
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

            if (method == "POST" && path == "/login") {
                val len = headers["content-length"]?.toIntOrNull() ?: 0
                val body = readBody(input, len)
                val pin = parseQuery(body)["pin"].orEmpty().trim()
                if (pin == SignagePrefs.DEFAULT_PIN) {
                    val html = "OK"
                    sendRaw(output, 200, "OK", "text/plain; charset=utf-8", html.toByteArray(), "Set-Cookie: hld_pin=${SignagePrefs.DEFAULT_PIN}; Path=/; Max-Age=86400
")
                } else {
                    sendText(output, 401, "Unauthorized", "Wrong PIN")
                }
                return
            }

            if (method == "GET" && path == "/") {
                if (!authed) {
                    sendHtml(output, 200, "OK", buildLoginPage())
                } else {
                    sendHtml(output, 200, "OK", buildDashboardPage())
                }
                return
            }

            if (!authed) {
                sendText(output, 401, "Unauthorized", "Login required")
                return
            }

            when {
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
                    val dest = File(SignagePrefs.adsDir(context), safe)
                    saveStream(input, dest, len)
                    // Ensure it is included in playlist order
                    SignagePrefs.getOrderedMediaFiles(context)
                    mainHandler.post(onStateChanged)
                    sendText(output, 200, "OK", "Uploaded: $safe")
                }
                method == "POST" && path == "/delete" -> {
                    val safe = sanitizeFileName(params["name"].orEmpty())
                    val f = File(SignagePrefs.adsDir(context), safe)
                    if (f.exists() && f.isFile) f.delete()
                    SignagePrefs.getOrderedMediaFiles(context)
                    mainHandler.post(onStateChanged)
                    sendText(output, 200, "OK", "Deleted")
                }
                method == "POST" && path == "/move" -> {
                    val safe = sanitizeFileName(params["name"].orEmpty())
                    val dir = params["dir"].orEmpty()
                    SignagePrefs.moveItem(context, safe, if (dir == "up") -1 else 1)
                    mainHandler.post(onStateChanged)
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
                    mainHandler.post(onStateChanged)
                    sendText(output, 200, "OK", "Saved")
                }
                method == "POST" && path == "/logout" -> {
                    sendRaw(output, 200, "OK", "text/plain; charset=utf-8", "OK".toByteArray(), "Set-Cookie: hld_pin=; Path=/; Max-Age=0
")
                }
                else -> sendText(output, 404, "Not Found", "Not found")
            }
        }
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
            if (b == '
'.code) return sb.toString().trimEnd('')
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
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace(""", "&quot;")

    private fun buildLoginPage(): String = """
        <!DOCTYPE html>
        <html lang="bn">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width,initial-scale=1">
          <title>Happy Life Digital — Login</title>
          <style>
            body{font-family:system-ui,sans-serif;background:#0b1220;color:#f8fafc;margin:0;padding:24px;display:flex;align-items:center;min-height:90vh}
            .card{width:100%;max-width:360px;margin:auto;background:#111c32;border:1px solid #1e3a8a;border-radius:18px;padding:24px;text-align:center}
            h2{margin:0 0 6px;color:#fff}
            .sub{color:#94a3b8;font-size:13px;margin-bottom:18px}
            input{width:100%;box-sizing:border-box;padding:14px;font-size:20px;text-align:center;letter-spacing:6px;border-radius:12px;border:1px solid #334155;background:#0f172a;color:#fff}
            button{width:100%;margin-top:14px;padding:13px;border:0;border-radius:12px;background:#dc2626;color:#fff;font-size:16px;font-weight:700;cursor:pointer}
            #msg{margin-top:12px;color:#f87171;font-size:14px}
          </style>
        </head>
        <body>
          <div class="card">
            <h2>Happy Life Digital</h2>
            <div class="sub">আপনার ডিজিটাল যাত্রার বিশ্বস্ত সঙ্গী · 01333512963</div>
            <input id="pin" type="password" inputmode="numeric" maxlength="6" placeholder="PIN দিন" />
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
          </script>
        </body>
        </html>
    """.trimIndent()

    private fun buildDashboardPage(): String {
        val files = SignagePrefs.getOrderedMediaFiles(context)
        val mutedChecked = if (SignagePrefs.isMuted(context)) "checked" else ""
        val clockChecked = if (SignagePrefs.isClockEnabled(context)) "checked" else ""
        val tickerChecked = if (SignagePrefs.isTickerEnabled(context)) "checked" else ""
        val tickerText = escapeHtml(SignagePrefs.getTickerText(context))
        val imgSec = SignagePrefs.getImageSeconds(context)
        val freeText = freeSpaceText()

        val rows = if (files.isEmpty()) {
            "<p style='color:#94a3b8'>এখনো কোনো ভিডিও বা ছবি নেই।</p>"
        } else {
            files.mapIndexed { idx, f ->
                val sizeMb = String.format("%.1f MB", f.length() / 1048576.0)
                val enc = URLEncoder.encode(f.name, "UTF-8")
                val badge = if (f.extension.equals("mp4", true)) "🎬" else "🖼️"
                val upDisabled = if (idx == 0) "disabled" else ""
                val downDisabled = if (idx == files.lastIndex) "disabled" else ""
                """
                <div class="row">
                  <div class="name">$badge <b>${escapeHtml(f.name)}</b> <small>($sizeMb)</small></div>
                  <div class="btns">
                    <button class="sm" $upDisabled onclick="mv('$enc','up')">▲</button>
                    <button class="sm" $downDisabled onclick="mv('$enc','down')">▼</button>
                    <button class="sm del" onclick="delItem('$enc')">ডিলিট</button>
                  </div>
                </div>
                """.trimIndent()
            }.joinToString("")
        }

        return """
        <!DOCTYPE html>
        <html lang="bn">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width,initial-scale=1">
          <title>Happy Life Digital</title>
          <style>
            body{font-family:system-ui,sans-serif;background:#0b1220;color:#f8fafc;margin:0;padding:16px}
            .card{max-width:520px;margin:0 auto 14px;background:#111c32;border:1px solid #1e3a8a;border-radius:16px;padding:16px}
            .hdr{display:flex;justify-content:space-between;align-items:center}
            h2{margin:0;font-size:19px}
            .sub{color:#94a3b8;font-size:12px;margin-top:4px}
            .pill{background:#1e3a8a;color:#fff;font-size:12px;padding:4px 10px;border-radius:99px}
            input[type=file]{width:100%;margin:10px 0;color:#cbd5e1}
            button{background:#dc2626;color:#fff;border:0;border-radius:10px;padding:11px 14px;font-weight:700;cursor:pointer}
            .full{width:100%;font-size:15px}
            .progWrap{display:none;background:#0f172a;border-radius:10px;overflow:hidden;margin-top:10px;height:24px;border:1px solid #334155}
            .progBar{height:100%;width:0%;background:#22c55e;color:#052e16;font-weight:700;font-size:12px;line-height:24px;text-align:center}
            .row{display:flex;justify-content:space-between;align-items:center;padding:10px 0;border-bottom:1px solid #1e293b;gap:8px}
            .name{word-break:break-word;font-size:14px}
            .btns{display:flex;gap:6px;flex-shrink:0}
            .sm{padding:6px 10px;font-size:12px;background:#1e293b;color:#fff}
            .sm:disabled{opacity:.35}
            .del{background:#dc2626}
            label{display:flex;align-items:center;gap:8px;margin:10px 0;font-size:14px}
            input[type=text],input[type=number]{width:100%;box-sizing:border-box;padding:10px;border-radius:10px;border:1px solid #334155;background:#0f172a;color:#fff;font-size:14px}
            .note{font-size:12px;color:#38bdf8;margin-top:8px}
            .foot{text-align:center;color:#94a3b8;font-size:12px;margin-top:12px}
          </style>
        </head>
        <body>
          <div class="card">
            <div class="hdr">
              <div>
                <h2>Happy Life Digital</h2>
                <div class="sub">আপনার ডিজিটাল যাত্রার বিশ্বস্ত সঙ্গী · 01333512963</div>
              </div>
              <span class="pill">$freeText</span>
            </div>
          </div>

          <div class="card">
            <h3 style="margin:0 0 6px;font-size:16px">ভিডিও / ছবি আপলোড (.mp4, .jpg, .png)</h3>
            <input id="file" type="file" accept="video/mp4,image/jpeg,image/png,.mp4,.jpg,.jpeg,.png" />
            <button class="full" onclick="upload()">আপলোড করুন</button>
            <div class="progWrap" id="pw"><div class="progBar" id="pb">0%</div></div>
            <div id="status" class="note"></div>
          </div>

          <div class="card">
            <h3 style="margin:0 0 8px;font-size:16px">প্লেলিস্ট (আগে/পরে সাজান)</h3>
            $rows
          </div>

          <div class="card">
            <h3 style="margin:0 0 8px;font-size:16px">কন্ট্রোল ও সেটিংস</h3>
            <label><input id="muted" type="checkbox" $mutedChecked /> সাউন্ড বন্ধ (Mute)</label>
            <label><input id="clock" type="checkbox" $clockChecked /> ওপরে ঘড়ি ও তারিখ দেখান</label>
            <label><input id="tickerOn" type="checkbox" $tickerChecked /> নিচে স্ক্রলিং লেখা (Ticker) চালু</label>
            <div style="margin:8px 0 4px;font-size:13px;color:#cbd5e1">স্ক্রলিং লেখা (বাংলা/ইংরেজি):</div>
            <input id="tickerText" type="text" value="$tickerText" />
            <div style="margin:10px 0 4px;font-size:13px;color:#cbd5e1">প্রতিটি ছবি কত সেকেন্ড দেখাবে:</div>
            <input id="imgSec" type="number" min="2" max="120" value="$imgSec" />
            <button class="full" style="margin-top:12px;background:#1e3a8a" onclick="saveSettings()">সেটিংস সেভ করুন</button>
            <div id="smsg" class="note"></div>
          </div>

          <div class="foot">
            কোণার Happy Life ব্র্যান্ডিং ফিক্সড (এটি বন্ধ করা যায় না) · <a href="#" style="color:#f87171" onclick="logout()">লগআউট</a>
          </div>

          <script>
            function upload(){
              const input=document.getElementById('file');
              const st=document.getElementById('status');
              const pw=document.getElementById('pw');
              const pb=document.getElementById('pb');
              if(!input.files.length){st.textContent='আগে একটি .mp4, .jpg বা .png ফাইল সিলেক্ট করুন।';return;}
              const file=input.files[0];
              pw.style.display='block'; pb.style.width='0%'; pb.textContent='0%';
              st.textContent='আপলোড হচ্ছে: '+file.name;
              const xhr=new XMLHttpRequest();
              xhr.open('POST','/upload?name='+encodeURIComponent(file.name),true);
              xhr.upload.onprogress=e=>{
                if(e.lengthComputable){
                  const pct=Math.round((e.loaded/e.total)*100);
                  pb.style.width=pct+'%'; pb.textContent=pct+'%';
                }
              };
              xhr.onload=()=>{
                if(xhr.status===200){pb.style.width='100%';pb.textContent='100%';st.textContent='সফল! টিভিতে আপডেট হয়ে গেছে।';setTimeout(()=>location.reload(),700);}
                else{st.textContent='আপলোড ব্যর্থ: '+xhr.responseText;}
              };
              xhr.onerror=()=>{st.textContent='নেটওয়ার্ক এরর!';};
              xhr.send(file);
            }
            async function delItem(enc){
              if(!confirm('এই ফাইলটি ডিলিট করবেন?'))return;
              await fetch('/delete?name='+enc,{method:'POST'});
              location.reload();
            }
            async function mv(enc,dir){
              await fetch('/move?name='+enc+'&dir='+dir,{method:'POST'});
              location.reload();
            }
            async function saveSettings(){
              const body='muted='+(document.getElementById('muted').checked?'1':'0')
                +'&clock='+(document.getElementById('clock').checked?'1':'0')
                +'&tickerOn='+(document.getElementById('tickerOn').checked?'1':'0')
                +'&tickerText='+encodeURIComponent(document.getElementById('tickerText').value)
                +'&imgSec='+encodeURIComponent(document.getElementById('imgSec').value);
              const r=await fetch('/settings',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body});
              document.getElementById('smsg').textContent=r.ok?'সেভ হয়েছে! টিভিতে সাথে সাথে আপডেট হয়েছে।':'সেভ ব্যর্থ!';
            }
            async function logout(){
              await fetch('/logout',{method:'POST'});
              location.reload();
            }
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
        out.write("HTTP/1.1 $code $reason
Content-Type: $type
Content-Length: ${bytes.size}
${extraHeaders}Connection: close

".toByteArray())
        out.write(bytes)
        out.flush()
    }
}
