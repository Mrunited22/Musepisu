package com.mrunited.musepisu

import android.annotation.SuppressLint
import android.app.Dialog
import android.app.DownloadManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import java.io.ByteArrayInputStream
import android.os.Build
import android.os.Bundle
import android.content.ContentValues
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import java.io.File
import java.io.FileOutputStream
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.*
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.mrunited.musepisu.data.CookieVault
import com.mrunited.musepisu.data.NetworkTunnel
import com.mrunited.musepisu.data.TunnelMode
import com.mrunited.musepisu.ui.theme.*
import kotlinx.coroutines.*
import kotlin.math.roundToInt

class BrowserActivity : ComponentActivity() {

    companion object {
        const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        // v1.4: WebRTC bisa membocorkan IP asli di luar tunnel/proxy WebView,
        // jadi dimatikan untuk SEMUA layanan, bukan cuma Muse.
        // Pool WebView akun terakhir: buka ulang akun yang sama = halaman
        // langsung tampil tanpa membuat WebView & memuat ulang dari nol.
        @Volatile var pooledWebView: WebView? = null
        @Volatile var pooledSlotId: String = ""

        const val WEBRTC_OFF_JS =
            "(function(){try{window.RTCPeerConnection=undefined;" +
            "window.webkitRTCPeerConnection=undefined;" +
            "window.mozRTCPeerConnection=undefined;}catch(e){}})();"
    }

    private lateinit var vault: CookieVault
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val visitedOrigins = LinkedHashSet<String>()

    private var slotId: String = ""
    private var slotName: String = ""
    private var baseUrl: String = ""
    private var isMuseTarget: Boolean = false
    private var antiIdEnabled: Boolean = false
    private var currentFullscreen: Boolean = false

    private var mainWebView: WebView? = null
    private var splitWebView: WebView? = null
    private var docScriptHandler: ScriptHandler? = null
    private var webrtcScriptHandlers = mutableListOf<ScriptHandler>()
    private var activeShieldJs: String = ""
    private var activeAcceptLang: String = "en-US,en;q=0.9"
    private var isBlockedState: Boolean = false
    // Gate anti-bocor: true hanya setelah IP terverifikasi non-Indonesia
    // untuk tunnel saat ini. Selama false, semua request http/https
    // diblokir di shouldInterceptRequest (fail-closed).
    @Volatile private var gateVerified: Boolean = false
    @Volatile private var resumedFromPool: Boolean = false
    private var requireSystemVpnLock: Boolean = false
    private var vpnDropCallback: ConnectivityManager.NetworkCallback? = null
    private var onBlockCallback: ((String) -> Unit)? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        var results: Array<Uri>? = null
        if (result.resultCode == RESULT_OK && result.data != null) {
            val data = result.data!!
            if (data.clipData != null) {
                val count = data.clipData!!.itemCount
                results = Array(count) { i -> data.clipData!!.getItemAt(i).uri }
            } else if (data.data != null) {
                results = arrayOf(data.data!!)
            }
        }
        callback.onReceiveValue(results)
        filePathCallback = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)

        vault = CookieVault(this)
        slotId = intent.getStringExtra("slot_id") ?: ""
        slotName = intent.getStringExtra("slot_name") ?: "Musepisu Browser"
        baseUrl = intent.getStringExtra("service_url") ?: "https://www.google.com"
        isMuseTarget = baseUrl.contains("muse.ai", ignoreCase = true) || baseUrl.contains("meta.ai", ignoreCase = true)
        // v1.3: gate anti-Indonesia SELALU aktif untuk Muse, tidak bisa
        // dimatikan lewat pengaturan. Fail-closed adalah bawaan.
        antiIdEnabled = isMuseTarget
        visitedOrigins.add(vault.normalizeOrigin(baseUrl))

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = mainWebView
                if (!isBlockedState && wv != null && wv.canGoBack()) {
                    wv.goBack()
                } else {
                    saveCookiesAndClose()
                }
            }
        })

        setContent {
            OnepisuTheme {
                var isDesktop by remember { mutableStateOf(baseUrl.contains("whatsapp.com")) }
                var isSplit by remember { mutableStateOf(false) }
                var isFullscreen by remember { mutableStateOf(false) }
                var progress by remember { mutableIntStateOf(0) }
                var currentTitle by remember { mutableStateOf(slotName) }
                var pillOffsetX by remember { mutableFloatStateOf(0f) }
                var pillOffsetY by remember { mutableFloatStateOf(0f) }

                var isCheckingGate by remember { mutableStateOf(antiIdEnabled) }
                var blockReason by remember { mutableStateOf<String?>(null) }
                var activeCountryLabel by remember { mutableStateOf("") }
                onBlockCallback = { reason ->
                    isBlockedState = true
                    blockReason = reason
                    mainWebView?.stopLoading()
                    mainWebView?.loadUrl("about:blank")
                }

                fun buildShieldScript(countryCode: String): String {
                    val (tz, offset, lang) = NetworkTunnel.timezoneForCountry(countryCode)
                    activeAcceptLang = "$lang,en;q=0.9"
                    return """
                        (function(){
                          try{
                            var tz='$tz', off=$offset, lang='$lang';
                            Object.defineProperty(navigator,'language',{get:function(){return lang;}});
                            Object.defineProperty(navigator,'languages',{get:function(){return [lang,'en'];}});
                            Date.prototype.getTimezoneOffset=function(){return off;};
                            var OrigDTF=Intl.DateTimeFormat;
                            var Patched=function(loc,opts){
                              var o=Object.assign({},opts||{});
                              if(!o.timeZone) o.timeZone=tz;
                              return new OrigDTF(loc||lang,o);
                            };
                            Patched.prototype=OrigDTF.prototype;
                            Patched.supportedLocalesOf=OrigDTF.supportedLocalesOf;
                            Intl.DateTimeFormat=Patched;
                            var origRes=OrigDTF.prototype.resolvedOptions;
                            OrigDTF.prototype.resolvedOptions=function(){
                              var r=origRes.call(this);
                              if(r.timeZone && (r.timeZone.indexOf('Makassar')>=0 || r.timeZone.indexOf('Jakarta')>=0 || r.timeZone.indexOf('Jayapura')>=0)){
                                r.timeZone=tz;
                              }
                              return r;
                            };
                            window.RTCPeerConnection=undefined;
                            window.webkitRTCPeerConnection=undefined;
                            window.mozRTCPeerConnection=undefined;
                          }catch(e){}
                        })();
                    """.trimIndent()
                }

                fun verifyAndLoadMuse(reloadOnly: Boolean = false) {
                    val wv = mainWebView ?: return
                    // Jalur cepat: IP non-Indonesia baru saja terverifikasi
                    // untuk tunnel yang sama dan tunnel masih hidup ->
                    // muat SEKARANG, verifikasi ulang di latar belakang.
                    // Kalau verifikasi ulang gagal/Indonesia, halaman
                    // langsung diblokir & dikosongkan.
                    if (antiIdEnabled && !reloadOnly) {
                        val fresh = NetworkTunnel.freshVerifiedIp(this@BrowserActivity)
                        val mode = NetworkTunnel.load(this@BrowserActivity).mode
                        val vpnOk = mode != com.mrunited.musepisu.data.TunnelMode.DIRECT || isSystemVpnActive()
                        if (fresh != null && vpnOk) {
                            gateVerified = true
                            isBlockedState = false
                            blockReason = null
                            isCheckingGate = false
                            activeCountryLabel = "${fresh.flag} ${fresh.countryCode}"
                            activeShieldJs = buildShieldScript(fresh.countryCode)
                            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                                try {
                                    docScriptHandler?.remove()
                                    docScriptHandler = WebViewCompat.addDocumentStartJavaScript(wv, activeShieldJs, setOf("*"))
                                } catch (_: Exception) {}
                            }
                            NetworkTunnel.applyToWebView(this@BrowserActivity) {
                                val alreadyThere = resumedFromPool &&
                                    (wv.url?.contains("muse.ai") == true || wv.url?.contains("meta.ai") == true)
                                if (!alreadyThere) {
                                    wv.loadUrl(baseUrl, mapOf("Accept-Language" to activeAcceptLang))
                                }
                            }
                            uiScope.launch {
                                val st = NetworkTunnel.fetchCurrentIp(this@BrowserActivity, forceFresh = true)
                                if (st.error != null || st.ip.isBlank() ||
                                    st.countryCode.equals("ID", ignoreCase = true)) {
                                    gateVerified = false
                                    onBlockCallback?.invoke("Verifikasi ulang IP gagal / IP Indonesia terdeteksi.\nKoneksi Muse diputus agar IP asli tidak bocor.")
                                }
                            }
                            return
                        }
                    }
                    if (!antiIdEnabled) {
                        NetworkTunnel.applyToWebView(this@BrowserActivity) {
                            if (reloadOnly) wv.reload() else wv.loadUrl(baseUrl)
                        }
                        return
                    }
                    isCheckingGate = true
                    requireSystemVpnLock = false
                    blockReason = null
                    uiScope.launch {
                        NetworkTunnel.applyToWebView(this@BrowserActivity) {
                            uiScope.launch {
                                val st = NetworkTunnel.fetchCurrentIp(this@BrowserActivity)
                                isCheckingGate = false
                                if (st.error != null || st.ip.isBlank()) {
                                    gateVerified = false
                                    isBlockedState = true
                                    blockReason = "Gagal memverifikasi IP (${st.error ?: "offline"}).\nMuse AI diblokir otomatis agar IP asli Indonesia tidak bocor."
                                    wv.stopLoading()
                                    wv.loadUrl("about:blank")
                                } else if (st.countryCode.equals("ID", ignoreCase = true)) {
                                    gateVerified = false
                                    isBlockedState = true
                                    blockReason = "Terdeteksi IP Indonesia (${st.ip})!\nAkses Muse AI diblokir total.\nNyalakan VPN atau SSH luar negeri dulu."
                                    wv.stopLoading()
                                    wv.loadUrl("about:blank")
                                } else {
                                    gateVerified = true
                                    isBlockedState = false
                                    blockReason = null
                                    if (NetworkTunnel.load(this@BrowserActivity).mode == TunnelMode.DIRECT && isSystemVpnActive()) {
                                        requireSystemVpnLock = true
                                        registerVpnWatchdog()
                                    }
                                    activeCountryLabel = "${st.flag} ${st.countryCode}"
                                    activeShieldJs = buildShieldScript(st.countryCode)
                                    if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                                        vpnDropCallback?.let { try { (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it) } catch (_: Exception) {} }
        docScriptHandler?.remove()
        webrtcScriptHandlers.forEach { try { it.remove() } catch (_: Exception) {} }
        webrtcScriptHandlers.clear()
                                        docScriptHandler = WebViewCompat.addDocumentStartJavaScript(wv, activeShieldJs, setOf("*"))
                                    }
                                    val headers = mapOf("Accept-Language" to activeAcceptLang)
                                    if (reloadOnly && !wv.url.isNullOrBlank() && wv.url != "about:blank") {
                                        wv.loadUrl(wv.url!!, headers)
                                    } else {
                                        wv.loadUrl(baseUrl, headers)
                                    }
                                }
                            }
                        }
                    }
                }

                // Watchdog IP tiap 12 detik + penjaga tunnel tiap 1 detik.
                // Tunnel putus = blokir SEKETIKA (bukan menunggu cek IP),
                // lalu otomatis verifikasi & muat ulang saat tunnel balik.
                LaunchedEffect(antiIdEnabled) {
                    if (antiIdEnabled) {
                        var tick = 0
                        while (isActive) {
                            delay(1_000)
                            tick++
                            val mode = NetworkTunnel.load(this@BrowserActivity).mode
                            val tunnelDown =
                                (mode == com.mrunited.musepisu.data.TunnelMode.SSH &&
                                    !com.mrunited.musepisu.data.SshTunnel.isRunning.value) ||
                                (requireSystemVpnLock && !isSystemVpnActive())
                            if (tunnelDown && gateVerified) {
                                gateVerified = false
                                onBlockCallback?.invoke("Tunnel terputus!\nHalaman Muse dibekukan seketika agar IP asli tidak bocor.\nMenyambung ulang otomatis...")
                            }
                            if (blockReason != null && !tunnelDown && !isCheckingGate &&
                                mode == com.mrunited.musepisu.data.TunnelMode.SSH &&
                                com.mrunited.musepisu.data.SshTunnel.isRunning.value) {
                                verifyAndLoadMuse(reloadOnly = false)
                            }
                            if (tick % 12 == 0 && !isCheckingGate && blockReason == null && gateVerified) {
                                val st = NetworkTunnel.fetchCurrentIp(this@BrowserActivity, forceFresh = true)
                                if (st.error != null || st.countryCode.equals("ID", ignoreCase = true)) {
                                    gateVerified = false
                                    onBlockCallback?.invoke("VPN / SSH terputus atau IP kembali ke Indonesia!\nKoneksi Muse AI langsung diputus.")
                                }
                            }
                        }
                    }
                }

                LaunchedEffect(isFullscreen) {
                    currentFullscreen = isFullscreen
                    applySystemBars(isFullscreen)
                }

                val rootMod = if (isFullscreen) {
                    Modifier.fillMaxSize().background(NavyBg).imePadding()
                } else {
                    Modifier.fillMaxSize().background(NavyBg).statusBarsPadding().navigationBarsPadding().imePadding()
                }

                Box(modifier = rootMod) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        if (!isFullscreen) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(NavyCard)
                                    .padding(horizontal = 4.dp, vertical = 4.dp)
                            ) {
                                IconButton(onClick = { saveCookiesAndClose() }) {
                                    Icon(Icons.Default.ArrowBack, contentDescription = "Tutup", tint = GoldAccent)
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    val titleTop = if (activeCountryLabel.isNotBlank()) "$slotName • $activeCountryLabel" else slotName
                                    Text(titleTop, color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(currentTitle, color = TextSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                ToolbarChip("Full", false) { isFullscreen = true }
                                Spacer(Modifier.width(4.dp))
                                ToolbarChip("Split", isSplit) { isSplit = !isSplit }
                                Spacer(Modifier.width(4.dp))
                                ToolbarChip("PC", isDesktop) {
                                    isDesktop = !isDesktop
                                    mainWebView?.let { wv ->
                                        wv.settings.userAgentString = if (isDesktop) DESKTOP_UA else MOBILE_UA
                                        wv.settings.useWideViewPort = true
                                        wv.settings.loadWithOverviewMode = isDesktop
                                        wv.reload()
                                    }
                                    Toast.makeText(this@BrowserActivity, if (isDesktop) "Mode Desktop" else "Mode Mobile", Toast.LENGTH_SHORT).show()
                                }
                                IconButton(onClick = {
                                    if (antiIdEnabled) verifyAndLoadMuse(reloadOnly = true) else mainWebView?.reload()
                                }) {
                                    Icon(Icons.Default.Refresh, contentDescription = "Reload", tint = GoldAccent)
                                }
                                IconButton(onClick = {
                                    if (antiIdEnabled) verifyAndLoadMuse(reloadOnly = false) else mainWebView?.loadUrl(baseUrl)
                                }) {
                                    Icon(Icons.Default.Home, contentDescription = "Home", tint = TextSecondary)
                                }
                            }
                        }

                        if (progress in 1..99 && blockReason == null) {
                            LinearProgressIndicator(
                                progress = { progress / 100f },
                                color = GoldAccent,
                                trackColor = NavyBg,
                                modifier = Modifier.fillMaxWidth().height(2.dp)
                            )
                        }

                        Column(modifier = Modifier.weight(1f).fillMaxWidth()) {
                            AndroidView(
                                factory = { ctx ->
                                    val pooled = pooledWebView
                                    val wv = if (pooled != null && pooledSlotId == slotId) {
                                        pooledWebView = null
                                        pooledSlotId = ""
                                        resumedFromPool = true
                                        (pooled.parent as? ViewGroup)?.removeView(pooled)
                                        pooled.onResume()
                                        pooled
                                    } else {
                                        pooled?.destroy()
                                        pooledWebView = null
                                        pooledSlotId = ""
                                        WebView(ctx.applicationContext).apply {
                                            layoutParams = ViewGroup.LayoutParams(
                                                ViewGroup.LayoutParams.MATCH_PARENT,
                                                ViewGroup.LayoutParams.MATCH_PARENT
                                            )
                                        }
                                    }
                                    wv.also {
                                        mainWebView = it
                                        setupWebView(it, { progress = it }, { if (it.isNotBlank()) currentTitle = it })
                                        verifyAndLoadMuse(reloadOnly = false)
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().weight(if (isSplit) 0.55f else 1f)
                            )

                            if (isSplit) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth().background(NavyCardInner).padding(horizontal = 10.dp, vertical = 2.dp)
                                ) {
                                    Text("Split Google (Berbagi Sesi Cookie)", color = GoldAccent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                    IconButton(onClick = { isSplit = false }, modifier = Modifier.size(26.dp)) {
                                        Icon(Icons.Default.Close, contentDescription = "Tutup Split", tint = TextSecondary, modifier = Modifier.size(16.dp))
                                    }
                                }
                                AndroidView(
                                    factory = { ctx ->
                                        WebView(ctx).apply {
                                            layoutParams = ViewGroup.LayoutParams(
                                                ViewGroup.LayoutParams.MATCH_PARENT,
                                                ViewGroup.LayoutParams.MATCH_PARENT
                                            )
                                        }.also { wv ->
                                            splitWebView = wv
                                            setupWebView(wv, {}, {})
                                            // Split ikut gate yang sama: hanya
                                            // dimuat setelah IP terverifikasi.
                                            if (!antiIdEnabled || gateVerified) {
                                                wv.loadUrl("https://www.google.com")
                                            } else {
                                                Toast.makeText(this@BrowserActivity, "Split menunggu verifikasi IP selesai.", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth().weight(0.45f)
                                )
                            }
                        }
                    }

                    // Overlay Pengecekan / Blokir Anti-Indonesia untuk Muse AI
                    if (isCheckingGate || blockReason != null) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color(0xF20B1120))
                                .padding(24.dp)
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(NavyCard)
                                    .border(1.dp, if (blockReason != null) Color(0xFFEF4444) else GoldAccent, RoundedCornerShape(20.dp))
                                    .padding(22.dp)
                            ) {
                                if (isCheckingGate) {
                                    CircularProgressIndicator(color = GoldAccent)
                                    Text("Memeriksa IP & Negara...", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                    Text("Memastikan Muse AI bebas jejak Indonesia", color = TextSecondary, fontSize = 12.sp)
                                } else {
                                    Text("⛔ Akses Muse AI Diblokir", color = Color(0xFFEF4444), fontWeight = FontWeight.ExtraBold, fontSize = 18.sp)
                                    Text(blockReason ?: "", color = TextPrimary, fontSize = 13.sp, textAlign = TextAlign.Center, lineHeight = 19.sp)
                                    Spacer(Modifier.height(4.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        OutlinedButton(onClick = { saveCookiesAndClose() }) {
                                            Text("Tutup", color = TextSecondary)
                                        }
                                        Button(
                                            onClick = { verifyAndLoadMuse(reloadOnly = false) },
                                            colors = ButtonDefaults.buttonColors(containerColor = GoldAccent, contentColor = Color(0xFF0F172A))
                                        ) {
                                            Text("Cek Ulang IP", fontWeight = FontWeight.Bold)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (isFullscreen && blockReason == null && !isCheckingGate) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 36.dp, end = 12.dp)
                                .offset { IntOffset(pillOffsetX.roundToInt(), pillOffsetY.roundToInt()) }
                                .clip(RoundedCornerShape(20.dp))
                                .background(Color(0xCC0F172A))
                                .border(1.dp, GoldAccent.copy(alpha = 0.75f), RoundedCornerShape(20.dp))
                                .pointerInput(Unit) {
                                    detectDragGestures { change, dragAmount ->
                                        change.consume()
                                        pillOffsetX += dragAmount.x
                                        pillOffsetY += dragAmount.y
                                    }
                                }
                                .clickable { isFullscreen = false }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("Menu ▾", color = GoldAccent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun ToolbarChip(label: String, active: Boolean, onClick: () -> Unit) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(if (active) GoldAccent else NavyCardInner)
                .border(1.dp, if (active) GoldAccent else NavyBorder, RoundedCornerShape(8.dp))
                .clickable { onClick() }
                .padding(horizontal = 7.dp, vertical = 5.dp)
        ) {
            Text(label, color = if (active) Color(0xFF0F172A) else TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(webView: WebView, onProgress: (Int) -> Unit, onTitle: (String) -> Unit) {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        // Cookie pihak ketiga (pelacak antar-situs) mati secara bawaan.
        // WebView tidak mendukung izin per-domain login, jadi pengguna bisa
        // menyalakannya lagi lewat saklar di menu Jaringan jika login gagal.
        cm.setAcceptThirdPartyCookies(
            webView,
            NetworkTunnel.load(this).allowThirdPartyCookies
        )
        // Pasang pemati WebRTC sejak awal dokumen untuk semua layanan.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                webrtcScriptHandlers.add(
                    WebViewCompat.addDocumentStartJavaScript(webView, WEBRTC_OFF_JS, setOf("*"))
                )
            } catch (_: Exception) {}
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            cacheMode = WebSettings.LOAD_DEFAULT
            loadsImagesAutomatically = true
            blockNetworkImage = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
            useWideViewPort = true
            loadWithOverviewMode = false
            mediaPlaybackRequiresUserGesture = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            userAgentString = if (baseUrl.contains("whatsapp.com")) DESKTOP_UA else MOBILE_UA
        }
        webView.addJavascriptInterface(DownloadJsBridge(), "MusepisuDL")

        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (antiIdEnabled && !gateVerified) {
                Toast.makeText(this@BrowserActivity, "Download diblokir: IP belum terverifikasi (anti bocor).", Toast.LENGTH_LONG).show()
                return@setDownloadListener
            }
            val guessedName = URLUtil.guessFileName(url, contentDisposition, mimeType)
            if (url.startsWith("data:")) {
                saveBase64ToDownloads(url, guessedName, mimeType ?: "application/octet-stream")
                return@setDownloadListener
            }
            if (url.startsWith("blob:")) {
                val uJson = org.json.JSONObject.quote(url)
                val fJson = org.json.JSONObject.quote(guessedName)
                val js = "(function(){fetch(" + uJson + ").then(function(r){return r.blob();}).then(function(b){var fr=new FileReader();fr.onloadend=function(){MusepisuDL.saveBase64(fr.result," + fJson + ",b.type||'application/octet-stream');};fr.readAsDataURL(b);}).catch(function(e){MusepisuDL.onError(''+e);});})();"
                webView.evaluateJavascript(js, null)
                return@setDownloadListener
            }
            // v1.4 anti-bocor: DownloadManager Android berjalan DI LUAR
            // proxy/tunnel WebView, jadi IP asli bocor saat mode SSH/Proxy.
            // Di mode tunnel, unduh lewat fetch di dalam halaman (ikut proxy
            // WebView) lalu simpan lewat jembatan JS yang sudah ada.
            // Catatan: fetch lintas-origin bisa ditolak server (CORS); kalau
            // gagal, pengguna diberi tahu, bukan diam-diam jalan direct.
            val net = NetworkTunnel.load(this@BrowserActivity)
            if (net.mode != TunnelMode.DIRECT) {
                if (net.strictLock && net.mode == TunnelMode.SSH &&
                    !com.mrunited.musepisu.data.SshTunnel.isRunning.value
                ) {
                    Toast.makeText(
                        this@BrowserActivity,
                        "Download diblokir: SSH belum terhubung (anti bocor IP). Hubungkan SSH dulu.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setDownloadListener
                }
                if (net.strictLock && net.mode == TunnelMode.PROXY &&
                    (net.proxyHost.isBlank() || net.proxyPort <= 0)
                ) {
                    Toast.makeText(
                        this@BrowserActivity,
                        "Download diblokir: proxy belum diisi (anti bocor IP). Isi proxy dulu di menu Jaringan.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setDownloadListener
                }
                Toast.makeText(
                    this@BrowserActivity,
                    "Mengunduh lewat tunnel (anti bocor IP)...",
                    Toast.LENGTH_SHORT
                ).show()
                val uJson = org.json.JSONObject.quote(url)
                val fJson = org.json.JSONObject.quote(guessedName)
                val js = "(function(){fetch(" + uJson + ",{credentials:'include'})" +
                    ".then(function(r){if(!r.ok)throw new Error('HTTP '+r.status);return r.blob();})" +
                    ".then(function(b){var fr=new FileReader();fr.onloadend=function(){MusepisuDL.saveBase64(fr.result," + fJson + ",b.type||'application/octet-stream');};fr.readAsDataURL(b);})" +
                    ".catch(function(e){MusepisuDL.onError('Download lewat tunnel gagal: '+e+'. Server mungkin menolak (CORS). Ganti mode Direct jika tetap mau unduh.');});})();"
                webView.evaluateJavascript(js, null)
                return@setDownloadListener
            }
            try {
                val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
                val req = DownloadManager.Request(Uri.parse(url)).apply {
                    setMimeType(mimeType)
                    val cookies = CookieManager.getInstance().getCookie(url)
                    if (!cookies.isNullOrBlank()) addRequestHeader("Cookie", cookies)
                    addRequestHeader("User-Agent", userAgent)
                    val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                    setTitle(fileName)
                    setDescription("Mengunduh lewat Musepisu...")
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                }
                dm.enqueue(req)
                Toast.makeText(this@BrowserActivity, "Mengunduh ke folder Download...", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                // Jangan lempar ke browser lain: keluar tunnel = bocor.
                Toast.makeText(this@BrowserActivity, "Download gagal, coba lagi ya.", Toast.LENGTH_SHORT).show()
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val scheme = request?.url?.scheme?.lowercase()
                // Fail-closed: belum terverifikasi / terblokir / VPN mati
                // = tidak ada satu pun request http/https yang keluar.
                if (isBlockedState || (antiIdEnabled && !gateVerified) ||
                    (requireSystemVpnLock && !isSystemVpnActive())) {
                    if (scheme == "http" || scheme == "https") {
                        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    }
                }
                // Cleartext http diblokir total (anti downgrade/mixed).
                if (scheme == "http") {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                return super.shouldInterceptRequest(view, request)
            }
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                if (isBlockedState) return true
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("https://")) {
                    visitedOrigins.add(vault.normalizeOrigin(url))
                    return false
                }
                if (url.startsWith("http://")) {
                    // Naikkan ke https, jangan pernah muat cleartext.
                    view?.loadUrl("https://" + url.removePrefix("http://"))
                    return true
                }
                if (url.startsWith("about:") || url.startsWith("blob:") || url.startsWith("data:")) {
                    return false
                }
                // Skema eksternal (intent:, tel:, mailto:, market:, dll)
                // DIBLOKIR: membuka aplikasi lain = keluar tunnel = bocor.
                Toast.makeText(this@BrowserActivity, "Link eksternal diblokir demi anti-bocor IP.", Toast.LENGTH_SHORT).show()
                return true
            }

            override fun onReceivedHttpAuthRequest(view: WebView?, handler: HttpAuthHandler?, host: String?, realm: String?) {
                val p = NetworkTunnel.load(this@BrowserActivity)
                if (p.mode == TunnelMode.PROXY && p.proxyUser.isNotBlank()) {
                    handler?.proceed(p.proxyUser, p.proxyPass)
                } else {
                    super.onReceivedHttpAuthRequest(view, handler, host, realm)
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    // Cadangan pemati WebRTC untuk semua layanan.
                    view?.evaluateJavascript(WEBRTC_OFF_JS, null)
                    if (antiIdEnabled && activeShieldJs.isNotBlank()) {
                        view?.evaluateJavascript(activeShieldJs, null)
                    }
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!url.isNullOrBlank() && (url.startsWith("http://") || url.startsWith("https://"))) {
                    visitedOrigins.add(vault.normalizeOrigin(url))
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            // Semua izin web ditolak: lokasi, kamera, mikrofon, notifikasi.
            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.deny()
            }
            override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback?) {
                callback?.invoke(origin, false, false)
            }
            override fun onProgressChanged(view: WebView?, newProgress: Int) = onProgress(newProgress)

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank()) onTitle(title)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@BrowserActivity.filePathCallback?.onReceiveValue(null)
                this@BrowserActivity.filePathCallback = filePathCallback
                val intent = try {
                    fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                } catch (_: Exception) {
                    Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                }
                return try {
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    this@BrowserActivity.filePathCallback = null
                    false
                }
            }

            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
                if (isBlockedState) return false
                val popupDialog = Dialog(this@BrowserActivity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
                val popupWebView = WebView(this@BrowserActivity)
                setupWebView(popupWebView, {}, {})
                popupWebView.webChromeClient = object : WebChromeClient() {
                    override fun onCloseWindow(window: WebView?) {
                        popupDialog.dismiss()
                        popupWebView.destroy()
                    }
                }
                popupDialog.setContentView(
                    popupWebView,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
                popupDialog.setOnDismissListener { popupWebView.destroy() }
                popupDialog.show()
                val transport = resultMsg?.obj as? WebView.WebViewTransport
                transport?.webView = popupWebView
                resultMsg?.sendToTarget()
                return true
            }
        }
    }

    private fun isSystemVpnActive(): Boolean {
        return try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        } catch (_: Exception) {
            false
        }
    }

    private fun triggerVpnDropBlock() {
        runOnUiThread {
            if (!isBlockedState) {
                onBlockCallback?.invoke("VPN terputus mendadak!\nKoneksi Muse AI langsung diputus seketika (0 detik) agar IP Indonesia tidak bocor.")
            }
        }
    }

    private fun registerVpnWatchdog() {
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            vpnDropCallback?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (requireSystemVpnLock && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        triggerVpnDropBlock()
                    }
                }
                override fun onLost(network: Network) {
                    if (requireSystemVpnLock && !isSystemVpnActive()) {
                        triggerVpnDropBlock()
                    }
                }
            }
            vpnDropCallback = cb
            cm.registerDefaultNetworkCallback(cb)
        } catch (_: Exception) {}
    }

    inner class DownloadJsBridge {
        @JavascriptInterface
        fun saveBase64(dataUrl: String, fileName: String, mimeType: String) {
            runOnUiThread { saveBase64ToDownloads(dataUrl, fileName, mimeType) }
        }

        @JavascriptInterface
        fun onError(msg: String) {
            runOnUiThread {
                Toast.makeText(this@BrowserActivity, "Gagal unduh blob: $msg", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveBase64ToDownloads(dataUrl: String, rawName: String, mimeType: String) {
        try {
            val b64 = dataUrl.substringAfter("base64,", "")
            if (b64.isBlank()) return
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            var safeName = rawName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "musepisu_file" }
            if (!safeName.contains(".")) {
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) ?: "bin"
                safeName = "$safeName.$ext"
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    Toast.makeText(this, "Tersimpan di Download/$safeName", Toast.LENGTH_SHORT).show()
                }
            } else {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!dir.exists()) dir.mkdirs()
                val outFile = File(dir, safeName)
                FileOutputStream(outFile).use { it.write(bytes) }
                Toast.makeText(this, "Tersimpan di Download/$safeName", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Gagal simpan file: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && currentFullscreen) applySystemBars(true)
    }

    @Suppress("DEPRECATION")
    private fun applySystemBars(fullscreen: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (fullscreen) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
            }
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
            }
        }
    }

    private fun saveCookiesAndClose() {
        uiScope.launch {
            CookieManager.getInstance().flush()
            if (slotId.isNotBlank()) vault.snapshotActiveCookiesToAccount(slotId, visitedOrigins)
            finish()
        }
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
        if (slotId.isNotBlank()) {
            uiScope.launch { vault.snapshotActiveCookiesToAccount(slotId, visitedOrigins) }
        }
    }

    override fun onDestroy() {
        vpnDropCallback?.let { try { (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it) } catch (_: Exception) {} }
        docScriptHandler?.remove()
        // Simpan WebView akun ini untuk dibuka lagi seketika (pool 1).
        val wv = mainWebView
        if (wv != null && !isBlockedState && slotId.isNotBlank()) {
            try {
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.onPause()
                pooledWebView?.destroy()
                pooledWebView = wv
                pooledSlotId = slotId
            } catch (_: Exception) {
                wv.destroy()
            }
        } else {
            wv?.destroy()
        }
        mainWebView = null
        splitWebView?.destroy()
        uiScope.cancel()
        super.onDestroy()
    }
}
