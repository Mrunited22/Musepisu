package com.mrunited.musepisu

import android.annotation.SuppressLint
import android.app.Dialog
import android.app.DownloadManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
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
import com.mrunited.musepisu.data.SshTunnel
import com.mrunited.musepisu.data.TunnelGate
import com.mrunited.musepisu.data.TunnelMode
import com.mrunited.musepisu.model.AccountSlot
import com.mrunited.musepisu.ui.theme.*
import kotlinx.coroutines.*
import kotlin.math.roundToInt

class BrowserActivity : ComponentActivity() {

    companion object {
        const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        // WebRTC dimatikan: tidak memblokir halaman apa pun, hanya
        // mencegah IP asli bocor lewat WebRTC saat SSH menyala.
        const val WEBRTC_OFF_JS =
            "(function(){try{window.RTCPeerConnection=undefined;" +
            "window.webkitRTCPeerConnection=undefined;" +
            "window.mozRTCPeerConnection=undefined;}catch(e){}})();"

        // v1.4 POOL: 4 akun terakhir tetap hidup. Buka ulang = halaman
        // langsung tampil, tanpa reload dari nol (ini cara aplikasi
        // multi-akun lain terasa instan). WebView dibuat dengan
        // applicationContext supaya tidak membocorkan Activity.
        // Penjaga RAM: HP lemah dapat pool lebih kecil, dan pool
        // dikosongkan bertahap saat Android menekan memori
        // (onTrimMemory) supaya tidak bikin aplikasi dibunuh.
        private const val POOL_MAX = 4
        // v1.4.2 Mode Hemat Baterai: pool tinggal 1 (akun sebelumnya),
        // preload/prewarm mati. Yang kita pakai aja yang hidup.
        @Volatile private var batterySaver: Boolean = false

        @Synchronized
        fun setBatterySaver(on: Boolean) {
            batterySaver = on
            if (on) {
                cancelPreload()
                spareWebView?.let { try { it.destroy() } catch (_: Exception) {} }
                spareWebView = null
                while (webViewPool.size > 1) {
                    val eldestKey = webViewPool.keys.first()
                    val eldest = webViewPool.remove(eldestKey)
                    try { eldest?.destroy() } catch (_: Exception) {}
                }
            }
        }

        fun isBatterySaver(): Boolean = batterySaver
        private val webViewPool = LinkedHashMap<String, WebView>(8, 0.75f, true)
        @Volatile private var spareWebView: WebView? = null
        @Volatile private var appCtx: Context? = null
        @Volatile private var browserActiveCount: Int = 0
        @Volatile private var preloadWebView: WebView? = null
        @Volatile private var preloadSlotId: String = ""
        private val bgScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

        private fun effectivePoolMax(): Int {
            if (batterySaver) return 1
            val ctx = appCtx ?: return POOL_MAX
            return try {
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE)
                    as android.app.ActivityManager
                when {
                    am.isLowRamDevice || am.memoryClass <= 128 -> 2
                    am.memoryClass <= 256 -> 3
                    else -> POOL_MAX
                }
            } catch (_: Exception) {
                POOL_MAX
            }
        }

        @Synchronized fun poolTake(slotId: String): WebView? = webViewPool.remove(slotId)
        @Synchronized fun poolContains(slotId: String): Boolean = webViewPool.containsKey(slotId)

        @Synchronized
        fun poolPut(slotId: String, wv: WebView) {
            if (slotId.isBlank()) { try { wv.destroy() } catch (_: Exception) {}; return }
            webViewPool.remove(slotId)?.let { if (it !== wv) try { it.destroy() } catch (_: Exception) {} }
            try { (wv.parent as? ViewGroup)?.removeView(wv) } catch (_: Exception) {}
            try { wv.onPause() } catch (_: Exception) {}
            webViewPool[slotId] = wv
            while (webViewPool.size > effectivePoolMax()) {
                val eldestKey = webViewPool.keys.first()
                val eldest = webViewPool.remove(eldestKey)
                try { eldest?.destroy() } catch (_: Exception) {}
            }
            // Jeda timer halaman pool supaya tidak makan CPU/baterai di
            // latar belakang. pauseTimers bersifat global per proses,
            // jadi hanya saat tidak ada BrowserActivity yang tampil;
            // dibuka lagi (resumeTimers) saat akun dibuka.
            if (browserActiveCount == 0) {
                try { wv.pauseTimers() } catch (_: Exception) {}
            }
        }

        /** Buang satu akun dari pool (reset/hapus slot). */
        @Synchronized
        fun poolEvict(slotId: String) {
            webViewPool.remove(slotId)?.let { try { it.destroy() } catch (_: Exception) {} }
            if (preloadSlotId == slotId) cancelPreload()
        }

        /** Kosongkan pool (pengaturan jaringan berubah / import sync:
         *  halaman lama dimuat lewat jalur lama, jangan ditampilkan). */
        @Synchronized
        fun poolClear() {
            cancelPreload()
            val all = webViewPool.values.toList()
            webViewPool.clear()
            all.forEach { try { it.destroy() } catch (_: Exception) {} }
        }

        /** Tekanan memori dari Android: kosongkan pool bertahap. */
        @Synchronized
        fun trimPool(level: Int) {
            val keep = when {
                level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> 0
                level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> 1
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> 2
                else -> return
            }
            while (webViewPool.size > keep) {
                val eldestKey = webViewPool.keys.first()
                val eldest = webViewPool.remove(eldestKey)
                try { eldest?.destroy() } catch (_: Exception) {}
            }
            if (keep == 0) {
                spareWebView?.let { try { it.destroy() } catch (_: Exception) {} }
                spareWebView = null
                cancelPreload()
            }
        }

        @Synchronized fun takeSpare(): WebView? {
            val s = spareWebView; spareWebView = null; return s
        }

        // Panaskan mesin WebView/Chromium sejak dashboard, supaya buka
        // akun pertama tidak membayar biaya start mesin. WebView
        // cadangan ini dipakai sebagai WebView akun berikutnya.
        fun prewarm(context: Context) {
            try {
                val ctx = context.applicationContext
                appCtx = ctx
                if (batterySaver) return
                if (spareWebView == null) {
                    spareWebView = WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                }
            } catch (_: Exception) {}
        }

        /** Batalkan preload yang belum masuk pool (user membuka akun:
         *  halaman preload tidak boleh balapan cookie dengan akun yang
         *  sedang dibuka). Preload yang sudah di pool tidak disentuh. */
        fun cancelPreload() {
            val wv = preloadWebView
            preloadWebView = null
            preloadSlotId = ""
            if (wv != null) {
                try { wv.stopLoading() } catch (_: Exception) {}
                try { wv.destroy() } catch (_: Exception) {}
            }
        }

        /**
         * Muat akun terakhir dipakai di latar belakang sejak dashboard,
         * supaya klik pertama langsung menampilkan halaman jadi.
         * Aman untuk isolasi cookie karena:
         * - hanya akun AKTIF (terakhir dibuka) yang di-preload, dan
         *   cookie global memang milik akun itu; prepare meng-inject
         *   cookie akun itu sendiri, tidak menyentuh akun lain;
         * - kalau user membuka akun lain di tengah preload, preload
         *   dibatalkan (cancelPreload dari openAccount) dan hasil
         *   preload hanya masuk pool bila akun aktif tidak berubah;
         * - pemanggil (dashboard) hanya memanggil saat jalur jaringan
         *   sudah pasti (direct / SSH terhubung / proxy terisi), dan
         *   pool dikosongkan tiap pengaturan jaringan berubah, jadi
         *   halaman penolakan wilayah tidak nyangkut di pool.
         */
        fun preloadAccount(context: Context, vault: CookieVault, slotId: String, url: String) {
            if (BuildConfig.IS_TUNNEL_ONLY &&
                !TunnelGate.isVerifiedFor(context, NetworkTunnel.load(context))) return
            if (batterySaver || slotId.isBlank() || poolContains(slotId) || preloadSlotId == slotId) return
            val ctx = context.applicationContext
            appCtx = ctx
            bgScope.launch {
                try {
                    if (vault.loadState().activeAccountId != slotId) return@launch
                    vault.prepareWebViewForAccount(slotId, emptyList())
                    if (vault.loadState().activeAccountId != slotId) return@launch
                    if (poolContains(slotId)) return@launch
                    cancelPreload()
                    val wv = (takeSpare() ?: WebView(ctx)).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                    preloadWebView = wv
                    preloadSlotId = slotId
                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(wv, !BuildConfig.IS_TUNNEL_ONLY)
                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        cacheMode = WebSettings.LOAD_DEFAULT
                        loadsImagesAutomatically = true
                        blockNetworkImage = false
                        useWideViewPort = true
                        mixedContentMode = if (BuildConfig.IS_TUNNEL_ONLY)
                            WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        else WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        allowFileAccess = false
                        allowContentAccess = !BuildConfig.IS_TUNNEL_ONLY
                        javaScriptCanOpenWindowsAutomatically = !BuildConfig.IS_TUNNEL_ONLY
                        setSupportMultipleWindows(!BuildConfig.IS_TUNNEL_ONLY)
                        userAgentString = if (url.contains("whatsapp.com")) DESKTOP_UA else MOBILE_UA
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            offscreenPreRaster = true
                        }
                    }
                    wv.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                    fun finishPreload() {
                        if (preloadWebView !== wv) return
                        preloadWebView = null
                        preloadSlotId = ""
                        if (vault.loadState().activeAccountId == slotId) {
                            // Simpan cookie hasil rotasi selama preload,
                            // lalu parkir halaman jadi di pool.
                            bgScope.launch {
                                try { vault.snapshotActiveCookiesToAccount(slotId, listOf(url)) } catch (_: Exception) {}
                            }
                            poolPut(slotId, wv)
                        } else {
                            try { wv.destroy() } catch (_: Exception) {}
                        }
                    }
                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, pageUrl: String?) {
                            super.onPageFinished(view, pageUrl)
                            finishPreload()
                        }
                    }
                    // Halaman SPA kadang lama memicu onPageFinished:
                    // parkir juga setelah 25 detik bila masih berjalan.
                    bgScope.launch {
                        delay(25_000)
                        finishPreload()
                    }
                    wv.loadUrl(url)
                } catch (_: Exception) {
                    cancelPreload()
                }
            }
        }
    }

    private lateinit var vault: CookieVault
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val visitedOrigins = LinkedHashSet<String>()

    // State Compose: ganti tab mengubah nilai ini dan AndroidView
    // di-key ulang, halaman akun tujuan (dari pool) langsung tampil
    // di tempat yang sama tanpa keluar dashboard / loading ulang.
    private var slotId by mutableStateOf("")
    private var slotName by mutableStateOf("")
    private var baseUrl by mutableStateOf("")
    private var currentFullscreen: Boolean = false

    private var mainWebView: WebView? = null
    @Volatile private var resumedFromPool: Boolean = false
    @Volatile private var lastPageSnapshotAt: Long = 0L
    @Volatile private var sawLoginPage: Boolean = false
    private var splitWebView: WebView? = null
    private var resumeTick by mutableIntStateOf(0)
    private var webrtcScriptHandlers = mutableListOf<ScriptHandler>()
    private val exitScriptHandlers = java.util.WeakHashMap<WebView, ScriptHandler>()

    private fun installExitSpoof(webView: WebView) {
        if (!BuildConfig.IS_TUNNEL_ONLY) return
        val js = TunnelGate.exitSpoofJs() ?: return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                exitScriptHandlers.remove(webView)?.remove()
                exitScriptHandlers[webView] =
                    WebViewCompat.addDocumentStartJavaScript(webView, js, setOf("*"))
            } catch (_: Exception) {}
        }
        // Fallback/re-inject for current document and WebViews where
        // document-start is unavailable. Navigation gets a fresh
        // document-start injection; account switch/Split call setup.
        try { webView.evaluateJavascript(js, null) } catch (_: Exception) {}
    }
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    /** Akun yang tampil di bar tab: yang user pin dari dashboard.
     *  Akun yang sedang dibuka selalu ikut tampil (aktif) walau belum
     *  di-pin, supaya user tidak bingung sedang di akun mana. */
    private fun loadTabAccounts(): List<AccountSlot> {
        val state = vault.loadState()
        val pinned = state.accounts.filter { it.isTabPinned }
        val current = state.accounts.find { it.id == slotId }
        return if (current != null && pinned.none { it.id == current.id }) pinned + current else pinned
    }

    private fun tabLabel(label: String): String =
        if (label.startsWith("Akun Muse ")) "Muse " + label.removePrefix("Akun Muse ") else label

    /** Label lingkaran tab floating: angka akun ("Akun Muse 2" -> "2"),
     *  atau inisial nama slot user (maks 2 huruf). */
    private fun tabCircleLabel(label: String): String {
        val num = label.removePrefix("Akun Muse ").trim()
        if (label.startsWith("Akun Muse ") && num.isNotEmpty() && num.all { it.isDigit() }) return num
        val words = label.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return "M"
        if (words.size == 1) return words[0].take(2).uppercase()
        return (words[0].take(1) + words[1].take(1)).uppercase()
    }

    private fun isLoginUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val u = url.lowercase()
        return u.contains("accounts.google.com") ||
            u.contains("/login") || u.contains("signin") ||
            u.contains("/oauth") || u.contains("/auth/") ||
            u.contains("checkpoint")
    }

    /** Snapshot cookie di latar belakang (terkunci di CookieVault,
     *  aman dari balapan ganti akun), ter-debounce 5 detik. Dipakai
     *  setelah halaman selesai muat dan saat aplikasi dijeda, supaya
     *  login yang baru selesai langsung tersimpan walau aplikasi
     *  kemudian dimatikan. Tidak pernah memblokir UI. */
    private fun snapshotCookiesSoon(force: Boolean = false) {
        if (slotId.isBlank()) return
        val now = System.currentTimeMillis()
        if (!force && now - lastPageSnapshotAt < 5_000L) return
        lastPageSnapshotAt = now
        val originsCopy = LinkedHashSet(visitedOrigins)
        val v = vault
        val id = slotId
        bgScope.launch {
            try { v.snapshotActiveCookiesToAccount(id, originsCopy) } catch (_: Exception) {}
        }
    }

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

    override fun attachBaseContext(newBase: Context) {
        if (BuildConfig.IS_TUNNEL_ONLY) {
            val config = android.content.res.Configuration(newBase.resources.configuration)
            config.setLocale(java.util.Locale.US)
            super.attachBaseContext(newBase.createConfigurationContext(config))
        } else {
            super.attachBaseContext(newBase)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        browserActiveCount++
        appCtx = applicationContext
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(
                android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT
            ),
            navigationBarStyle = SystemBarStyle.light(
                android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT
            )
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)

        vault = CookieVault(this)
        slotId = intent.getStringExtra("slot_id") ?: ""
        slotName = intent.getStringExtra("slot_name") ?: "Musepisu Browser"
        baseUrl = intent.getStringExtra("service_url") ?: "https://muse.ai"
        visitedOrigins.add(vault.normalizeOrigin(baseUrl))

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = mainWebView
                if (wv != null && wv.canGoBack()) {
                    // Jangan pernah mendarat lagi di halaman login lama:
                    // riwayat WebView sesudah login berisi halaman
                    // login/redirect, tombol back HP dulu membawa user
                    // ke sana sehingga terasa "login ulang terus".
                    val list = try { wv.copyBackForwardList() } catch (_: Exception) { null }
                    val prevUrl = if (list != null && list.currentIndex > 0) {
                        list.getItemAtIndex(list.currentIndex - 1)?.url
                    } else null
                    if (isLoginUrl(prevUrl)) {
                        saveCookiesAndClose()
                    } else {
                        wv.goBack()
                    }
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
                val sshRunning by SshTunnel.isRunning

                var gateOpen by remember { mutableStateOf(!BuildConfig.IS_TUNNEL_ONLY) }
                var gateMessage by remember { mutableStateOf(TunnelGate.statusText.value) }
                var gateChecking by remember { mutableStateOf(false) }
                var splitWasOpenBeforeLock by remember { mutableStateOf(false) }

                fun lockPages(reason: String) {
                    if (!BuildConfig.IS_TUNNEL_ONLY) return
                    if (isSplit) splitWasOpenBeforeLock = true
                    gateOpen = false
                    gateMessage = reason
                    // Halaman aktif + Split dihentikan, dijeda, lalu
                    // dikosongkan. Pool/preload dihancurkan supaya
                    // tidak ada fetch latar belakang yang nyasar.
                    listOf(mainWebView, splitWebView).forEach { wv ->
                        try { wv?.stopLoading() } catch (_: Exception) {}
                        try { wv?.onPause() } catch (_: Exception) {}
                        try { wv?.loadUrl("about:blank") } catch (_: Exception) {}
                    }
                    try { splitWebView?.destroy() } catch (_: Exception) {}
                    splitWebView = null
                    isSplit = false
                    poolClear()
                    // Override tetap menunjuk proxy mati/tunnel, tidak
                    // pernah dibersihkan ke direct.
                    NetworkTunnel.applyToWebView(this@BrowserActivity) {}
                }

                fun verifyAndUnlock() {
                    if (!BuildConfig.IS_TUNNEL_ONLY || gateChecking) return
                    gateChecking = true
                    gateMessage = "Connecting tunnel and checking exit country/timezone..."
                    uiScope.launch {
                        val result = TunnelGate.verify(this@BrowserActivity)
                        gateChecking = false
                        gateMessage = TunnelGate.statusText.value
                        if (result.error == null &&
                            TunnelGate.isVerifiedFor(this@BrowserActivity, NetworkTunnel.load(this@BrowserActivity))
                        ) {
                            gateOpen = true
                            mainWebView?.let { installExitSpoof(it) }
                            splitWebView?.let { installExitSpoof(it) }
                            mainWebView?.let { wv ->
                                try { wv.onResume() } catch (_: Exception) {}
                                try { wv.resumeTimers() } catch (_: Exception) {}
                                val current = wv.url ?: ""
                                if (current.startsWith("https://") && !isLoginUrl(current)) {
                                    wv.reload()
                                } else {
                                    wv.loadUrl(baseUrl)
                                }
                            }
                            if (splitWasOpenBeforeLock) {
                                splitWasOpenBeforeLock = false
                                isSplit = true
                            }
                        } else {
                            lockPages(TunnelGate.statusText.value)
                        }
                    }
                }

                // Penjaga Musepisu45: cek cepat status SSH/route dan
                // berkala negara exit proxy/SSH. Putus/ganti jaringan/
                // resume = kunci dulu, reconnect+verifikasi, baru buka.
                LaunchedEffect(resumeTick) {
                    if (!BuildConfig.IS_TUNNEL_ONLY) return@LaunchedEffect
                    if (!gateOpen) verifyAndUnlock()
                    var ticks = 0
                    while (true) {
                        delay(500)
                        ticks++
                        val settings = NetworkTunnel.load(this@BrowserActivity)
                        val routeAlive = when (settings.mode) {
                            TunnelMode.SSH -> SshTunnel.isRunning.value && SshTunnel.localSocksPort > 0
                            TunnelMode.PROXY -> settings.proxyHost.isNotBlank() && settings.proxyPort in 1..65535
                            TunnelMode.EXTERNAL_VPN ->
                                NetworkTunnel.hasExternalVpn(this@BrowserActivity)
                            TunnelMode.DIRECT -> false
                        }
                        if (gateOpen && (!routeAlive || !TunnelGate.isVerifiedFor(this@BrowserActivity, settings))) {
                            lockPages("Tunnel disconnected or changed. Page locked; reconnecting...")
                            verifyAndUnlock()
                        } else if (gateOpen && ticks % 20 == 0 && !gateChecking) {
                            // Proxy bisa mati diam-diam: verifikasi exit
                            // tiap 10 detik lewat tunnel itu sendiri.
                            gateChecking = true
                            val result = TunnelGate.verify(this@BrowserActivity)
                            gateChecking = false
                            if (result.error != null ||
                                !TunnelGate.isVerifiedFor(this@BrowserActivity, NetworkTunnel.load(this@BrowserActivity))
                            ) {
                                lockPages("Tunnel verification failed. Page remains locked.")
                                verifyAndUnlock()
                            }
                        } else if (!gateOpen && !gateChecking && ticks % 10 == 0) {
                            // Auto-reconnect berkala dengan pengaturan sama.
                            verifyAndUnlock()
                        }
                    }
                }

                fun loadAccountPage(reloadOnly: Boolean = false) {
                    val wv = mainWebView ?: return
                    if (BuildConfig.IS_TUNNEL_ONLY && !gateOpen) {
                        try { wv.stopLoading() } catch (_: Exception) {}
                        wv.loadUrl("about:blank")
                        return
                    }
                    val pooledUrl = wv.url ?: ""
                    // Halaman pool yang berhenti di layar login jangan
                    // ditampilkan lagi: cookie sesi baru saja di-inject
                    // ulang, muat dari alamat layanan supaya langsung masuk.
                    val pooledOnLoginPage = isLoginUrl(pooledUrl)
                    val pooledPageReady = resumedFromPool && !reloadOnly && !pooledOnLoginPage &&
                        pooledUrl.isNotBlank() && pooledUrl != "about:blank"
                    if (reloadOnly) wv.reload()
                    else if (!pooledPageReady) wv.loadUrl(baseUrl)
                }

                var tabAccounts by remember { mutableStateOf(loadTabAccounts()) }
                var switchingTab by remember { mutableStateOf(false) }

                // Pindah akun lewat tab: di tempat yang sama, tanpa
                // keluar dashboard. Cookie akun lama di-snapshot dan
                // cookie akun tujuan di-inject lewat jalur terkunci
                // yang sama dengan buka akun dari dashboard
                // (prepareWebViewForAccount, Mutex), jadi sesi tidak
                // saling menimpa. Halaman lama dibekukan (onPause)
                // selama cookie diganti, lalu diparkir ke pool;
                // halaman tujuan diambil dari pool = tampil seketika
                // tanpa loading ulang.
                fun switchToAccount(target: AccountSlot) {
                    if (BuildConfig.IS_TUNNEL_ONLY && !gateOpen) return
                    if (target.id == slotId || switchingTab) return
                    val svc = vault.loadState().services.find { it.id == target.serviceId } ?: return
                    cancelPreload()
                    switchingTab = true
                    isSplit = false
                    val oldId = slotId
                    val oldOrigins = LinkedHashSet(visitedOrigins)
                    val oldWv = mainWebView
                    try { oldWv?.onPause() } catch (_: Exception) {}
                    uiScope.launch {
                        try {
                            vault.prepareWebViewForAccount(target.id, oldOrigins)
                            if (oldWv != null && oldId.isNotBlank()) poolPut(oldId, oldWv)
                            mainWebView = null
                            resumedFromPool = false
                            sawLoginPage = false
                            lastPageSnapshotAt = 0L
                            visitedOrigins.clear()
                            visitedOrigins.add(vault.normalizeOrigin(svc.url))
                            visitedOrigins.addAll(target.visitedOrigins)
                            baseUrl = svc.url
                            slotName = target.label
                            currentTitle = target.label
                            progress = 0
                            isDesktop = svc.url.contains("whatsapp.com")
                            slotId = target.id
                            tabAccounts = loadTabAccounts()
                        } catch (_: Exception) {
                            try { oldWv?.onResume() } catch (_: Exception) {}
                        } finally {
                            switchingTab = false
                        }
                    }
                }

                LaunchedEffect(isFullscreen) {
                    currentFullscreen = isFullscreen
                    applySystemBars(isFullscreen)
                }

                val rootMod = if (isFullscreen) {
                    Modifier.fillMaxSize().background(PastelGradient).imePadding()
                } else {
                    Modifier.fillMaxSize().background(PastelGradient).statusBarsPadding().navigationBarsPadding().imePadding()
                }

                Box(modifier = rootMod) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        if (!isFullscreen) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(CardWhite)
                                    .padding(horizontal = 4.dp, vertical = 4.dp)
                            ) {
                                // Area sentuh besar (52dp) + ikon jelas:
                                // panah kecil dulu susah ditekan.
                                Box(
                                    modifier = Modifier
                                        .size(52.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(CardSoft)
                                        .clickable { saveCookiesAndClose() },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Default.ArrowBack,
                                        contentDescription = "Kembali ke dashboard",
                                        tint = AccentBlue,
                                        modifier = Modifier.size(30.dp)
                                    )
                                }
                                Spacer(Modifier.width(6.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    val titleTop = if (sshRunning) "$slotName • SSH" else slotName
                                    Text(titleTop, color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(currentTitle, color = TextSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                ToolbarChip("Full", false) { isFullscreen = true }
                                Spacer(Modifier.width(4.dp))
                                ToolbarChip("Split", isSplit) { if (!BuildConfig.IS_TUNNEL_ONLY || gateOpen) { if (isSplit) snapshotCookiesSoon(force = true); isSplit = !isSplit } }
                                Spacer(Modifier.width(4.dp))
                                ToolbarChip("PC", isDesktop) {
                                    if (BuildConfig.IS_TUNNEL_ONLY && !gateOpen) return@ToolbarChip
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
                                    if (!BuildConfig.IS_TUNNEL_ONLY || gateOpen) mainWebView?.reload()
                                }, modifier = Modifier.size(48.dp)) {
                                    Icon(Icons.Default.Refresh, contentDescription = "Reload", tint = AccentBlue, modifier = Modifier.size(26.dp))
                                }
                                IconButton(onClick = {
                                    if (!BuildConfig.IS_TUNNEL_ONLY || gateOpen) mainWebView?.loadUrl(baseUrl)
                                }, modifier = Modifier.size(48.dp)) {
                                    Icon(Icons.Default.Home, contentDescription = "Home", tint = TextSecondary, modifier = Modifier.size(26.dp))
                                }
                            }
                        }

                        if (progress in 1..99) {
                            LinearProgressIndicator(
                                progress = { progress / 100f },
                                color = AccentBlue,
                                trackColor = BorderSoft,
                                modifier = Modifier.fillMaxWidth().height(2.dp)
                            )
                        }

                        Column(modifier = Modifier.weight(1f).fillMaxWidth()) {
                          key(slotId) {
                            AndroidView(
                                factory = { ctx ->
                                    val pooled = poolTake(slotId)
                                    val wv = when {
                                        pooled != null -> {
                                            resumedFromPool = true
                                            (pooled.parent as? ViewGroup)?.removeView(pooled)
                                            pooled.onResume()
                                            pooled
                                        }
                                        else -> (takeSpare() ?: WebView(ctx.applicationContext)).apply {
                                            layoutParams = ViewGroup.LayoutParams(
                                                ViewGroup.LayoutParams.MATCH_PARENT,
                                                ViewGroup.LayoutParams.MATCH_PARENT
                                            )
                                        }
                                    }
                                    // Timer pool tadi dijeda saat parkir:
                                    // nyalakan lagi untuk halaman aktif.
                                    try { wv.resumeTimers() } catch (_: Exception) {}
                                    wv.also {
                                        mainWebView = it
                                        setupWebView(it, { progress = it }, { if (it.isNotBlank()) currentTitle = it })
                                        loadAccountPage(reloadOnly = false)
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().weight(if (isSplit) 0.55f else 1f)
                            )
                          }

                            if (isSplit) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth().background(CardSoft).padding(horizontal = 10.dp, vertical = 2.dp)
                                ) {
                                    Text("Split Google (Berbagi Sesi Cookie)", color = AccentBlue, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                    IconButton(onClick = { snapshotCookiesSoon(force = true); isSplit = false }, modifier = Modifier.size(26.dp)) {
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
                                            if (!BuildConfig.IS_TUNNEL_ONLY || gateOpen) {
                                                wv.loadUrl("https://www.google.com")
                                            } else {
                                                wv.loadUrl("about:blank")
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth().weight(0.45f)
                                )
                            }
                        }
                    }

                    if (BuildConfig.IS_TUNNEL_ONLY && !gateOpen) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(PastelGradient)
                                .padding(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(24.dp))
                                    .background(CardWhite)
                                    .border(1.dp, BorderSoft, RoundedCornerShape(24.dp))
                                    .padding(24.dp)
                            ) {
                                Icon(Icons.Default.Lock, contentDescription = null, tint = AccentBlue, modifier = Modifier.size(44.dp))
                                Text("Musepisu45 Locked", color = TextPrimary, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp)
                                Text(
                                    gateMessage,
                                    color = TextSecondary,
                                    fontSize = 13.sp
                                )
                                Text(
                                    "Pages are not loaded through an Indonesian IP. The same SSH/proxy/external VPN route is retried automatically, then exit country and timezone are checked again.",
                                    color = TextSecondary,
                                    fontSize = 12.sp
                                )
                                if (gateChecking) {
                                    CircularProgressIndicator(color = AccentBlue)
                                }
                                Button(
                                    onClick = { verifyAndUnlock() },
                                    enabled = !gateChecking,
                                    colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = Color.White),
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("RECONNECT & VERIFY", fontWeight = FontWeight.Bold) }
                                OutlinedButton(
                                    onClick = { saveCookiesAndClose() },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Back to Dashboard", color = TextPrimary) }
                            }
                        }
                    }

                    // Tab akun FLOATING: lingkaran kecil vertikal di
                    // tepi kanan, melayang di atas isi WebView (overlay,
                    // tidak mengambil ruang layout), mulai di bawah logo
                    // home pojok kanan atas. Bulat kecil 31dp (aktif 34dp),
                    // jarak antar bulat rapat ~4dp, area sentuh 42dp.
                    // Klik = pindah akun satset di tempat (pool).
                    if (!isFullscreen && tabAccounts.size > 1 && (!BuildConfig.IS_TUNNEL_ONLY || gateOpen)) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(0.dp),
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 68.dp, end = 6.dp)
                                .heightIn(max = 430.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            tabAccounts.forEach { acc ->
                                val active = acc.id == slotId
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .width(42.dp)
                                        .height(35.dp)
                                        .clickable { switchToAccount(acc) }
                                ) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier
                                            .size(if (active) 34.dp else 31.dp)
                                            .shadow(if (active) 6.dp else 4.dp, CircleShape)
                                            .clip(CircleShape)
                                            .background(if (active) AccentBlue else CardWhite.copy(alpha = 0.94f))
                                            .border(
                                                if (active) 2.dp else 1.dp,
                                                if (active) Color.White else BorderSoft,
                                                CircleShape
                                            )
                                    ) {
                                        Text(
                                            tabCircleLabel(acc.label),
                                            color = if (active) Color.White else TextSecondary,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = if (active) 14.sp else 12.sp,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (isFullscreen) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 36.dp, end = 12.dp)
                                .offset { IntOffset(pillOffsetX.roundToInt(), pillOffsetY.roundToInt()) }
                                .clip(RoundedCornerShape(20.dp))
                                .background(Color(0xE6FFFFFF))
                                .border(1.dp, AccentBlue.copy(alpha = 0.75f), RoundedCornerShape(20.dp))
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
                            Text("Menu ▾", color = AccentBlue, fontSize = 11.sp, fontWeight = FontWeight.Bold)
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
                .background(if (active) AccentBlue else CardSoft)
                .border(1.dp, if (active) AccentBlue else BorderSoft, RoundedCornerShape(8.dp))
                .clickable { onClick() }
                .padding(horizontal = 11.dp, vertical = 11.dp)
        ) {
            Text(label, color = if (active) Color.White else TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(webView: WebView, onProgress: (Int) -> Unit, onTitle: (String) -> Unit) {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        // Musepisu 1/2 cookie pihak ketiga menyala. Musepisu45 mati
        // sebagai bagian lockdown tunnel.
        cm.setAcceptThirdPartyCookies(webView, !BuildConfig.IS_TUNNEL_ONLY)
        // WebView pool sudah pernah dikonfigurasi (jembatan unduh +
        // pemati WebRTC sudah terpasang); WebView preload belum.
        val alreadyConfigured = webView.tag == "musepisu_configured"
        if (!alreadyConfigured && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                webrtcScriptHandlers.add(
                    WebViewCompat.addDocumentStartJavaScript(webView, WEBRTC_OFF_JS, setOf("*"))
                )
            } catch (_: Exception) {}
        }
        installExitSpoof(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            setGeolocationEnabled(!BuildConfig.IS_TUNNEL_ONLY)
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = !BuildConfig.IS_TUNNEL_ONLY
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            // v1.4 ngebut: cache penuh, gambar langsung, pre-raster.
            cacheMode = WebSettings.LOAD_DEFAULT
            loadsImagesAutomatically = true
            blockNetworkImage = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
            useWideViewPort = true
            loadWithOverviewMode = false
            mediaPlaybackRequiresUserGesture = BuildConfig.IS_TUNNEL_ONLY
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(!BuildConfig.IS_TUNNEL_ONLY)
            javaScriptCanOpenWindowsAutomatically = !BuildConfig.IS_TUNNEL_ONLY
            mixedContentMode = if (BuildConfig.IS_TUNNEL_ONLY)
                WebSettings.MIXED_CONTENT_NEVER_ALLOW
            else WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = if (baseUrl.contains("whatsapp.com")) DESKTOP_UA else MOBILE_UA
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                offscreenPreRaster = true
            }
        }
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            } catch (_: Exception) {}
        }
        if (!alreadyConfigured) {
            webView.addJavascriptInterface(DownloadJsBridge(), "MusepisuDL")
            webView.tag = "musepisu_configured"
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (BuildConfig.IS_TUNNEL_ONLY &&
                !TunnelGate.isVerifiedFor(this@BrowserActivity, NetworkTunnel.load(this@BrowserActivity))
            ) {
                Toast.makeText(this@BrowserActivity, "Download diblokir: tunnel belum terverifikasi", Toast.LENGTH_LONG).show()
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
            // DownloadManager Android berjalan di luar proxy WebView.
            // Saat tunnel SSH/proxy benar-benar terhubung, unduh lewat
            // fetch di dalam halaman (ikut tunnel). Tunnel mati =
            // unduh direct seperti biasa, tidak ada blokir.
            val net = NetworkTunnel.load(this@BrowserActivity)
            val tunnelActive = BuildConfig.IS_TUNNEL_ONLY ||
                (net.mode == TunnelMode.SSH && SshTunnel.isRunning.value) ||
                (net.mode == TunnelMode.PROXY && net.proxyHost.isNotBlank() && net.proxyPort > 0)
            if (tunnelActive) {
                Toast.makeText(
                    this@BrowserActivity,
                    "Mengunduh lewat tunnel...",
                    Toast.LENGTH_SHORT
                ).show()
                val uJson = org.json.JSONObject.quote(url)
                val fJson = org.json.JSONObject.quote(guessedName)
                val js = "(function(){fetch(" + uJson + ",{credentials:'include'})" +
                    ".then(function(r){if(!r.ok)throw new Error('HTTP '+r.status);return r.blob();})" +
                    ".then(function(b){var fr=new FileReader();fr.onloadend=function(){MusepisuDL.saveBase64(fr.result," + fJson + ",b.type||'application/octet-stream');};fr.readAsDataURL(b);})" +
                    ".catch(function(e){MusepisuDL.onError('Download lewat tunnel gagal: '+e+'. Server mungkin menolak (CORS).');});})();"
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
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                if (BuildConfig.IS_TUNNEL_ONLY &&
                    (url.startsWith("http://") || url.startsWith("https://")) &&
                    !TunnelGate.isVerifiedFor(this@BrowserActivity, NetworkTunnel.load(this@BrowserActivity))
                ) {
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        403,
                        "Tunnel Locked",
                        mapOf("Cache-Control" to "no-store"),
                        java.io.ByteArrayInputStream(ByteArray(0))
                    )
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("https://")) {
                    visitedOrigins.add(vault.normalizeOrigin(url))
                    return false
                }
                if (url.startsWith("http://")) {
                    if (BuildConfig.IS_TUNNEL_ONLY) return true
                    // Naikkan ke https, jangan muat cleartext.
                    view?.loadUrl("https://" + url.removePrefix("http://"))
                    return true
                }
                if (url.startsWith("about:") || url.startsWith("blob:") || url.startsWith("data:")) {
                    return false
                }
                if (BuildConfig.IS_TUNNEL_ONLY) return true
                // Skema eksternal (tel:, mailto:, intent:, dll): buka
                // aplikasi tujuan seperti browser biasa.
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    true
                } catch (_: Exception) {
                    true
                }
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
                if (isLoginUrl(url)) sawLoginPage = true
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    view?.evaluateJavascript(WEBRTC_OFF_JS, null)
                }
                if (BuildConfig.IS_TUNNEL_ONLY && view != null) installExitSpoof(view)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!url.isNullOrBlank() && (url.startsWith("http://") || url.startsWith("https://"))) {
                    visitedOrigins.add(vault.normalizeOrigin(url))
                    // Simpan cookie segera setelah halaman selesai,
                    // terutama sesudah login selesai dan mendarat di
                    // halaman layanan. Halaman Google/Gmail di Split
                    // dipaksa snapshot tanpa debounce: login Gmail yang
                    // baru selesai tidak boleh hilang/parsial hanya
                    // karena user langsung pindah tab atau menutup.
                    val host = vault.extractHost(url)
                    snapshotCookiesSoon(force = host == "google.com" || host.endsWith(".google.com"))
                    // Baru saja melewati halaman login dan sekarang
                    // sampai halaman layanan: bersihkan riwayat
                    // login/redirect supaya tombol back HP tidak
                    // membawa kembali ke layar login.
                    if (sawLoginPage && !isLoginUrl(url)) {
                        sawLoginPage = false
                        try { view?.clearHistory() } catch (_: Exception) {}
                    }
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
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
                if (BuildConfig.IS_TUNNEL_ONLY) return false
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

    inner class DownloadJsBridge {
        @JavascriptInterface
        fun saveBase64(dataUrl: String, fileName: String, mimeType: String) {
            runOnUiThread { saveBase64ToDownloads(dataUrl, fileName, mimeType) }
        }

        @JavascriptInterface
        fun onError(msg: String) {
            runOnUiThread {
                Toast.makeText(this@BrowserActivity, "Gagal unduh: $msg", Toast.LENGTH_LONG).show()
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
                @Suppress("DEPRECATION")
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
        // v1.4: tutup SEKARANG ke dashboard (tidak menunggu snapshot
        // cookie), WebView masuk pool, snapshot jalan di latar belakang.
        val wv = mainWebView
        if (wv != null && slotId.isNotBlank()) {
            poolPut(slotId, wv)
        }
        if (slotId.isNotBlank()) {
            val originsCopy = LinkedHashSet(visitedOrigins)
            val v = vault
            val id = slotId
            bgScope.launch {
                try { v.snapshotActiveCookiesToAccount(id, originsCopy) } catch (_: Exception) {}
            }
        }
        finish()
    }

    override fun onResume() {
        super.onResume()
        if (BuildConfig.IS_TUNNEL_ONLY) {
            TunnelGate.invalidate("aplikasi kembali aktif")
            resumeTick++
        }
    }

    override fun onPause() {
        super.onPause()
        // Snapshot di latar belakang tiap jeda supaya sesi login
        // tidak hilang kalau Android mematikan proses. Dipaksa
        // (tanpa debounce) supaya login Google/Gmail yang baru
        // selesai di Split langsung tersimpan; terkunci Mutex dan
        // penjaga akun aktif di CookieVault, tidak memblokir UI.
        snapshotCookiesSoon(force = true)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        trimPool(level)
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        trimPool(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    override fun onDestroy() {
        browserActiveCount = (browserActiveCount - 1).coerceAtLeast(0)
        // Main WebView tidak dihancurkan: dia hidup di pool untuk
        // dibuka lagi seketika. Split tetap dihancurkan.
        val wv = mainWebView
        if (wv != null && slotId.isNotBlank() && !poolContains(slotId)) {
            poolPut(slotId, wv)
        }
        // Sudah kembali ke dashboard: jeda timer halaman pool.
        if (browserActiveCount == 0 && wv != null) {
            try { wv.pauseTimers() } catch (_: Exception) {}
        }
        splitWebView?.destroy()
        uiScope.cancel()
        super.onDestroy()
    }
}
