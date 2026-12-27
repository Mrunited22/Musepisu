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
import android.view.Gravity
import android.widget.FrameLayout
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
import com.mrunited.musepisu.data.DownloadSink
import com.mrunited.musepisu.data.NativeDownloader
import com.mrunited.musepisu.data.NetworkTunnel
import com.mrunited.musepisu.data.SshTunnel
import com.mrunited.musepisu.data.TunnelGate
import com.mrunited.musepisu.data.TunnelMode
import com.mrunited.musepisu.data.TunnelLock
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

        /**
         * Bekukan pool + preload tanpa menghancurkannya (Musepisu45
         * disconnect): halaman, DOM, scroll, dan sesi tetap hidup di
         * belakang overlay, tapi stopLoading + onPause + proxy mati
         * + shouldInterceptRequest membuat tidak ada fetch yang bisa
         * keluar selama tunnel belum terverifikasi lagi.
         */
        @Synchronized
        fun freezePool() {
            webViewPool.values.forEach { wv ->
                try { wv.stopLoading() } catch (_: Exception) {}
                try { wv.onPause() } catch (_: Exception) {}
            }
            preloadWebView?.let { wv ->
                try { wv.stopLoading() } catch (_: Exception) {}
                try { wv.onPause() } catch (_: Exception) {}
            }
            spareWebView?.let { wv ->
                try { wv.stopLoading() } catch (_: Exception) {}
                try { wv.onPause() } catch (_: Exception) {}
            }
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
            if (TunnelLock.isLocked() &&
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
                    cm.setAcceptThirdPartyCookies(wv, !TunnelLock.isLocked())
                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        cacheMode = WebSettings.LOAD_DEFAULT
                        loadsImagesAutomatically = true
                        blockNetworkImage = false
                        useWideViewPort = true
                        mixedContentMode = if (TunnelLock.isLocked())
                            WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        else WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        allowFileAccess = false
                        // Content URI dari pemilih file harus bisa
                        // di-upload halaman; file:// tetap mati.
                        allowContentAccess = true
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(true)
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
    private val popupWebViews = mutableSetOf<WebView>()
    private val popupDialogs = mutableMapOf<WebView, Dialog>()
    // Status muat per WebView: sesudah reconnect halaman yang sehat
    // cukup di-resume tanpa reload; yang error/masih memuat saja
    // yang dimuat ulang.
    private val pageLoading = java.util.WeakHashMap<WebView, Boolean>()
    private val pageError = java.util.WeakHashMap<WebView, Boolean>()
    @Volatile private var fileChooserActive: Boolean = false
    @Volatile private var pausedAtMs: Long = 0L
    private var resumeTick by mutableIntStateOf(0)
    private var webrtcScriptHandlers = mutableListOf<ScriptHandler>()
    private val exitScriptHandlers = java.util.WeakHashMap<WebView, ScriptHandler>()

    private fun installExitSpoof(webView: WebView) {
        if (!TunnelLock.isLocked()) return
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
    private val downloadBridge: DownloadJsBridge by lazy { DownloadJsBridge() }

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
        fileChooserActive = false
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
        if (TunnelLock.isLocked(newBase)) {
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
        AppTheme.initFromPrefs(this)
        val barStyle = if (AppTheme.dark) {
            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(
                android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT
            )
        }
        enableEdgeToEdge(
            statusBarStyle = barStyle,
            navigationBarStyle = barStyle
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)

        vault = CookieVault(this)
        TunnelLock.syncFromPrefs(this)
        NetworkTunnel.load(this)
        AppTheme.init(this, vault.loadState().darkMode)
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

                var gateOpen by remember { mutableStateOf(!TunnelLock.isLocked()) }
                var gateMessage by remember { mutableStateOf(TunnelGate.statusText.value) }
                var gateChecking by remember { mutableStateOf(false) }
                var gateLockedSinceMs by remember { mutableLongStateOf(0L) }
                var gateAttempt by remember { mutableIntStateOf(0) }
                var gateRetryInSec by remember { mutableIntStateOf(0) }
                var gateNextRetryAtMs by remember { mutableLongStateOf(0L) }
                val sshStatus by SshTunnel.statusText

                fun resumeFrozenPage(wv: WebView?, fallbackUrl: String) {
                    val page = wv ?: return
                    installExitSpoof(page)
                    try { page.onResume() } catch (_: Exception) {}
                    try { page.resumeTimers() } catch (_: Exception) {}
                    val current = page.url ?: ""
                    val needsLoad = fallbackUrl.isNotBlank() &&
                        (current.isBlank() || current == "about:blank" ||
                        pageError[page] == true || pageLoading[page] == true ||
                        (fallbackUrl == baseUrl && isLoginUrl(current)))
                    if (needsLoad) {
                        pageError[page] = false
                        if (current.startsWith("https://") &&
                            !(fallbackUrl == baseUrl && isLoginUrl(current))
                        ) {
                            page.reload()
                        } else {
                            page.loadUrl(fallbackUrl)
                        }
                    }
                    // Halaman sehat: cukup resume. DOM, scroll, isi
                    // chat, Split, dan tab tetap persis seperti
                    // sebelum disconnect, tanpa reload.
                }

                fun lockPages(reason: String) {
                    if (!TunnelLock.isLocked()) return
                    if (gateOpen || gateLockedSinceMs == 0L) {
                        gateLockedSinceMs = System.currentTimeMillis()
                    }
                    gateOpen = false
                    gateMessage = reason
                    // Bekukan, jangan kosongkan/hancurkan: halaman
                    // aktif, Split, popup, pool, dan preload tetap
                    // hidup di belakang overlay. Request diblokir
                    // shouldInterceptRequest + proxy mati.
                    (listOf(mainWebView, splitWebView) + popupWebViews).forEach { wv ->
                        try { wv?.stopLoading() } catch (_: Exception) {}
                        try { wv?.onPause() } catch (_: Exception) {}
                    }
                    freezePool()
                    try { mainWebView?.pauseTimers() } catch (_: Exception) {}
                    NetworkTunnel.applyToWebView(this@BrowserActivity) {}
                }

                fun verifyAndUnlock(manual: Boolean = false) {
                    if (!TunnelLock.isLocked() || gateChecking) return
                    if (manual) {
                        gateAttempt = 0
                        gateNextRetryAtMs = 0L
                        gateRetryInSec = 0
                    }
                    gateChecking = true
                    gateMessage = "Koneksi putus, menyambung ulang..."
                    uiScope.launch {
                        val result = TunnelGate.verify(this@BrowserActivity)
                        gateChecking = false
                        if (result.error == null &&
                            TunnelGate.isVerifiedFor(this@BrowserActivity, NetworkTunnel.load(this@BrowserActivity))
                        ) {
                            gateOpen = true
                            gateAttempt = 0
                            gateRetryInSec = 0
                            gateNextRetryAtMs = 0L
                            gateLockedSinceMs = 0L
                            gateMessage = TunnelGate.statusText.value
                            resumeFrozenPage(mainWebView, baseUrl)
                            if (isSplit) {
                                resumeFrozenPage(splitWebView, "https://www.google.com")
                            }
                            popupWebViews.forEach { popup ->
                                resumeFrozenPage(
                                    popup,
                                    popup.url?.takeIf { it.startsWith("https://") } ?: ""
                                )
                            }
                        } else {
                            gateAttempt++
                            val delaySec = when {
                                gateAttempt <= 1 -> 1
                                gateAttempt == 2 -> 2
                                gateAttempt == 3 -> 4
                                gateAttempt == 4 -> 8
                                gateAttempt == 5 -> 15
                                else -> 30
                            }
                            gateRetryInSec = delaySec
                            gateNextRetryAtMs =
                                System.currentTimeMillis() + delaySec * 1000L
                            lockPages(
                                "Koneksi putus, menyambung ulang... " +
                                    TunnelGate.statusText.value
                            )
                        }
                    }
                }

                // Penjaga Musepisu45: cek cepat status route, berkala
                // negara exit. Putus = bekukan seketika di tempat,
                // reconnect + verifikasi, lalu resume halaman sama.
                LaunchedEffect(resumeTick) {
                    if (!TunnelLock.isLocked() && !BuildConfig.HAS_LOCK_SWITCH) return@LaunchedEffect
                    if (TunnelLock.isLocked() && !gateOpen) verifyAndUnlock()
                    var ticks = 0
                    while (true) {
                        delay(500)
                        ticks++
                        if (!TunnelLock.isLocked()) {
                            // Saklar dimatikan saat halaman terbuka:
                            // cairkan, mode normal direct.
                            if (!gateOpen) {
                                gateOpen = true
                                gateRetryInSec = 0
                                gateNextRetryAtMs = 0L
                                gateLockedSinceMs = 0L
                                resumeFrozenPage(mainWebView, baseUrl)
                                if (isSplit) resumeFrozenPage(splitWebView, "https://www.google.com")
                                popupWebViews.forEach { popup ->
                                    resumeFrozenPage(popup, popup.url?.takeIf { it.startsWith("https://") } ?: "")
                                }
                            }
                            continue
                        }
                        if (!gateOpen && !gateChecking && gateNextRetryAtMs == 0L) {
                            // Saklar baru dinyalakan saat halaman terbuka.
                            lockPages("Kunci Luar Negeri menyala, memverifikasi...")
                            verifyAndUnlock()
                            continue
                        }
                        val settings = NetworkTunnel.load(this@BrowserActivity)
                        val routeAlive = when (settings.mode) {
                            TunnelMode.SSH -> SshTunnel.isRunning.value && SshTunnel.localSocksPort > 0
                            TunnelMode.PROXY -> settings.proxyHost.isNotBlank() && settings.proxyPort in 1..65535
                            TunnelMode.EXTERNAL_VPN ->
                                NetworkTunnel.hasExternalVpn(this@BrowserActivity)
                            TunnelMode.DIRECT -> false
                        }
                        if (gateOpen && (!routeAlive || !TunnelGate.isVerifiedFor(this@BrowserActivity, settings))) {
                            lockPages("Koneksi putus, menyambung ulang...")
                            verifyAndUnlock()
                        } else if (gateOpen && ticks % 20 == 0 && !gateChecking) {
                            // Proxy/VPN bisa mati diam-diam: verifikasi
                            // exit tiap 10 detik lewat rute itu sendiri.
                            gateChecking = true
                            val result = TunnelGate.verify(this@BrowserActivity)
                            gateChecking = false
                            if (result.error != null ||
                                !TunnelGate.isVerifiedFor(this@BrowserActivity, NetworkTunnel.load(this@BrowserActivity))
                            ) {
                                lockPages("Koneksi putus, menyambung ulang...")
                                verifyAndUnlock()
                            }
                        } else if (!gateOpen && !gateChecking) {
                            val now = System.currentTimeMillis()
                            if (gateNextRetryAtMs > now) {
                                gateRetryInSec =
                                    ((gateNextRetryAtMs - now + 999) / 1000).toInt()
                            } else {
                                gateRetryInSec = 0
                                verifyAndUnlock()
                            }
                        }
                    }
                }

                fun loadAccountPage(reloadOnly: Boolean = false) {
                    val wv = mainWebView ?: return
                    if (TunnelLock.isLocked() && !gateOpen) {
                        // Bekukan di tempat: jangan kosongkan halaman,
                        // overlay reconnect menutupinya sampai terverifikasi.
                        try { wv.stopLoading() } catch (_: Exception) {}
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
                    if (TunnelLock.isLocked() && !gateOpen) return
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
                                ToolbarChip("Split", isSplit) { if (!TunnelLock.isLocked() || gateOpen) { if (isSplit) snapshotCookiesSoon(force = true); isSplit = !isSplit } }
                                Spacer(Modifier.width(4.dp))
                                ToolbarChip("PC", isDesktop) {
                                    if (TunnelLock.isLocked() && !gateOpen) return@ToolbarChip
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
                                    if (!TunnelLock.isLocked() || gateOpen) mainWebView?.reload()
                                }, modifier = Modifier.size(48.dp)) {
                                    Icon(Icons.Default.Refresh, contentDescription = "Reload", tint = AccentBlue, modifier = Modifier.size(26.dp))
                                }
                                IconButton(onClick = {
                                    if (!TunnelLock.isLocked() || gateOpen) mainWebView?.loadUrl(baseUrl)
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
                                            if (!TunnelLock.isLocked() || gateOpen) pooled.onResume()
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
                                            if (!TunnelLock.isLocked() || gateOpen) {
                                                wv.loadUrl("https://www.google.com")
                                            } else {
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth().weight(0.45f)
                                )
                            }
                        }
                    }


                    if (TunnelLock.isLocked() && !gateOpen) {
                        val lockedSec = if (gateLockedSinceMs > 0L) {
                            ((System.currentTimeMillis() - gateLockedSinceMs) / 1000L).toInt()
                        } else 0
                        val prolonged = lockedSec >= 45
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.45f))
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
                                Box(
                                    modifier = Modifier
                                        .size(14.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (prolonged && !gateChecking) {
                                                Color(0xFFEF4444)
                                            } else {
                                                Color(0xFFF59E0B)
                                            }
                                        )
                                )
                                Text(
                                    if (prolonged) {
                                        "Masih terkunci, halamanmu aman"
                                    } else {
                                        "Koneksi putus, menyambung ulang..."
                                    },
                                    color = TextPrimary,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 19.sp
                                )
                                Text(
                                    "Halaman, tab, Split, dan sesi tetap di tempat. " +
                                        "Tidak ada request yang keluar lewat IP Indonesia.",
                                    color = TextSecondary,
                                    fontSize = 13.sp
                                )
                                Text(
                                    when {
                                        gateChecking -> "Memeriksa negara dan timezone..."
                                        gateRetryInSec > 0 ->
                                            "Coba lagi otomatis dalam $gateRetryInSec detik"
                                        else -> gateMessage
                                    },
                                    color = TextSecondary,
                                    fontSize = 12.sp
                                )
                                val settingsNow = NetworkTunnel.load(this@BrowserActivity)
                                if (settingsNow.mode == TunnelMode.SSH &&
                                    sshStatus.isNotBlank()
                                ) {
                                    Text(sshStatus, color = TextSecondary, fontSize = 12.sp)
                                }
                                if (gateChecking) {
                                    CircularProgressIndicator(color = AccentBlue)
                                }
                                Button(
                                    onClick = { verifyAndUnlock(manual = true) },
                                    enabled = !gateChecking,
                                    colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = Color.White),
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("COBA LAGI SEKARANG", fontWeight = FontWeight.Bold) }
                                OutlinedButton(
                                    onClick = { saveCookiesAndClose() },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Dashboard / Pengaturan", color = TextPrimary) }
                            }
                        }
                    }

                    // Tab akun FLOATING: lingkaran kecil vertikal di
                    // tepi kanan, melayang di atas isi WebView (overlay,
                    // tidak mengambil ruang layout), mulai di bawah logo
                    // home pojok kanan atas. Bulat kecil 31dp (aktif 34dp),
                    // jarak antar bulat rapat ~4dp, area sentuh 42dp.
                    // Klik = pindah akun satset di tempat (pool).
                    if (!isFullscreen && tabAccounts.size > 1) {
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
                                .background(CardWhite.copy(alpha = 0.92f))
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
    private fun setupWebView(
        webView: WebView,
        onProgress: (Int) -> Unit,
        onTitle: (String) -> Unit,
        onCloseWindowRequest: (() -> Unit)? = null
    ) {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        // Musepisu 1/2 cookie pihak ketiga menyala. Musepisu45 mati
        // sebagai bagian lockdown tunnel.
        cm.setAcceptThirdPartyCookies(webView, !TunnelLock.isLocked())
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
            setGeolocationEnabled(!TunnelLock.isLocked())
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            // Upload file/galeria: content URI pilihan user harus
            // bisa dibaca WebView. Akses file:// tetap mati.
            allowContentAccess = true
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
            mediaPlaybackRequiresUserGesture = TunnelLock.isLocked()
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            // Popup hanya dari sentuhan user (tombol download,
            // login, dsb), dibuka di WebView terkunci yang sama.
            // Script tidak boleh membuka jendela sendiri.
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = if (TunnelLock.isLocked())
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
            webView.addJavascriptInterface(downloadBridge, "MusepisuDL")
            webView.tag = "musepisu_configured"
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (TunnelLock.isLocked() &&
                !TunnelGate.isVerifiedFor(this@BrowserActivity, NetworkTunnel.load(this@BrowserActivity))
            ) {
                Toast.makeText(
                    this@BrowserActivity,
                    "Download diblokir: tunnel belum terverifikasi",
                    Toast.LENGTH_LONG
                ).show()
                return@setDownloadListener
            }
            val guessedName = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val safeMime = mimeType ?: "application/octet-stream"
            if (url.startsWith("data:")) {
                saveDataUrlToDownloads(url, guessedName, safeMime)
                return@setDownloadListener
            }
            if (url.startsWith("blob:")) {
                // Blob hanya hidup di halaman ini, jadi dibaca dari
                // halaman lalu dikirim ke aplikasi per potongan
                // 256 KB. File besar tidak jadi satu string base64
                // raksasa di memori.
                val bridge = downloadBridge
                val downloadId = try {
                    bridge.begin(guessedName, safeMime)
                } catch (e: Exception) {
                    Toast.makeText(
                        this@BrowserActivity,
                        "Gagal mulai download: ${e.message ?: "folder Download tidak bisa dibuka"}",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setDownloadListener
                }
                val uJson = org.json.JSONObject.quote(url)
                val idJson = org.json.JSONObject.quote(downloadId)
                val js = """
                    (function(){
                      fetch($uJson).then(function(r){return r.blob();}).then(function(b){
                        var offset=0, chunk=262144;
                        function next(){
                          if(offset>=b.size){ MusepisuDL.finish($idJson); return; }
                          var part=b.slice(offset, offset+chunk);
                          offset+=part.size;
                          var fr=new FileReader();
                          fr.onloadend=function(){
                            MusepisuDL.chunk($idJson, fr.result);
                            next();
                          };
                          fr.onerror=function(){ MusepisuDL.fail($idJson, 'File blob gagal dibaca'); };
                          fr.readAsDataURL(part);
                        }
                        next();
                      }).catch(function(e){ MusepisuDL.fail($idJson, ''+e); });
                    })();
                """.trimIndent()
                webView.evaluateJavascript(js, null)
                return@setDownloadListener
            }
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                Toast.makeText(
                    this@BrowserActivity,
                    "Alamat download tidak didukung",
                    Toast.LENGTH_LONG
                ).show()
                return@setDownloadListener
            }

            val route = try {
                NetworkTunnel.downloadRoute(this@BrowserActivity)
            } catch (e: Exception) {
                Toast.makeText(
                    this@BrowserActivity,
                    "Download diblokir: ${e.message ?: "tunnel belum siap"}",
                    Toast.LENGTH_LONG
                ).show()
                return@setDownloadListener
            }

            if (route == null) {
                // Musepisu 1/2 direct tanpa tunnel: DownloadManager
                // Android seperti biasa, dengan cookie + UA halaman.
                try {
                    val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
                    val req = DownloadManager.Request(Uri.parse(url)).apply {
                        setMimeType(safeMime)
                        val cookies = CookieManager.getInstance().getCookie(url)
                        if (!cookies.isNullOrBlank()) addRequestHeader("Cookie", cookies)
                        addRequestHeader("User-Agent", userAgent)
                        setTitle(DownloadSink.sanitizeFileName(guessedName, safeMime))
                        setDescription("Mengunduh lewat Musepisu...")
                        setNotificationVisibility(
                            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                        )
                        setDestinationInExternalPublicDir(
                            Environment.DIRECTORY_DOWNLOADS,
                            DownloadSink.sanitizeFileName(guessedName, safeMime)
                        )
                    }
                    dm.enqueue(req)
                    Toast.makeText(
                        this@BrowserActivity,
                        "Mengunduh ke folder Download...",
                        Toast.LENGTH_SHORT
                    ).show()
                } catch (e: Exception) {
                    Toast.makeText(
                        this@BrowserActivity,
                        "Gagal mulai download: ${e.message ?: "coba lagi"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
                return@setDownloadListener
            }

            // Tunnel aktif / Musepisu45: streaming native lewat rute
            // yang sama. Bukan fetch halaman, jadi tidak kena CORS
            // dan file besar tidak dimuat utuh ke memori.
            Toast.makeText(
                this@BrowserActivity,
                "Mengunduh lewat tunnel...",
                Toast.LENGTH_SHORT
            ).show()
            val referer = webView.url
            uiScope.launch(Dispatchers.IO) {
                try {
                    val savedName = NativeDownloader.download(
                        context = this@BrowserActivity,
                        route = route,
                        startUrl = url,
                        userAgent = userAgent,
                        referer = referer,
                        guessedName = guessedName,
                        guessedMime = safeMime,
                        cookieForUrl = { target ->
                            CookieManager.getInstance().getCookie(target)
                        },
                        onResponseCookies = { target, cookies ->
                            val cm = CookieManager.getInstance()
                            cookies.forEach { cookie ->
                                cm.setCookie(target, cookie)
                            }
                            cm.flush()
                        }
                    )
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@BrowserActivity,
                            "Tersimpan di Download/$savedName",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@BrowserActivity,
                            "Gagal unduh: ${e.message ?: "koneksi putus"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                if (TunnelLock.isLocked() &&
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
                    if (TunnelLock.isLocked()) return true
                    // Naikkan ke https, jangan muat cleartext.
                    view?.loadUrl("https://" + url.removePrefix("http://"))
                    return true
                }
                if (url.startsWith("about:") || url.startsWith("blob:") || url.startsWith("data:")) {
                    return false
                }
                if (TunnelLock.isLocked()) return true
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
                if (view != null) {
                    pageLoading[view] = true
                    pageError[view] = false
                }
                if (isLoginUrl(url)) sawLoginPage = true
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    view?.evaluateJavascript(WEBRTC_OFF_JS, null)
                }
                if (TunnelLock.isLocked() && view != null) installExitSpoof(view)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (view != null && request?.isForMainFrame == true) {
                    pageLoading[view] = false
                    pageError[view] = true
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (view != null) pageLoading[view] = false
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
                // Kamera/mikrofon web ditolak demi keamanan.
                // Upload foto/file dari galeri tetap jalan lewat
                // pemilih file di bawah, tanpa izin kamera.
                request?.deny()
            }
            override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback?) {
                callback?.invoke(origin, false, false)
            }
            override fun onProgressChanged(view: WebView?, newProgress: Int) = onProgress(newProgress)

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank()) onTitle(title)
            }

            override fun onCloseWindow(window: WebView?) {
                onCloseWindowRequest?.invoke()
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                if (TunnelLock.isLocked() &&
                    !TunnelGate.isVerifiedFor(
                        this@BrowserActivity,
                        NetworkTunnel.load(this@BrowserActivity)
                    )
                ) {
                    filePathCallback?.onReceiveValue(null)
                    Toast.makeText(
                        this@BrowserActivity,
                        "Tunnel belum terverifikasi, upload ditahan dulu",
                        Toast.LENGTH_LONG
                    ).show()
                    return true
                }
                this@BrowserActivity.filePathCallback?.onReceiveValue(null)
                this@BrowserActivity.filePathCallback = filePathCallback
                val baseIntent = try {
                    fileChooserParams?.createIntent()
                        ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                } catch (_: Exception) {
                    Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                }
                baseIntent.apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    if (fileChooserParams?.mode ==
                        FileChooserParams.MODE_OPEN_MULTIPLE
                    ) {
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    val acceptTypes = fileChooserParams?.acceptTypes
                        ?.filter { it.isNotBlank() && '/' in it }
                        ?.toTypedArray()
                    if (!acceptTypes.isNullOrEmpty()) {
                        putExtra(Intent.EXTRA_MIME_TYPES, acceptTypes)
                    }
                }
                val chooser = Intent.createChooser(baseIntent, "Pilih file")
                return try {
                    fileChooserActive = true
                    fileChooserLauncher.launch(chooser)
                    true
                } catch (_: Exception) {
                    fileChooserActive = false
                    this@BrowserActivity.filePathCallback = null
                    filePathCallback?.onReceiveValue(null)
                    Toast.makeText(
                        this@BrowserActivity,
                        "Pemilih file tidak bisa dibuka",
                        Toast.LENGTH_LONG
                    ).show()
                    true
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                // Hanya popup dari sentuhan user. Di Musepisu45
                // popup tetap di dalam aplikasi dengan gerbang,
                // download, dan upload yang sama; tidak pernah
                // dilempar ke browser/aplikasi luar.
                if (!isUserGesture) return false
                if (TunnelLock.isLocked() &&
                    !TunnelGate.isVerifiedFor(
                        this@BrowserActivity,
                        NetworkTunnel.load(this@BrowserActivity)
                    )
                ) {
                    Toast.makeText(
                        this@BrowserActivity,
                        "Tunnel belum terverifikasi, popup ditahan dulu",
                        Toast.LENGTH_LONG
                    ).show()
                    return false
                }
                val popupDialog = Dialog(
                    this@BrowserActivity,
                    android.R.style.Theme_Black_NoTitleBar_Fullscreen
                )
                val popupWebView = WebView(this@BrowserActivity)
                fun closePopup() {
                    popupWebViews.remove(popupWebView)
                    popupDialogs.remove(popupWebView)
                    try { popupDialog.dismiss() } catch (_: Exception) {}
                    try { popupWebView.destroy() } catch (_: Exception) {}
                }
                setupWebView(popupWebView, {}, {}, onCloseWindowRequest = { closePopup() })
                val frame = FrameLayout(this@BrowserActivity)
                frame.addView(
                    popupWebView,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                val closeButton = android.widget.Button(this@BrowserActivity).apply {
                    text = "Tutup"
                    setOnClickListener { closePopup() }
                }
                frame.addView(
                    closeButton,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.END
                    ).apply {
                        topMargin = 36
                        rightMargin = 24
                    }
                )
                popupDialog.setContentView(frame)
                popupDialog.setOnDismissListener {
                    if (popupWebViews.remove(popupWebView)) {
                        popupDialogs.remove(popupWebView)
                        try { popupWebView.destroy() } catch (_: Exception) {}
                    }
                }
                popupWebViews.add(popupWebView)
                popupDialogs[popupWebView] = popupDialog
                popupDialog.show()
                val transport = resultMsg?.obj as? WebView.WebViewTransport
                if (transport == null) {
                    closePopup()
                    return false
                }
                transport.webView = popupWebView
                resultMsg?.sendToTarget()
                return true
            }
        }
    }

    /**
     * Jembatan blob chunked. Satu instance dipakai semua WebView
     * (utama/Split/popup) supaya potongan file tidak tercampur;
     * tiap unduhan punya id dan DownloadSink sendiri.
     */
    inner class DownloadJsBridge {
        private val sinks = mutableMapOf<String, DownloadSink>()

        fun begin(fileName: String, mimeType: String): String {
            val id = java.util.UUID.randomUUID().toString()
            val sink = DownloadSink.create(this@BrowserActivity, fileName, mimeType)
            synchronized(sinks) { sinks[id] = sink }
            runOnUiThread {
                Toast.makeText(
                    this@BrowserActivity,
                    "Mengunduh ${sink.fileName}...",
                    Toast.LENGTH_SHORT
                ).show()
            }
            return id
        }

        @JavascriptInterface
        fun chunk(id: String, dataUrl: String) {
            try {
                val sink = synchronized(sinks) { sinks[id] } ?: return
                val b64 = dataUrl.substringAfter("base64,", "")
                if (b64.isNotBlank()) {
                    sink.write(Base64.decode(b64, Base64.DEFAULT))
                }
            } catch (e: Exception) {
                fail(id, e.message ?: "potongan file gagal disimpan")
            }
        }

        @JavascriptInterface
        fun finish(id: String) {
            val sink = synchronized(sinks) { sinks.remove(id) } ?: return
            try {
                val savedName = sink.finish()
                runOnUiThread {
                    Toast.makeText(
                        this@BrowserActivity,
                        "Tersimpan di Download/$savedName",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                sink.abort()
                runOnUiThread {
                    Toast.makeText(
                        this@BrowserActivity,
                        "Gagal simpan file: ${e.message ?: "coba lagi"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        @JavascriptInterface
        fun fail(id: String, msg: String) {
            val sink = synchronized(sinks) { sinks.remove(id) }
            sink?.abort()
            runOnUiThread {
                Toast.makeText(
                    this@BrowserActivity,
                    "Gagal unduh: $msg",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        // Kompatibilitas nama lama bila halaman lama masih memanggil.
        @JavascriptInterface
        fun saveBase64(dataUrl: String, fileName: String, mimeType: String) {
            runOnUiThread { saveDataUrlToDownloads(dataUrl, fileName, mimeType) }
        }

        @JavascriptInterface
        fun onError(msg: String) {
            runOnUiThread {
                Toast.makeText(
                    this@BrowserActivity,
                    "Gagal unduh: $msg",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun saveDataUrlToDownloads(
        dataUrl: String,
        rawName: String,
        fallbackMime: String
    ) {
        uiScope.launch(Dispatchers.IO) {
            var sink: DownloadSink? = null
            try {
                val header = dataUrl.substringAfter("data:", "")
                    .substringBefore(',', "")
                val payload = dataUrl.substringAfter(',', "")
                val mime = header.substringBefore(';').trim()
                    .ifBlank { fallbackMime }
                val createdSink = DownloadSink.create(this@BrowserActivity, rawName, mime)
                sink = createdSink
                if (header.contains("base64", ignoreCase = true)) {
                    // Decode per potongan sejajar 4 karakter supaya
                    // data URL besar tidak jadi satu ByteArray raksasa.
                    val clean = payload.filterNot { it.isWhitespace() }
                    var offset = 0
                    val chunkSize = 256 * 1024
                    while (offset < clean.length) {
                        val end = minOf(offset + chunkSize, clean.length)
                        createdSink.write(
                            Base64.decode(
                                clean.substring(offset, end),
                                Base64.DEFAULT
                            )
                        )
                        offset = end
                    }
                } else {
                    createdSink.write(
                        java.net.URLDecoder.decode(
                            payload,
                            Charsets.UTF_8.name()
                        ).toByteArray(Charsets.UTF_8)
                    )
                }
                val savedName = createdSink.finish()
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@BrowserActivity,
                        "Tersimpan di Download/$savedName",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                sink?.abort()
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@BrowserActivity,
                        "Gagal simpan file: ${e.message ?: "coba lagi"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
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
        popupDialogs.values.toList().forEach {
            try { it.dismiss() } catch (_: Exception) {}
        }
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
        if (!TunnelLock.isLocked()) return
        val awayMs = if (pausedAtMs > 0L) {
            System.currentTimeMillis() - pausedAtMs
        } else Long.MAX_VALUE
        val settings = NetworkTunnel.load(this)
        val routeAlive = when (settings.mode) {
            TunnelMode.SSH ->
                SshTunnel.isRunning.value && SshTunnel.localSocksPort > 0
            TunnelMode.PROXY ->
                settings.proxyHost.isNotBlank() && settings.proxyPort in 1..65535
            TunnelMode.EXTERNAL_VPN -> NetworkTunnel.hasExternalVpn(this)
            TunnelMode.DIRECT -> false
        }
        // Balik dari pemilih file/upload atau jeda singkat dengan
        // rute yang sama masih hidup: jangan bekukan halaman.
        // Loop penjaga tetap verifikasi exit berkala. Pergi lama
        // atau rute berubah = bukti lama dibatalkan seperti biasa.
        val briefReturn = fileChooserActive || awayMs < 60_000L
        if (!briefReturn || !routeAlive ||
            !TunnelGate.isVerifiedFor(this, settings)
        ) {
            TunnelGate.invalidate("aplikasi kembali aktif")
        } else {
            (listOf(mainWebView, splitWebView) + popupWebViews).forEach { wv ->
                try { wv?.onResume() } catch (_: Exception) {}
            }
            try { mainWebView?.resumeTimers() } catch (_: Exception) {}
        }
        pausedAtMs = 0L
        resumeTick++
    }

    override fun onPause() {
        super.onPause()
        pausedAtMs = System.currentTimeMillis()
        // Snapshot di latar belakang tiap jeda supaya sesi login
        // tidak hilang kalau Android mematikan proses. Dipaksa
        // (tanpa debounce) supaya login Google/Gmail yang baru
        // selesai di Split langsung tersimpan; terkunci Mutex dan
        // penjaga akun aktif di CookieVault, tidak memblokir UI.
        snapshotCookiesSoon(force = true)
        if (TunnelLock.isLocked()) {
            // Halaman tidak fetch di latar belakang. DOM/scroll/
            // sesi dipertahankan untuk resume yang nyaman.
            (listOf(mainWebView, splitWebView) + popupWebViews).forEach { wv ->
                try { wv?.onPause() } catch (_: Exception) {}
            }
            freezePool()
            try { mainWebView?.pauseTimers() } catch (_: Exception) {}
        }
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
        popupDialogs.values.toList().forEach {
            try { it.dismiss() } catch (_: Exception) {}
        }
        popupWebViews.toList().forEach {
            try { it.destroy() } catch (_: Exception) {}
        }
        popupWebViews.clear()
        popupDialogs.clear()
        uiScope.cancel()
        super.onDestroy()
    }
}
