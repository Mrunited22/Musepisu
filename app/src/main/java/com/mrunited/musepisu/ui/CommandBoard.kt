package com.mrunited.musepisu.ui

import android.content.Context
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.mrunited.musepisu.BrowserActivity
import com.mrunited.musepisu.data.CookieVault
import com.mrunited.musepisu.data.NetworkTunnel
import com.mrunited.musepisu.data.TunnelGate
import com.mrunited.musepisu.data.TunnelLock
import com.mrunited.musepisu.model.AccountSlot
import com.mrunited.musepisu.model.AppState
import com.mrunited.musepisu.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Papan Komando Musepisu55.
 *
 * Bukan AI baru: papan ini pengendali akun-akun Muse yang sudah
 * login di slot Musepisu. Cookie WebView Android bersifat global
 * per proses, jadi antrean WAJIB sekuensial satu akun sekali jalan
 * (prepare cookie -> kirim -> tunggu -> snapshot -> akun berikut).
 * Tidak ada klaim paralel.
 *
 * Otomasi DOM bersifat best-effort generik: cari composer, isi
 * teks, klik tombol kirim, tunggu teks jawaban stabil. Tampilan
 * Muse bisa berubah; kegagalan dilaporkan jelas per akun, bukan
 * diam-diam dianggap berhasil.
 */

data class CommandResultItem(
    val slotId: String,
    val label: String,
    var status: String = "Antre",
    var text: String = "",
    var error: String = ""
)

data class CommandRun(
    val id: String = UUID.randomUUID().toString(),
    val timeMs: Long = System.currentTimeMillis(),
    val command: String,
    val items: List<CommandResultItem>
)

object CommandHistoryStore {
    private const val PREF = "musepisu_command"
    private const val KEY = "history_json"

    fun load(context: Context): List<CommandRun> {
        return try {
            val raw = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getString(KEY, "[]") ?: "[]"
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val itemsArr = o.optJSONArray("items") ?: JSONArray()
                val items = (0 until itemsArr.length()).mapNotNull { j ->
                    val it = itemsArr.optJSONObject(j) ?: return@mapNotNull null
                    CommandResultItem(
                        slotId = it.optString("slotId"),
                        label = it.optString("label"),
                        status = it.optString("status", "Selesai"),
                        text = it.optString("text"),
                        error = it.optString("error")
                    )
                }
                CommandRun(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    timeMs = o.optLong("timeMs", 0L),
                    command = o.optString("command"),
                    items = items
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun save(context: Context, runs: List<CommandRun>) {
        try {
            val arr = JSONArray()
            runs.take(20).forEach { run ->
                val itemsArr = JSONArray()
                run.items.forEach { item ->
                    itemsArr.put(JSONObject().apply {
                        put("slotId", item.slotId)
                        put("label", item.label)
                        put("status", item.status)
                        put("text", item.text.take(12000))
                        put("error", item.error)
                    })
                }
                arr.put(JSONObject().apply {
                    put("id", run.id)
                    put("timeMs", run.timeMs)
                    put("command", run.command)
                    put("items", itemsArr)
                })
            }
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putString(KEY, arr.toString()).apply()
        } catch (_: Exception) {}
    }
}

private suspend fun evalJs(webView: WebView, js: String): String =
    suspendCancellableCoroutine { cont ->
        webView.evaluateJavascript(js) { value ->
            if (cont.isActive) cont.resume(value ?: "null")
        }
    }

private fun unquoteJs(value: String): String {
    val v = value.trim()
    if (v == "null" || v.isEmpty()) return ""
    return try {
        JSONObject("{\"v\":$v}").optString("v")
    } catch (_: Exception) {
        v.trim('"')
    }
}

private const val COMPOSER_JS = """
(function(){
  function visible(el){ if(!el) return false; var r=el.getBoundingClientRect(); return r.width>0 && r.height>0; }
  var c=document.querySelector('textarea,[contenteditable="true"],div[role="textbox"]');
  var body=(document.body?document.body.innerText:'').slice(0,3000);
  var login=!visible(c) && /(sign in|log in|masuk dengan|continue with)/i.test(body);
  var limit=/(usage limit|rate limit|quota|try again later|batas penggunaan)/i.test(body);
  return JSON.stringify({ready:visible(c),login:login,limit:limit,url:location.href});
})()
"""

private const val RESPONSE_JS = """
(function(){
  var sels=['[data-message-author-role="assistant"]','[data-role="assistant"]','article','.prose','[class*="markdown"]','main [class*="message"]'];
  var best='';
  for(var s=0;s<sels.length;s++){
    var els=document.querySelectorAll(sels[s]);
    for(var i=els.length-1;i>=0;i--){
      var t=(els[i].innerText||'').trim();
      if(t.length>20){ if(t.length>=best.length) best=t; break; }
    }
  }
  if(!best && document.body){ best=(document.body.innerText||'').trim().slice(-4000); }
  var stop=!!document.querySelector('button[aria-label*="Stop" i],button[title*="Stop" i],button[aria-label*="Berhenti" i]');
  var body=(document.body?document.body.innerText:'').slice(0,3000);
  var limit=/(usage limit|rate limit|quota|try again later|batas penggunaan)/i.test(body);
  return JSON.stringify({text:best.slice(-12000),stop:stop,limit:limit});
})()
"""

private fun sendJs(command: String): String {
    val quoted = JSONObject.quote(command)
    return """
(function(){
  var text=$quoted;
  function visible(el){ if(!el) return false; var r=el.getBoundingClientRect(); return r.width>0 && r.height>0; }
  var c=document.querySelector('textarea,[contenteditable="true"],div[role="textbox"]');
  if(!visible(c)) return 'no-composer';
  c.focus();
  if(c.tagName==='TEXTAREA' || c.tagName==='INPUT'){
    var proto=c.tagName==='TEXTAREA'?window.HTMLTextAreaElement.prototype:window.HTMLInputElement.prototype;
    var setter=Object.getOwnPropertyDescriptor(proto,'value');
    if(setter && setter.set){ setter.set.call(c,text); } else { c.value=text; }
  } else {
    c.textContent=text;
  }
  try{ c.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertText',data:text})); }catch(e){}
  c.dispatchEvent(new Event('input',{bubbles:true}));
  c.dispatchEvent(new Event('change',{bubbles:true}));
  var buttons=Array.prototype.slice.call(document.querySelectorAll('button'));
  var send=null;
  for(var i=0;i<buttons.length;i++){
    var b=buttons[i];
    var label=((b.getAttribute('aria-label')||'')+' '+(b.getAttribute('title')||'')+' '+(b.innerText||'')).toLowerCase();
    if(visible(b) && !b.disabled && /(send|kirim|submit)/.test(label)){ send=b; break; }
  }
  if(!send){
    var form=c.closest?c.closest('form'):null;
    if(form){ var fb=form.querySelector('button[type="submit"],button'); if(visible(fb) && !fb.disabled) send=fb; }
  }
  if(send){ send.click(); return 'clicked'; }
  ['keydown','keypress','keyup'].forEach(function(type){
    c.dispatchEvent(new KeyboardEvent(type,{bubbles:true,key:'Enter',code:'Enter',keyCode:13,which:13}));
  });
  return 'enter';
})()
""".trimIndent()
}

/** Tunggu gerbang kunci (bila ON) terverifikasi. Tidak pernah
 *  mengirim apa pun sebelum negara+timezone non-Indonesia terbukti. */
private suspend fun awaitGate(
    context: Context,
    onStatus: (String) -> Unit,
    timeoutMs: Long = 180_000L
) {
    if (!TunnelLock.isLocked()) return
    val deadline = System.currentTimeMillis() + timeoutMs
    while (TunnelLock.isLocked()) {
        if (TunnelGate.isVerifiedFor(context, NetworkTunnel.load(context))) return
        onStatus("Menunggu kunci luar negeri terverifikasi...")
        val result = TunnelGate.verify(context)
        if (result.error == null &&
            TunnelGate.isVerifiedFor(context, NetworkTunnel.load(context))
        ) return
        if (System.currentTimeMillis() > deadline) {
            throw IllegalStateException(
                "Kunci Luar Negeri belum terverifikasi: " +
                    (result.error ?: TunnelGate.statusText.value)
            )
        }
        delay(3_000L)
    }
}

private suspend fun runCommandOnAccount(
    context: Context,
    vault: CookieVault,
    webView: WebView,
    account: AccountSlot,
    serviceUrl: String,
    command: String,
    onStatus: (String) -> Unit
): String {
    awaitGate(context, onStatus)
    BrowserActivity.cancelPreload()
    onStatus("Menyiapkan akun...")
    vault.prepareWebViewForAccount(account.id, emptyList())
    awaitGate(context, onStatus)

    var pageFinished = false
    webView.webViewClient = object : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?
        ): WebResourceResponse? {
            val url = request?.url?.toString() ?: return null
            if (TunnelLock.isLocked() &&
                (url.startsWith("http://") || url.startsWith("https://")) &&
                !TunnelGate.isVerifiedFor(context, NetworkTunnel.load(context))
            ) {
                return WebResourceResponse(
                    "text/plain", "utf-8", 403, "Tunnel Locked",
                    mapOf("Cache-Control" to "no-store"),
                    ByteArrayInputStream(ByteArray(0))
                )
            }
            return super.shouldInterceptRequest(view, request)
        }

        override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?
        ): Boolean {
            val url = request?.url?.toString() ?: return false
            if (url.startsWith("https://")) return false
            if (url.startsWith("http://")) {
                if (TunnelLock.isLocked()) return true
                view?.loadUrl("https://" + url.removePrefix("http://"))
                return true
            }
            return url.startsWith("about:") || url.startsWith("blob:") ||
                url.startsWith("data:") || TunnelLock.isLocked()
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            pageFinished = true
        }
    }
    webView.webChromeClient = WebChromeClient()
    try {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance()
            .setAcceptThirdPartyCookies(webView, !TunnelLock.isLocked())
    } catch (_: Exception) {}
    webView.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        databaseEnabled = true
        cacheMode = WebSettings.LOAD_DEFAULT
        loadsImagesAutomatically = true
        allowFileAccess = false
        allowContentAccess = true
        javaScriptCanOpenWindowsAutomatically = false
        setSupportMultipleWindows(true)
        mixedContentMode = if (TunnelLock.isLocked())
            WebSettings.MIXED_CONTENT_NEVER_ALLOW
        else WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        userAgentString = BrowserActivity.MOBILE_UA
    }
    try { webView.onResume(); webView.resumeTimers() } catch (_: Exception) {}

    onStatus("Membuka Muse...")
    pageFinished = false
    webView.loadUrl(serviceUrl)

    // Tunggu composer siap (SPA bisa lama sesudah onPageFinished).
    val composerDeadline = System.currentTimeMillis() + 60_000L
    var baseline = ""
    while (true) {
        awaitGate(context, onStatus)
        val raw = unquoteJs(evalJs(webView, COMPOSER_JS))
        val obj = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
        if (obj.optBoolean("login")) {
            throw IllegalStateException("Akun belum login. Buka slot ini dan login dulu.")
        }
        if (obj.optBoolean("limit")) {
            throw IllegalStateException("Akun kena limit. Coba akun lain / tunggu.")
        }
        if (obj.optBoolean("ready")) break
        if (System.currentTimeMillis() > composerDeadline) {
            throw IllegalStateException(
                if (pageFinished) "Kotak perintah Muse tidak ditemukan (tampilan berubah?)"
                else "Halaman Muse tidak selesai dimuat"
            )
        }
        delay(1_500L)
    }
    baseline = try {
        JSONObject(unquoteJs(evalJs(webView, RESPONSE_JS))).optString("text")
    } catch (_: Exception) { "" }

    awaitGate(context, onStatus)
    onStatus("Mengirim perintah...")
    val sent = unquoteJs(evalJs(webView, sendJs(command)))
    if (sent == "no-composer") {
        throw IllegalStateException("Kotak perintah hilang sebelum kirim")
    }

    onStatus("Menunggu jawaban...")
    var deadline = System.currentTimeMillis() + 240_000L
    var lastCandidate = ""
    var stablePolls = 0
    while (true) {
        delay(2_000L)
        if (TunnelLock.isLocked() &&
            !TunnelGate.isVerifiedFor(context, NetworkTunnel.load(context))
        ) {
            // Disconnect di tengah antrean: bekukan, verifikasi ulang,
            // lanjut menunggu. Tidak pernah jatuh ke direct.
            onStatus("Koneksi putus, menyambung ulang...")
            try { webView.onPause() } catch (_: Exception) {}
            awaitGate(context, onStatus)
            try { webView.onResume(); webView.resumeTimers() } catch (_: Exception) {}
            deadline += 60_000L
            onStatus("Menunggu jawaban...")
            continue
        }
        val raw = unquoteJs(evalJs(webView, RESPONSE_JS))
        val obj = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
        if (obj.optBoolean("limit") && obj.optString("text") == baseline) {
            throw IllegalStateException("Akun kena limit sesudah kirim")
        }
        val candidate = obj.optString("text").trim()
        val isNew = candidate.isNotBlank() && candidate != baseline.trim() &&
            !candidate.endsWith(command.trim())
        if (isNew) {
            if (candidate == lastCandidate) stablePolls++ else {
                lastCandidate = candidate
                stablePolls = 0
            }
            if (!obj.optBoolean("stop") && stablePolls >= 3) {
                try {
                    vault.snapshotActiveCookiesToAccount(account.id, listOf(serviceUrl))
                } catch (_: Exception) {}
                return candidate
            }
        }
        if (System.currentTimeMillis() > deadline) {
            if (lastCandidate.isNotBlank()) {
                try {
                    vault.snapshotActiveCookiesToAccount(account.id, listOf(serviceUrl))
                } catch (_: Exception) {}
                return lastCandidate
            }
            throw IllegalStateException("Jawaban tidak terdeteksi (timeout). Buka slot untuk cek manual.")
        }
    }
}

@Composable
fun CommandBoardScreen(
    vault: CookieVault,
    appState: AppState,
    onStateChange: (AppState) -> Unit,
    onOpenAccount: (AccountSlot) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val museService = appState.services.firstOrNull { it.id == "museai" }
        ?: appState.services.firstOrNull()
    val accounts = appState.accounts.filter { it.serviceId == museService?.id }
    var command by remember { mutableStateOf("") }
    var selected by remember {
        mutableStateOf(
            appState.commandSelectedIds.filter { id -> accounts.any { it.id == id } }
                .ifEmpty { accounts.take(3).map { it.id } }.toSet()
        )
    }
    var mainSlotId by remember {
        mutableStateOf(
            appState.commandMainSlotId?.takeIf { id -> accounts.any { it.id == id } }
                ?: accounts.firstOrNull()?.id
        )
    }
    var roles by remember { mutableStateOf(appState.commandRoles) }
    var history by remember { mutableStateOf(CommandHistoryStore.load(context)) }
    var currentRun by remember { mutableStateOf<CommandRun?>(null) }
    var running by remember { mutableStateOf(false) }
    var queueJob by remember { mutableStateOf<Job?>(null) }
    var expandedResult by remember { mutableStateOf<String?>(null) }
    val lockOn by TunnelLock.switchState

    val hiddenWebView = remember {
        WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            queueJob?.cancel()
            try { hiddenWebView.stopLoading(); hiddenWebView.destroy() } catch (_: Exception) {}
        }
    }

    fun persistSelection() {
        onStateChange(
            appState.copy(
                commandRoles = roles,
                commandMainSlotId = mainSlotId,
                commandSelectedIds = selected.toList()
            )
        )
    }

    fun runQueue(targets: List<AccountSlot>, text: String, isSummary: Boolean = false) {
        val svc = museService ?: return
        if (running || targets.isEmpty() || text.isBlank()) return
        val items = targets.map { CommandResultItem(it.id, it.label) }
        val run = CommandRun(command = text, items = items)
        currentRun = run
        running = true
        queueJob = scope.launch {
            try {
                // Sekuensial satu per satu: cookie WebView global.
                for ((index, account) in targets.withIndex()) {
                    val item = items[index]
                    val role = roles[account.id]?.trim().orEmpty()
                    val fullCommand = if (role.isNotBlank() && !isSummary)
                        "Peranmu: $role\n\n$text" else text
                    try {
                        val answer = runCommandOnAccount(
                            context, vault, hiddenWebView, account, svc.url, fullCommand
                        ) { status ->
                            item.status = status
                            currentRun = run.copy(items = items.toList())
                        }
                        item.status = "Selesai"
                        item.text = answer
                    } catch (e: CancellationException) {
                        item.status = "Dibatalkan"
                        throw e
                    } catch (e: Exception) {
                        item.status = "Gagal"
                        item.error = e.message ?: "Gagal tanpa pesan"
                    }
                    currentRun = run.copy(items = items.toList())
                }
            } catch (_: CancellationException) {
            } finally {
                running = false
                history = listOf(run) + history
                CommandHistoryStore.save(context, history)
                currentRun = run.copy(items = items.toList())
            }
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize().background(PastelGradient),
        color = Color.Transparent
    ) {
        Column(
            modifier = Modifier.fillMaxSize().statusBarsPadding()
                .navigationBarsPadding().padding(horizontal = 16.dp)
        ) {
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "Kembali", tint = AccentBlue)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text("Papan Komando", color = TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
                    Text(
                        if (lockOn) "Kunci Luar Negeri ON: hanya SSH/proxy/VPN, tanpa direct"
                        else "Mode normal: direct bebas, SSH/proxy manual opsional",
                        color = if (lockOn) Color(0xFF1F9D6B) else TextSecondary,
                        fontSize = 11.sp
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = command,
                onValueChange = { command = it },
                placeholder = { Text("Tulis perintah singkat juga bisa...", color = TextSecondary) },
                minLines = 2,
                maxLines = 5,
                modifier = Modifier.fillMaxWidth(),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = CardWhite,
                    unfocusedContainerColor = CardWhite,
                    focusedTextColor = TextPrimary,
                    unfocusedTextColor = TextPrimary
                )
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(
                    "Konten" to "Buatkan konten: ",
                    "Kode" to "Bantu buat kode: ",
                    "Rangkum" to "Rangkum ini: ",
                    "Ide" to "Kasih ide: "
                ).forEach { (label, prefix) ->
                    Box(
                        modifier = Modifier.clip(RoundedCornerShape(10.dp))
                            .background(CardWhite).border(1.dp, BorderSoft, RoundedCornerShape(10.dp))
                            .clickable { if (!command.startsWith(prefix)) command = prefix + command }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(label, color = AccentBlue, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        persistSelection()
                        runQueue(accounts.filter { it.id in selected }, command.trim())
                    },
                    enabled = !running && command.isNotBlank() && selected.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(if (running) "Antrean jalan..." else "Kirim ke ${selected.size} Akun")
                }
                if (running) {
                    OutlinedButton(
                        onClick = { queueJob?.cancel() },
                        shape = RoundedCornerShape(12.dp)
                    ) { Text("Batal", color = TextPrimary) }
                }
            }
            Text(
                "Akun jalan satu per satu (cookie WebView bersama), bukan paralel.",
                color = TextSecondary, fontSize = 11.sp
            )
            Spacer(Modifier.height(8.dp))

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
                modifier = Modifier.weight(1f)
            ) {
                item {
                    Text("Akun yang ikut", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                }
                items(accounts, key = { it.id }) { account ->
                    Column(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                            .background(CardWhite).border(1.dp, BorderSoft, RoundedCornerShape(14.dp))
                            .padding(10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = account.id in selected,
                                onCheckedChange = { on ->
                                    selected = if (on) selected + account.id else selected - account.id
                                }
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(account.label, color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                Text(
                                    if (account.cookies.isEmpty()) "Belum ada sesi tersimpan"
                                    else "Sesi tersimpan",
                                    color = TextSecondary, fontSize = 11.sp
                                )
                            }
                            TextButton(onClick = {
                                mainSlotId = account.id
                                persistSelection()
                            }) {
                                Text(
                                    if (mainSlotId == account.id) "★ Utama" else "Jadikan Utama",
                                    color = AccentBlue, fontSize = 11.sp
                                )
                            }
                        }
                        OutlinedTextField(
                            value = roles[account.id] ?: "",
                            onValueChange = { value ->
                                roles = roles + (account.id to value)
                            },
                            placeholder = { Text("Peran, mis. buat caption", color = TextSecondary, fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = CardWhite,
                                unfocusedContainerColor = CardWhite,
                                focusedTextColor = TextPrimary,
                                unfocusedTextColor = TextPrimary
                            )
                        )
                    }
                }

                currentRun?.let { run ->
                    item {
                        Spacer(Modifier.height(4.dp))
                        Text("Hasil", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text(run.command, color = TextSecondary, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    items(run.items, key = { run.id + it.slotId }) { item ->
                        Column(
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                                .background(CardWhite).border(1.dp, BorderSoft, RoundedCornerShape(14.dp))
                                .padding(10.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    when {
                                        item.status == "Selesai" -> "✓"
                                        item.status == "Gagal" -> "✕"
                                        else -> "⏳"
                                    },
                                    fontSize = 14.sp
                                )
                                Spacer(Modifier.width(6.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(item.label, color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                    Text(item.status, color = TextSecondary, fontSize = 11.sp)
                                }
                            }
                            if (item.error.isNotBlank()) {
                                Text(item.error, color = Color(0xFFB3261E), fontSize = 12.sp)
                            }
                            if (item.text.isNotBlank()) {
                                val expanded = expandedResult == run.id + item.slotId
                                Text(
                                    item.text,
                                    color = TextPrimary, fontSize = 12.sp,
                                    maxLines = if (expanded) Int.MAX_VALUE else 4,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row {
                                    TextButton(onClick = {
                                        expandedResult = if (expanded) null else run.id + item.slotId
                                    }) { Text(if (expanded) "Tutup" else "Lihat", color = AccentBlue) }
                                    TextButton(onClick = {
                                        clipboard.setText(AnnotatedString(item.text))
                                        Toast.makeText(context, "Hasil disalin", Toast.LENGTH_SHORT).show()
                                    }) { Text("Salin", color = AccentBlue) }
                                    TextButton(onClick = {
                                        accounts.find { it.id == item.slotId }?.let(onOpenAccount)
                                    }) { Text("Buka Slot", color = AccentBlue) }
                                }
                            }
                        }
                    }
                    item {
                        val done = run.items.filter { it.text.isNotBlank() }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    val all = done.joinToString("\n\n") { "${it.label}:\n${it.text}" }
                                    clipboard.setText(AnnotatedString(all))
                                    Toast.makeText(context, "Semua hasil disalin", Toast.LENGTH_SHORT).show()
                                },
                                enabled = done.isNotEmpty(),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f)
                            ) { Text("Salin Semua", color = TextPrimary) }
                            Button(
                                onClick = {
                                    val main = accounts.find { it.id == mainSlotId }
                                    if (main != null && done.isNotEmpty()) {
                                        val prompt = buildString {
                                            append("Rangkum hasil berikut jadi satu versi terbaik. ")
                                            append("Perintah awal: ${run.command}\n\n")
                                            done.forEach { append("${it.label}:\n${it.text}\n\n") }
                                        }
                                        runQueue(listOf(main), prompt, isSummary = true)
                                    }
                                },
                                enabled = !running && done.isNotEmpty() && mainSlotId != null,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f)
                            ) { Text("Rangkum Semua") }
                        }
                    }
                }

                if (history.isNotEmpty()) {
                    item {
                        Spacer(Modifier.height(4.dp))
                        Text("Riwayat", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    }
                    items(history.take(10), key = { it.id }) { run ->
                        Column(
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                                .background(CardWhite).border(1.dp, BorderSoft, RoundedCornerShape(14.dp))
                                .clickable { currentRun = run }
                                .padding(10.dp)
                        ) {
                            Text(
                                SimpleDateFormat("dd MMM HH:mm", Locale("id", "ID"))
                                    .format(Date(run.timeMs)),
                                color = TextSecondary, fontSize = 11.sp
                            )
                            Text(run.command, color = TextPrimary, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(
                                run.items.joinToString(" • ") { "${it.label}: ${it.status}" },
                                color = TextSecondary, fontSize = 11.sp,
                                maxLines = 2, overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
            // WebView kerja antrean: menempel 1dp supaya JS/timer hidup,
            // hasil dibaca ke kartu di atas, bukan ditonton langsung.
            AndroidView(
                factory = { hiddenWebView },
                modifier = Modifier.fillMaxWidth().height(1.dp).alpha(0f)
            )
        }
    }
}
