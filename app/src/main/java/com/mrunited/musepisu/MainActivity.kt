package com.mrunited.musepisu

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.content.ComponentCallbacks2
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mrunited.musepisu.data.*
import com.mrunited.musepisu.model.*
import com.mrunited.musepisu.ui.*
import com.mrunited.musepisu.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class MainActivity : ComponentActivity() {
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Tekanan memori: kosongkan pool WebView bertahap.
        BrowserActivity.trimPool(level)
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        BrowserActivity.trimPool(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    override fun attachBaseContext(newBase: android.content.Context) {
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
        val vault = CookieVault(this)
        TunnelLock.syncFromPrefs(this)
        val initialState = vault.loadState()
        if (BuildConfig.HAS_LOCK_SWITCH && initialState.lockSwitchSet &&
            initialState.lockSwitchOn != TunnelLock.switchOn()
        ) {
            TunnelLock.setSwitch(this, initialState.lockSwitchOn)
        }
        NetworkTunnel.load(this)
        AppTheme.init(this, initialState.darkMode)
        setContent {
            OnepisuTheme {
                OnepisuDashboard(vault = vault)
            }
        }
    }
}

@Composable
fun OnepisuDashboard(vault: CookieVault) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    var appState by remember { mutableStateOf(vault.loadState()) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedTab by remember { mutableIntStateOf(0) }
    val expandedServices = remember { mutableStateMapOf<String, Boolean>() }

    var netSettings by remember { mutableStateOf(NetworkTunnel.load(context)) }
    var ipStatus by remember { mutableStateOf(IpStatus()) }
    var lastIp by remember { mutableStateOf(NetworkTunnel.loadLastIp(context)) }
    val sshRunning by SshTunnel.isRunning

    // Izin notifikasi Android 13+ untuk penjaga SSH latar belakang.
    // Diminta sekali saat mode SSH dipakai, tidak mengganggu kalau ditolak:
    // tunnel tetap jalan, hanya tanpa notifikasi penjaga.
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    fun requestNotifPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    var showMenuDialog by remember { mutableStateOf(false) }
    var showCommandBoard by remember { mutableStateOf(false) }
    val lockSwitchOn by TunnelLock.switchState
    var showNetworkDialog by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }
    var showAddServiceDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<AccountSlot?>(null) }
    var importCookieTarget by remember { mutableStateOf<AccountSlot?>(null) }
    var menuTargetAccount by remember { mutableStateOf<AccountSlot?>(null) }
    var isSwitching by remember { mutableStateOf(false) }
    var showExportPasswordDialog by remember { mutableStateOf(false) }
    // Password export hanya dipegang di memori sampai pemilih file selesai,
    // lalu langsung dibuang. Tidak pernah disimpan ke disk.
    var pendingExportPassword by remember { mutableStateOf<String?>(null) }
    var pendingImportEncrypted by remember { mutableStateOf<String?>(null) }
    // Plaintext hasil dekripsi / file lama menunggu pilihan user:
    // jaga login HP (default aman) atau pakai sesi Google dari file.
    var pendingImportText by remember { mutableStateOf<String?>(null) }
    var pendingImportWasEncrypted by remember { mutableStateOf(false) }

    fun refreshIp() {
        ipStatus = ipStatus.copy(loading = true, error = null)
        scope.launch {
            ipStatus = if (TunnelLock.isLocked()) {
                TunnelGate.verify(context)
            } else {
                NetworkTunnel.fetchCurrentIp(context)
            }
            lastIp = NetworkTunnel.loadLastIp(context)
        }
    }

    LaunchedEffect(Unit) {
        // v1.4 prewarm: mesin WebView + WebView cadangan siap sejak
        // dashboard dibuka, supaya klik akun langsung menampilkan/
        // memuat halaman tanpa menunggu apa pun.
        // SSH OFF = nol biaya: di sini TIDAK ada auto-start SSH walau
        // pengaturan lama tersimpan mode SSH, tidak ada cek IP,
        // watchdog, timer, inisialisasi tunnel/proxy, atau notifikasi.
        // SSH hanya hidup saat user menyalakannya manual di menu
        // Jaringan; selama mati semua jalur direct.
        AppTheme.init(context, appState.darkMode)
        BrowserActivity.setBatterySaver(appState.batterySaver)
        if (!appState.batterySaver) BrowserActivity.prewarm(context)
        // Preload akun terakhir dipakai di latar belakang (setelah
        // dashboard tampil) supaya klik pertama instan. Hanya bila
        // jalur jaringan sudah pasti, supaya halaman penolakan
        // wilayah tidak nyangkut di pool: direct, SSH sudah
        // terhubung, atau proxy terisi.
        scope.launch {
            delay(800)
            val state = vault.loadState()
            val activeId = state.activeAccountId ?: return@launch
            val account = state.accounts.find { it.id == activeId } ?: return@launch
            val svc = state.services.find { it.id == account.serviceId } ?: return@launch
            val net = NetworkTunnel.load(context)
            val routeReady = if (TunnelLock.isLocked()) {
                TunnelGate.isVerifiedFor(context, net)
            } else when (net.mode) {
                TunnelMode.DIRECT -> true
                TunnelMode.SSH -> SshTunnel.isRunning.value
                TunnelMode.PROXY -> net.proxyHost.isNotBlank() && net.proxyPort > 0
                TunnelMode.EXTERNAL_VPN -> false
            }
            if (routeReady && !state.batterySaver) {
                BrowserActivity.preloadAccount(context, vault, account.id, svc.url)
            }
        }
    }

    fun applyImportResult(result: SyncImportResult, wasEncrypted: Boolean, usedFileGoogleSession: Boolean = false) {
        appState = result.state
        if (BuildConfig.HAS_LOCK_SWITCH && result.state.lockSwitchSet) {
            TunnelLock.setSwitch(context, result.state.lockSwitchOn)
        }
        AppTheme.init(context, result.state.darkMode)
        BrowserActivity.setBatterySaver(result.state.batterySaver)
        // Cookie/pengaturan berubah hasil import: halaman pool lama
        // jangan ditampilkan lagi.
        BrowserActivity.poolClear()
        val net = result.netSettings
        if (net != null) {
            // Pengaturan SSH/proxy dari file langsung diterapkan, sama
            // seperti disimpan dari menu Jaringan.
            NetworkTunnel.save(context, net)
            netSettings = NetworkTunnel.load(context)
            TunnelGate.invalidate("backup baru diimport")
            NetworkTunnel.applyToWebView(context) {}
            if (SshTunnel.isRunning.value) {
                // Putus tunnel lama: pengaturan sudah diganti hasil import,
                // buka akun berikutnya akan connect ulang dengan yang baru.
                SshTunnel.disconnect()
            }
        }
        val msg = when {
            net != null && !wasEncrypted ->
                "Sinkronisasi berhasil diimpor, pengaturan SSH ikut dipulihkan. Perhatian: file lama ini tidak terenkripsi, export ulang dengan password ya."
            net != null ->
                "Sinkronisasi berhasil diimpor, pengaturan SSH ikut dipulihkan!"
            !wasEncrypted ->
                "Sinkronisasi berhasil diimpor. Perhatian: file lama ini tidak terenkripsi, export ulang dengan password ya."
            else -> "Sinkronisasi berhasil diimpor!"
        }
        val finalMsg = if (usedFileGoogleSession)
            "$msg Sesi Google/Gmail dari file dipakai menggantikan sesi lama di HP."
        else msg
        Toast.makeText(context, finalMsg, Toast.LENGTH_LONG).show()
    }

    val exportSyncLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val password = pendingExportPassword
        pendingExportPassword = null
        if (uri != null && password != null) {
            scope.launch {
                try {
                    // Snapshot dulu supaya login Google/Gmail terbaru
                    // ikut ter-export, bukan salinan tersimpan yang basi.
                    val plain = vault.exportSyncJsonFresh(NetworkTunnel.load(context))
                    appState = vault.loadState()
                    val encrypted = withContext(Dispatchers.Default) {
                        SyncCrypto.encrypt(plain, password, SyncCrypto.FORMAT_MUSEPISU)
                    }
                    withContext(Dispatchers.IO) {
                        val out = context.contentResolver.openOutputStream(uri)
                            ?: throw IllegalStateException("file tujuan tidak bisa dibuka")
                        out.use { it.write(encrypted.toByteArray(Charsets.UTF_8)) }
                    }
                    Toast.makeText(
                        context,
                        "Backup terenkripsi berhasil disimpan! Ingat password-nya ya, tanpa password file tidak bisa dibuka.",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (e: Exception) {
                    Toast.makeText(context, "Gagal export, coba lagi ya.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val importSyncLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val text = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.bufferedReader()?.readText() ?: ""
                    }
                    when {
                        text.isBlank() ->
                            Toast.makeText(context, "File kosong atau tidak bisa dibaca.", Toast.LENGTH_LONG).show()
                        SyncCrypto.isEncrypted(text) ->
                            // Minta password dulu lewat dialog; data belum diubah apa pun.
                            pendingImportEncrypted = text
                        else -> {
                            // File plaintext lama tetap bisa diimport;
                            // tanya dulu pilihan sesi Google-nya.
                            pendingImportText = text
                            pendingImportWasEncrypted = false
                        }
                    }
                } catch (e: Exception) {
                    Toast.makeText(context, "File JSON tidak valid.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun updateAndSave(next: AppState) {
        appState = next
        vault.saveState(next)
    }

    // Sentuh-turun pada tombol BUKA: mulai siapkan cookie akun ini
    // selagi jari masih menekan, jadi saat klik lepas halaman bisa
    // langsung tampil. Aman: operasi cookie terserialkan Mutex di
    // CookieVault, dan prepare akun yang sama dua kali tidak merusak
    // apa pun (snapshot akun sebelumnya -> inject akun tujuan).
    fun earlyPrepare(account: AccountSlot) {
        scope.launch {
            try { vault.prepareWebViewForAccount(account.id, emptyList()) } catch (_: Exception) {}
        }
    }

    fun openAccount(account: AccountSlot) {
        val svc = appState.services.find { it.id == account.serviceId } ?: return
        // Preload yang belum masuk pool dibatalkan supaya tidak
        // balapan cookie dengan akun yang sedang dibuka.
        BrowserActivity.cancelPreload()
        isSwitching = true
        scope.launch {
            // v1.4 mode bebas: klik akun = halaman tampil/muat
            // SEKARANG, nol tunggu. SSH hanya dipakai bila user sudah
            // menyalakannya manual (tunnel sedang jalan); SSH mati =
            // direct, tidak ada auto-connect yang mengganggu performa.
            // Proxy manual yang dipilih user dipasang tanpa menunggu.
            if (TunnelLock.isLocked() || BuildConfig.HAS_LOCK_SWITCH || netSettings.mode == TunnelMode.PROXY) {
                // Musepisu45: pasang tunnel/proxy mati dulu. Browser
                // tetap terkunci sampai negara exit terverifikasi.
                NetworkTunnel.applyProxyOverride(context)
            }
            vault.prepareWebViewForAccount(account.id, emptyList())
            appState = vault.loadState()
            isSwitching = false
            val intent = Intent(context, BrowserActivity::class.java).apply {
                putExtra("slot_id", account.id)
                putExtra("slot_name", account.label)
                putExtra("service_url", svc.url)
            }
            context.startActivity(intent)
        }
    }

    fun addSlotForService(service: ServiceDef) {
        val existing = appState.accounts.filter { it.serviceId == service.id }
        if (existing.size >= 100) {
            Toast.makeText(context, "Maksimal 100 slot per layanan", Toast.LENGTH_SHORT).show()
            return
        }
        val nextNum = existing.size + 1
        val newSlot = AccountSlot(
            id = UUID.randomUUID().toString(),
            serviceId = service.id,
            label = "$nextNum ${service.name}",
            visitedOrigins = listOf(service.url)
        )
        updateAndSave(appState.copy(accounts = appState.accounts + newSlot))
        expandedServices[service.id] = true
    }

    if (showCommandBoard && BuildConfig.HAS_COMMAND_BOARD) {
        CommandBoardScreen(
            vault = vault,
            appState = appState,
            onStateChange = { updateAndSave(it) },
            onOpenAccount = { account ->
                showCommandBoard = false
                openAccount(account)
            },
            onClose = {
                showCommandBoard = false
                appState = vault.loadState()
            }
        )
        return
    }

    Surface(modifier = Modifier.fillMaxSize().background(PastelGradient), color = Color.Transparent) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
        ) {
            Spacer(Modifier.height(12.dp))

            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(54.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Brush.verticalGradient(listOf(Color(0xFFFFC9A8), Color(0xFFB9CFF7))))
                ) {
                    Text("M", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.ExtraBold)
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 7.dp, end = 7.dp)
                            .size(8.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(PeachDeep)
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(when { BuildConfig.HAS_COMMAND_BOARD -> "Musepisu55"; TunnelLock.isLocked() -> "Musepisu45"; BuildConfig.IS_SECOND -> "Musepisu 2"; else -> "Musepisu" }, color = TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
                    Text(when { BuildConfig.HAS_COMMAND_BOARD && lockSwitchOn -> "Kunci Luar Negeri ON • Papan Komando"; BuildConfig.HAS_COMMAND_BOARD -> "Papan Komando • Mode Normal"; TunnelLock.isLocked() -> "Locked outside Indonesia • SSH/Proxy/VPN"; else -> "Semua akun Muse • Satu Aplikasi" }, color = AccentBlue, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    Text("v${BuildConfig.VERSION_NAME} • ${appState.accounts.size} slot akun tersimpan", color = TextSecondary, fontSize = 11.sp)
                }
            }

            Spacer(Modifier.height(8.dp))

            // Live IP & Country Indicator Pill
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(CardWhite)
                    .border(
                        1.dp,
                        if (netSettings.mode == TunnelMode.EXTERNAL_VPN ||
                            (netSettings.mode != TunnelMode.DIRECT &&
                                (netSettings.mode == TunnelMode.PROXY || sshRunning))
                        ) Color(0xFF1F9D6B) else BorderSoft,
                        RoundedCornerShape(12.dp)
                    )
                    .clickable { showNetworkDialog = true }
                    .padding(horizontal = 10.dp, vertical = 7.dp)
            ) {
                val modeTag = when (netSettings.mode) {
                    TunnelMode.DIRECT -> "Direct"
                    TunnelMode.SSH -> if (sshRunning) "SSH ON" else "SSH OFF"
                    TunnelMode.PROXY -> "Proxy"
                    TunnelMode.EXTERNAL_VPN -> "VPN Luar"
                }
                val ipLine = when {
                    ipStatus.loading -> "Mengecek IP & negara..."
                    ipStatus.error != null -> "${ipStatus.error} ($modeTag)"
                    ipStatus.ip.isNotBlank() -> "${ipStatus.flag} ${ipStatus.country} • ${ipStatus.ip} ($modeTag)"
                    else -> if (TunnelLock.isLocked()) "Tap to set SSH / Proxy / External VPN ($modeTag)" else "Tap untuk atur SSH / Proxy ($modeTag)"
                }
                Text(
                    text = ipLine,
                    color = if (netSettings.mode != TunnelMode.DIRECT && sshRunning) Color(0xFF1F9D6B) else TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = "Refresh IP",
                    tint = AccentBlue,
                    modifier = Modifier.size(18.dp).clickable { refreshIp() }
                )
            }

            // Kartu IP & zona waktu terakhir: tetap tampil walau SSH mati.
            lastIp?.let { info ->
                Spacer(Modifier.height(8.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(CardWhite)
                        .border(1.dp, BorderSoft, RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    val place = listOf(info.city, info.country)
                        .filter { it.isNotBlank() }.joinToString(", ")
                    Text(
                        text = "IP terakhir: ${info.flag} $place • ${info.ip}",
                        color = TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val detected = if (info.detectedAtMs > 0) {
                        SimpleDateFormat("dd MMM HH:mm", Locale("id", "ID"))
                            .format(Date(info.detectedAtMs))
                    } else "-"
                    Text(
                        text = "Zona waktu: ${info.timezone} • terdeteksi $detected",
                        color = TextSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = when {
                            TunnelLock.isLocked() && TunnelGate.verified.value ->
                                "Verified non-Indonesia exit: pages unlocked."
                            TunnelLock.isLocked() ->
                                "Exit not verified: pages locked, never direct."
                            sshRunning -> "SSH menyala: halaman lewat tunnel."
                            else -> "SSH mati: halaman jalan direct."
                        },
                        color = TextSecondary,
                        fontSize = 11.sp
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            // v1.4.2 Mode Hemat Baterai: yang kita pakai aja yang hidup.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(CardWhite)
                    .border(1.dp, if (appState.batterySaver) Color(0xFF1F9D6B) else BorderSoft, RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 7.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Mode Hemat Baterai", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text(
                        if (appState.batterySaver) "Nyala: hanya akun yang dipakai yang hidup. Pindah tab bisa muat sebentar, baterai lebih awet."
                        else "Mati: tab instan, 4 akun tetap hidup di belakang.",
                        color = TextSecondary, fontSize = 11.sp
                    )
                }
                Switch(
                    checked = appState.batterySaver,
                    onCheckedChange = { on ->
                        updateAndSave(appState.copy(batterySaver = on))
                        BrowserActivity.setBatterySaver(on)
                        Toast.makeText(
                            context,
                            if (on) "Mode Hemat Baterai nyala. Akun lain tidur, sesi tetap aman."
                            else "Mode Hemat Baterai mati. Tab kembali instan.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                )
            }

            Spacer(Modifier.height(10.dp))

            // Mode Gelap: kulit aplikasi saja, halaman web tidak
            // dipaksa gelap. Pastel terang tetap default.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(CardWhite)
                    .border(1.dp, if (appState.darkMode) AccentBlue else BorderSoft, RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 7.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Mode Gelap", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text(
                        if (appState.darkMode) "Nyala: dashboard dan menu gelap, halaman Muse tetap aslinya."
                        else "Mati: pastel terang seperti biasa.",
                        color = TextSecondary, fontSize = 11.sp
                    )
                }
                Switch(
                    checked = appState.darkMode,
                    onCheckedChange = { on ->
                        updateAndSave(
                            appState.copy(darkMode = on, darkModeSet = true)
                        )
                        AppTheme.set(context, on)
                    }
                )
            }

            if (BuildConfig.HAS_LOCK_SWITCH) {
                Spacer(Modifier.height(10.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(CardWhite)
                        .border(1.dp, if (lockSwitchOn) Color(0xFF1F9D6B) else BorderSoft, RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Kunci Luar Negeri", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        Text(
                            if (lockSwitchOn) "ON: hanya SSH/proxy/VPN luar, tidak bisa direct sama sekali."
                            else "OFF: mode normal, semua akun bisa akses direct.",
                            color = TextSecondary, fontSize = 11.sp
                        )
                    }
                    Switch(
                        checked = lockSwitchOn,
                        onCheckedChange = { on ->
                            TunnelLock.setSwitch(context, on)
                            updateAndSave(appState.copy(lockSwitchOn = on, lockSwitchSet = true))
                            netSettings = NetworkTunnel.load(context)
                            // Pengaturan WebView pool (cookie pihak
                            // ketiga/mixed content) mengikuti saklar
                            // saat dibuat: buang pool supaya tidak ada
                            // halaman mode lama yang tampil.
                            BrowserActivity.poolClear()
                            scope.launch {
                                NetworkTunnel.applyProxyOverride(context)
                                if (on) refreshIp()
                            }
                            Toast.makeText(
                                context,
                                if (on) "Kunci Luar Negeri ON. Halaman terkunci sampai exit non-Indonesia terverifikasi."
                                else "Kunci Luar Negeri OFF. Mode normal direct.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    )
                }
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = { showCommandBoard = true },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Default.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Papan Komando", fontWeight = FontWeight.Bold)
                }
            }

            Spacer(Modifier.height(10.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(CardWhite)
                    .border(1.dp, BorderSoft, RoundedCornerShape(16.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                IconButton(onClick = { showMenuDialog = true }) {
                    Icon(Icons.Default.Menu, contentDescription = "Menu", tint = AccentBlue)
                }
                TextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Cari akun atau layanan...", color = TextSecondary, fontSize = 14.sp) },
                    singleLine = true,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                        cursorColor = AccentBlue
                    ),
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = {
                    appState = vault.loadState()
                    Toast.makeText(context, "Data dimuat ulang", Toast.LENGTH_SHORT).show()
                }) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = AccentBlue)
                }
            }

            Spacer(Modifier.height(12.dp))

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val tabs = listOf("Muse", "Akun")
                tabs.forEachIndexed { idx, title ->
                    val selected = selectedTab == idx
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) AccentBlue else CardWhite.copy(alpha = 0.55f))
                            .clickable { selectedTab = idx }
                            .padding(vertical = 10.dp)
                    ) {
                        Text(
                            text = title,
                            color = if (selected) Color.White else TextSecondary,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            if (isSwitching) {
                LinearProgressIndicator(color = AccentBlue, trackColor = CardWhite, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp))
            }

            val query = searchQuery.trim().lowercase()
            if (selectedTab == 0) {
                val targetCat = ServiceCategory.AI
                val filteredServices = appState.services.filter { svc ->
                    svc.category == targetCat && (
                        query.isEmpty() ||
                            svc.name.lowercase().contains(query) ||
                            appState.accounts.any { it.serviceId == svc.id && it.label.lowercase().contains(query) }
                        )
                }

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    items(filteredServices, key = { it.id }) { svc ->
                        val svcAccounts = appState.accounts.filter { it.serviceId == svc.id }
                        val isExpanded = expandedServices[svc.id] ?: true

                        ServiceGroupCard(
                            service = svc,
                            accounts = svcAccounts,
                            isExpanded = isExpanded,
                            onToggleExpand = { expandedServices[svc.id] = !isExpanded },
                            onAddSlot = { addSlotForService(svc) },
                            onOpenAccount = { openAccount(it) },
                            onPressDownAccount = { earlyPrepare(it) },
                            onToggleFavorite = { acc ->
                                updateAndSave(appState.copy(accounts = appState.accounts.map {
                                    if (it.id == acc.id) it.copy(isFavorite = !it.isFavorite) else it
                                }))
                            },
                            onToggleTab = { acc ->
                                updateAndSave(appState.copy(
                                    tabPinsSet = true,
                                    accounts = appState.accounts.map {
                                        if (it.id == acc.id) it.copy(isTabPinned = !it.isTabPinned) else it
                                    }
                                ))
                                Toast.makeText(
                                    context,
                                    if (acc.isTabPinned) "${acc.label} dikeluarkan dari tab" else "${acc.label} masuk tab",
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                            onMoreClick = { menuTargetAccount = it }
                        )
                    }

                }
            } else {
                val allAccounts = appState.accounts
                    .filter { acc ->
                        val svcName = appState.services.find { it.id == acc.serviceId }?.name ?: ""
                        query.isEmpty() || acc.label.lowercase().contains(query) || svcName.lowercase().contains(query)
                    }
                    .sortedByDescending { it.isFavorite }

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = { showExportPasswordDialog = true },
                                border = BorderStroke(1.dp, BorderSoft),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Share, contentDescription = null, tint = AccentBlue, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Export Sync", color = TextPrimary, fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = { importSyncLauncher.launch(arrayOf("application/json", "*/*")) },
                                border = BorderStroke(1.dp, BorderSoft),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null, tint = AccentBlue, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Import Sync", color = TextPrimary, fontSize = 12.sp)
                            }
                        }
                    }

                    val rows = allAccounts.chunked(2)
                    items(rows) { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                            pair.forEach { acc ->
                                val svc = appState.services.find { it.id == acc.serviceId }
                                Box(modifier = Modifier.weight(1f)) {
                                    AccountCard(
                                        account = acc,
                                        badgeColor = Color(svc?.badgeColorHex ?: 0xFF3B82F6),
                                        badgeLetter = svc?.name?.take(1)?.uppercase() ?: "?",
                                        onOpen = { openAccount(acc) },
                                        onPressDown = { earlyPrepare(acc) },
                                        onToggleFav = {
                                            updateAndSave(appState.copy(accounts = appState.accounts.map {
                                                if (it.id == acc.id) it.copy(isFavorite = !it.isFavorite) else it
                                            }))
                                        },
                                        onToggleTab = {
                                            updateAndSave(appState.copy(
                                                tabPinsSet = true,
                                                accounts = appState.accounts.map {
                                                    if (it.id == acc.id) it.copy(isTabPinned = !it.isTabPinned) else it
                                                }
                                            ))
                                        },
                                        onMore = { menuTargetAccount = acc }
                                    )
                                }
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }

    menuTargetAccount?.let { acc ->
        val svc = appState.services.find { it.id == acc.serviceId }
        AlertDialog(
            onDismissRequest = { menuTargetAccount = null },
            containerColor = CardWhite,
            title = { Text(acc.label, color = TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Cookie tersimpan: ${acc.cookies.size} item", color = TextSecondary, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                    TextButton(onClick = { menuTargetAccount = null; renameTarget = acc }) {
                        Icon(Icons.Default.Edit, contentDescription = null, tint = AccentBlue)
                        Spacer(Modifier.width(8.dp))
                        Text("Ubah Nama Slot", color = TextPrimary)
                    }
                    TextButton(onClick = { menuTargetAccount = null; importCookieTarget = acc }) {
                        Icon(Icons.Default.Add, contentDescription = null, tint = AccentBlue)
                        Spacer(Modifier.width(8.dp))
                        Text("Import Cookie (JSON / cookies.txt)", color = TextPrimary)
                    }
                    TextButton(onClick = {
                        val exported = vault.exportAccountCookiesJson(acc)
                        clipboard.setText(AnnotatedString(exported))
                        Toast.makeText(context, "Cookie disalin (${acc.cookies.size} item)", Toast.LENGTH_SHORT).show()
                        menuTargetAccount = null
                    }) {
                        Icon(Icons.Default.Share, contentDescription = null, tint = AccentBlue)
                        Spacer(Modifier.width(8.dp))
                        Text("Export Cookie ke Clipboard", color = TextPrimary)
                    }
                    TextButton(onClick = {
                        BrowserActivity.poolEvict(acc.id)
                        scope.launch {
                            if (appState.activeAccountId == acc.id) vault.clearWebViewSession()
                            val next = appState.accounts.map {
                                if (it.id == acc.id) it.copy(cookies = emptyList(), visitedOrigins = listOfNotNull(svc?.url)) else it
                            }
                            updateAndSave(appState.copy(accounts = next))
                            Toast.makeText(context, "Cookie ${acc.label} direset", Toast.LENGTH_SHORT).show()
                        }
                        menuTargetAccount = null
                    }) {
                        Icon(Icons.Default.Refresh, contentDescription = null, tint = WarmOrange)
                        Spacer(Modifier.width(8.dp))
                        Text("Reset / Bersihkan Sesi", color = WarmOrange)
                    }
                    TextButton(onClick = {
                        BrowserActivity.poolEvict(acc.id)
                        updateAndSave(appState.copy(accounts = appState.accounts.filterNot { it.id == acc.id }))
                        menuTargetAccount = null
                    }) {
                        Icon(Icons.Default.Delete, contentDescription = null, tint = Color(0xFFEF4444))
                        Spacer(Modifier.width(8.dp))
                        Text("Hapus Slot Akun", color = Color(0xFFEF4444))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { menuTargetAccount = null }) { Text("TUTUP", color = AccentBlue) } }
        )
    }

    renameTarget?.let { acc ->
        var newLabel by remember { mutableStateOf(acc.label) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            containerColor = CardWhite,
            title = { Text("Ubah Nama Slot", color = TextPrimary) },
            text = { OutlinedTextField(value = newLabel, onValueChange = { newLabel = it }, label = { Text("Nama Slot") }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = {
                    val trimmed = newLabel.trim()
                    if (trimmed.isNotEmpty()) {
                        updateAndSave(appState.copy(accounts = appState.accounts.map {
                            if (it.id == acc.id) it.copy(label = trimmed) else it
                        }))
                    }
                    renameTarget = null
                }) { Text("SIMPAN", color = AccentBlue) }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("BATAL", color = TextSecondary) } }
        )
    }

    importCookieTarget?.let { acc ->
        val svc = appState.services.find { it.id == acc.serviceId }
        var rawCookie by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { importCookieTarget = null },
            containerColor = CardWhite,
            title = { Text("Import Cookie: ${acc.label}", color = TextPrimary) },
            text = {
                Column {
                    Text("Tempel JSON (Musepisu / EditThisCookie) atau format Netscape cookies.txt:", color = TextSecondary, fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = rawCookie, onValueChange = { rawCookie = it }, placeholder = { Text("[{\"name\":\"...\", \"value\":\"...\"}]") }, minLines = 4, maxLines = 8)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    try {
                        val parsed = vault.parseImportedCookies(rawCookie, svc?.url ?: "https://google.com")
                        if (parsed.isEmpty()) {
                            Toast.makeText(context, "Tidak ada cookie valid ditemukan", Toast.LENGTH_SHORT).show()
                        } else {
                            BrowserActivity.poolEvict(acc.id)
                            val merged = vault.mergeCookieLists(acc.cookies, parsed)
                            val nextAccounts = appState.accounts.map { if (it.id == acc.id) it.copy(cookies = merged) else it }
                            val nextActive = if (appState.activeAccountId == acc.id) null else appState.activeAccountId
                            updateAndSave(appState.copy(accounts = nextAccounts, activeAccountId = nextActive))
                            Toast.makeText(context, "${parsed.size} cookie berhasil diimpor!", Toast.LENGTH_SHORT).show()
                            importCookieTarget = null
                        }
                    } catch (e: Exception) {
                        Toast.makeText(context, "Format salah: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }) { Text("IMPORT", color = AccentBlue) }
            },
            dismissButton = { TextButton(onClick = { importCookieTarget = null }) { Text("BATAL", color = TextSecondary) } }
        )
    }

    if (showExportPasswordDialog) {
        var password by remember { mutableStateOf("") }
        var confirmPassword by remember { mutableStateOf("") }
        var showPassword by remember { mutableStateOf(false) }
        var errorText by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showExportPasswordDialog = false },
            containerColor = CardWhite,
            title = { Text("Export Backup Terenkripsi", color = TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "File backup berisi cookie login dan pengaturan SSH, jadi wajib dikunci password. Password ini dipakai lagi saat import di HP lain. Kalau lupa, file tidak bisa dibuka.",
                        color = TextSecondary, fontSize = 12.sp
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it; errorText = null },
                        label = { Text("Password (minimal 6 karakter)") },
                        singleLine = true,
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        trailingIcon = {
                            TextButton(onClick = { showPassword = !showPassword }) {
                                Text(if (showPassword) "Sembunyi" else "Tampil", color = AccentBlue, fontSize = 12.sp)
                            }
                        }
                    )
                    OutlinedTextField(
                        value = confirmPassword,
                        onValueChange = { confirmPassword = it; errorText = null },
                        label = { Text("Ulangi Password") },
                        singleLine = true,
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                    )
                    errorText?.let { Text(it, color = Color(0xFFEF4444), fontSize = 12.sp) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    when {
                        password.length < 6 -> errorText = "Password minimal 6 karakter."
                        password != confirmPassword -> errorText = "Konfirmasi password tidak sama."
                        else -> {
                            pendingExportPassword = password
                            showExportPasswordDialog = false
                            exportSyncLauncher.launch("musepisu_sync_terenkripsi.json")
                        }
                    }
                }) { Text("LANJUT EXPORT", color = AccentBlue) }
            },
            dismissButton = {
                TextButton(onClick = { showExportPasswordDialog = false }) { Text("BATAL", color = TextSecondary) }
            }
        )
    }

    pendingImportText?.let { importText ->
        var useFileGoogleSession by remember { mutableStateOf(false) }
        var isImporting by remember { mutableStateOf(false) }
        val googleSlotsInFile = remember(importText) { vault.googleSessionSlotCount(importText) }
        AlertDialog(
            onDismissRequest = { if (!isImporting) pendingImportText = null },
            containerColor = CardWhite,
            title = { Text("Import Backup", color = TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (googleSlotsInFile > 0)
                            "File ini membawa sesi Google/Gmail dari $googleSlotsInFile slot. Pilih yang dipakai sesudah import:"
                        else
                            "PERHATIAN: file ini TIDAK membawa sesi Gmail (belum login Gmail di sumbernya). Import tetap jalan untuk Muse; untuk Gmail, login dulu di Split desktop sampai masuk inbox, lalu export ulang.",
                        color = if (googleSlotsInFile > 0) TextSecondary else Color(0xFFEF4444),
                        fontSize = 12.sp
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                            .clickable { useFileGoogleSession = false }
                    ) {
                        RadioButton(
                            selected = !useFileGoogleSession,
                            onClick = { useFileGoogleSession = false }
                        )
                        Column {
                            Text("Jaga login HP sekarang (aman)", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            Text(
                                "Login yang sudah ada di HP tidak ditimpa. File hanya mengisi yang kosong.",
                                color = TextSecondary, fontSize = 11.sp
                            )
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                            .clickable { useFileGoogleSession = true }
                    ) {
                        RadioButton(
                            selected = useFileGoogleSession,
                            onClick = { useFileGoogleSession = true }
                        )
                        Column {
                            Text("Pakai sesi Google/Gmail dari file", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            Text(
                                "Sesi Google/Gmail lama di HP diganti punya file. Pilih ini bila Gmail di HP minta login ulang padahal di file (mis. dari desktop) sudah login. Akun Muse tidak berubah.",
                                color = TextSecondary, fontSize = 11.sp
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !isImporting,
                    onClick = {
                        isImporting = true
                        scope.launch {
                            try {
                                val result = vault.importSyncFresh(importText, useFileGoogleSession)
                                val wasEncrypted = pendingImportWasEncrypted
                                pendingImportText = null
                                applyImportResult(result, wasEncrypted, useFileGoogleSession)
                            } catch (e: Exception) {
                                isImporting = false
                                Toast.makeText(context, "Import gagal, file tidak valid.", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                ) { Text(if (isImporting) "MENGIMPORT..." else "IMPORT", color = AccentBlue) }
            },
            dismissButton = {
                TextButton(
                    enabled = !isImporting,
                    onClick = { pendingImportText = null }
                ) { Text("BATAL", color = TextSecondary) }
            }
        )
    }

    pendingImportEncrypted?.let { encryptedText ->
        var password by remember { mutableStateOf("") }
        var showPassword by remember { mutableStateOf(false) }
        var errorText by remember { mutableStateOf<String?>(null) }
        var isDecrypting by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!isDecrypting) pendingImportEncrypted = null },
            containerColor = CardWhite,
            title = { Text("Import Backup Terenkripsi", color = TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "File ini terkunci password. Masukkan password yang dipakai saat export.",
                        color = TextSecondary, fontSize = 12.sp
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it; errorText = null },
                        label = { Text("Password Backup") },
                        singleLine = true,
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        trailingIcon = {
                            TextButton(onClick = { showPassword = !showPassword }) {
                                Text(if (showPassword) "Sembunyi" else "Tampil", color = AccentBlue, fontSize = 12.sp)
                            }
                        }
                    )
                    errorText?.let { Text(it, color = Color(0xFFEF4444), fontSize = 12.sp) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !isDecrypting,
                    onClick = {
                        isDecrypting = true
                        scope.launch {
                            try {
                                val plain = withContext(Dispatchers.Default) {
                                    SyncCrypto.decrypt(encryptedText, password)
                                }
                                pendingImportEncrypted = null
                                pendingImportText = plain
                                pendingImportWasEncrypted = true
                            } catch (e: Exception) {
                                // Password salah / file rusak: tidak ada data yang diubah.
                                errorText = "Password salah atau file rusak."
                                isDecrypting = false
                            }
                        }
                    }
                ) { Text(if (isDecrypting) "MEMBUKA..." else "IMPORT", color = AccentBlue) }
            },
            dismissButton = {
                TextButton(
                    enabled = !isDecrypting,
                    onClick = { pendingImportEncrypted = null }
                ) { Text("BATAL", color = TextSecondary) }
            }
        )
    }

    if (showAddServiceDialog) {
        var name by remember { mutableStateOf("") }
        var url by remember { mutableStateOf("https://") }
        var cat by remember { mutableStateOf(ServiceCategory.AI) }
        AlertDialog(
            onDismissRequest = { showAddServiceDialog = false },
            containerColor = CardWhite,
            title = { Text("Tambah Layanan Custom", color = TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Nama Layanan") }, singleLine = true)
                    OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("URL Web / Localhost") }, singleLine = true)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = cat == ServiceCategory.AI, onClick = { cat = ServiceCategory.AI }, label = { Text("AI") })
                        FilterChip(selected = cat == ServiceCategory.SOCIAL, onClick = { cat = ServiceCategory.SOCIAL }, label = { Text("Sosial & Mail") })
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val cleanName = name.trim()
                    val cleanUrl = url.trim().let { if (!it.startsWith("http://") && !it.startsWith("https://")) "https://$it" else it }
                    if (cleanName.isNotEmpty() && cleanUrl.length > 8) {
                        val svc = ServiceDef("custom_${UUID.randomUUID().toString().take(8)}", cleanName, cleanUrl, cat, 0xFFF59E0B, true)
                        val slot = AccountSlot(serviceId = svc.id, label = "1 $cleanName", visitedOrigins = listOf(cleanUrl))
                        updateAndSave(appState.copy(services = appState.services + svc, accounts = appState.accounts + slot))
                        showAddServiceDialog = false
                    }
                }) { Text("TAMBAH", color = AccentBlue) }
            },
            dismissButton = { TextButton(onClick = { showAddServiceDialog = false }) { Text("BATAL", color = TextSecondary) } }
        )
    }

    if (showMenuDialog) {
        AlertDialog(
            onDismissRequest = { showMenuDialog = false },
            containerColor = CardWhite,
            title = { Text("Menu Musepisu", color = TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    TextButton(onClick = { showMenuDialog = false; showNetworkDialog = true }) {
                        Icon(Icons.Default.Lock, contentDescription = null, tint = AccentBlue)
                        Spacer(Modifier.width(8.dp))
                        Text("Jaringan: SSH Gratis & Proxy", color = TextPrimary)
                    }
                    if (BuildConfig.HAS_COMMAND_BOARD) {
                        TextButton(onClick = { showMenuDialog = false; showCommandBoard = true }) {
                            Icon(Icons.Default.Send, contentDescription = null, tint = AccentBlue)
                            Spacer(Modifier.width(8.dp))
                            Text("Papan Komando", color = TextPrimary)
                        }
                    }
                    TextButton(onClick = { showMenuDialog = false; showAddServiceDialog = true }) {
                        Icon(Icons.Default.Add, contentDescription = null, tint = AccentBlue)
                        Spacer(Modifier.width(8.dp))
                        Text("Tambah Layanan / URL Custom", color = TextPrimary)
                    }
                    TextButton(onClick = { showMenuDialog = false; showExportPasswordDialog = true }) {
                        Icon(Icons.Default.Share, contentDescription = null, tint = AccentBlue)
                        Spacer(Modifier.width(8.dp))
                        Text("Export Backup Sync (JSON)", color = TextPrimary)
                    }
                    TextButton(onClick = { showMenuDialog = false; importSyncLauncher.launch(arrayOf("application/json", "*/*")) }) {
                        Icon(Icons.Default.Add, contentDescription = null, tint = AccentBlue)
                        Spacer(Modifier.width(8.dp))
                        Text("Import Backup Sync (JSON)", color = TextPrimary)
                    }
                    TextButton(onClick = { showMenuDialog = false; showAboutDialog = true }) {
                        Icon(Icons.Default.Info, contentDescription = null, tint = AccentBlue)
                        Spacer(Modifier.width(8.dp))
                        Text("Panduan & Tentang Aplikasi", color = TextPrimary)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showMenuDialog = false }) { Text("TUTUP", color = AccentBlue) } }
        )
    }

    if (showNetworkDialog) {
        NetworkTunnelDialog(
            initial = netSettings,
            ipStatus = ipStatus,
            onDismiss = { showNetworkDialog = false },
            onSave = { next ->
                NetworkTunnel.save(context, next)
                netSettings = NetworkTunnel.load(context)
                if (next.mode != TunnelMode.SSH && SshTunnel.isRunning.value) {
                    SshTunnel.disconnect()
                }
                // Jalur jaringan berubah: halaman pool lama (dimuat
                // lewat jalur lama) jangan ditampilkan lagi.
                BrowserActivity.poolClear()
                NetworkTunnel.applyToWebView(context) {}
                showNetworkDialog = false
            },
            onConnectSsh = { next ->
                NetworkTunnel.save(context, next)
                netSettings = NetworkTunnel.load(context)
                BrowserActivity.poolClear()
                scope.launch {
                    requestNotifPermissionIfNeeded()
                    val (ok, msg) = SshTunnel.connect(netSettings, context)
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    if (ok) refreshIp()
                }
            },
            onDisconnectSsh = {
                // Matikan SSH = semua berhenti bersih: tunnel tutup,
                // foreground service stop, proxy override dibersihkan
                // (di dalam SshTunnel.disconnect).
                SshTunnel.disconnect()
                BrowserActivity.poolClear()
            },
            onRefreshIp = { next ->
                NetworkTunnel.save(context, next)
                netSettings = NetworkTunnel.load(context)
                refreshIp()
            }
        )
    }

    if (showAboutDialog) AboutOnepisuDialog(onDismiss = { showAboutDialog = false })
}
