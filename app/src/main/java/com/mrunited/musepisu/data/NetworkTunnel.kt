package com.mrunited.musepisu.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.widget.Toast
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.mrunited.musepisu.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.Base64
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Saklar kunci runtime.
 * - Musepisu45: selalu terkunci (IS_TUNNEL_ONLY).
 * - Musepisu55: saklar "Kunci Luar Negeri". ON = persis Musepisu45
 *   (SSH/proxy/VPN eksternal saja, tanpa direct sama sekali,
 *   fail-closed). OFF = mode normal seperti Musepisu 1/2 (direct
 *   bebas, SSH/proxy manual opsional, tanpa blocker).
 * - Musepisu 1/2: tidak pernah terkunci.
 * Default Musepisu55 OFF supaya pertama dibuka langsung bisa dipakai.
 */
object TunnelLock {
    private const val PREF = "musepisu_net"
    private const val KEY = "lockSwitchOn"
    @Volatile private var switchOn: Boolean = false
    @Volatile private var generation: Long = 0L
    val switchState = mutableStateOf(false)

    fun isLocked(): Boolean =
        BuildConfig.IS_TUNNEL_ONLY || (BuildConfig.HAS_LOCK_SWITCH && switchOn)

    /** Baca saklar langsung dari prefs (attachBaseContext, sebelum
     *  state runtime sempat disinkronkan). */
    fun isLocked(context: Context): Boolean {
        if (BuildConfig.IS_TUNNEL_ONLY) return true
        if (!BuildConfig.HAS_LOCK_SWITCH) return false
        return try {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getBoolean(KEY, false)
        } catch (_: Exception) { switchOn }
    }

    fun switchOn(): Boolean = switchOn
    fun generationSnapshot(): Long = generation

    fun syncFromPrefs(context: Context) {
        if (!BuildConfig.HAS_LOCK_SWITCH) return
        val on = try {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getBoolean(KEY, false)
        } catch (_: Exception) { false }
        if (on != switchOn) {
            switchOn = on
            switchState.value = on
            generation++
        }
    }

    /** Ubah saklar. Pemanggil wajib applyProxyOverride sesudahnya;
     *  ON membatalkan bukti lama (freeze + verifikasi ulang),
     *  OFF membuka direct dan mencairkan halaman. */
    fun setSwitch(context: Context, on: Boolean) {
        if (!BuildConfig.HAS_LOCK_SWITCH) return
        switchOn = on
        switchState.value = on
        generation++
        try {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY, on).apply()
        } catch (_: Exception) {}
        TunnelGate.invalidate(
            if (on) "Kunci Luar Negeri dinyalakan" else "Kunci Luar Negeri dimatikan"
        )
    }
}

enum class TunnelMode(val label: String) {
    DIRECT("Direct / VPN"),
    SSH("SSH Gratis"),
    PROXY("Proxy Manual"),
    EXTERNAL_VPN("VPN Eksternal")
}

data class NetSettings(
    val mode: TunnelMode = TunnelMode.DIRECT,
    val proxyType: String = "SOCKS5",
    val proxyHost: String = "127.0.0.1",
    val proxyPort: Int = 1080,
    val proxyUser: String = "",
    val proxyPass: String = "",
    val sshHost: String = "",
    val sshPort: Int = 22,
    val sshUser: String = "",
    val sshPass: String = "",
    // Musepisu 1/2 tetap mode bebas v1.4. Musepisu45 memakai field
    // yang sama untuk gerbang terkunci luar Indonesia. Format backup
    // tidak berubah; nilai dinormalkan menurut flavor saat dibaca.
    val strictLock: Boolean = TunnelLock.isLocked(),
    val blockIdForMuse: Boolean = TunnelLock.isLocked(),
    val allowThirdPartyCookies: Boolean = !TunnelLock.isLocked()
)

data class IpStatus(
    val ip: String = "",
    val country: String = "",
    val countryCode: String = "",
    val flag: String = "🌐",
    val city: String = "",
    val timezone: String = "",
    val timezoneOffsetMinutes: Int? = null,
    val loading: Boolean = false,
    val error: String? = null
)

// IP terakhir yang berhasil terdeteksi, ditampilkan di dashboard
// sebagai info saja (v1.4: tidak ada lagi penguncian zona waktu).
data class LastIpInfo(
    val ip: String,
    val country: String,
    val countryCode: String,
    val flag: String,
    val city: String,
    val timezone: String,
    val detectedAtMs: Long
)

object SshTunnel {
    val isRunning = mutableStateOf(false)
    val isConnecting = mutableStateOf(false)
    val statusText = mutableStateOf("Terputus")

    @Volatile
    var localSocksPort: Int = 0
        private set

    @Volatile
    private var session: Session? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    private val pool = Executors.newCachedThreadPool()

    // Anti-DC: ingat pengaturan + konteks terakhir supaya bisa sambung
    // ulang otomatis dan menjaga foreground service tetap jalan.
    @Volatile private var appContext: Context? = null
    @Volatile private var lastSettings: NetSettings? = null
    @Volatile private var manualDisconnect = true
    @Volatile private var reconnecting = false
    @Volatile private var reconnectGeneration: Long = 0L

    fun isReconnecting(): Boolean = reconnecting

    suspend fun connect(settings: NetSettings, context: Context? = null): Pair<Boolean, String> {
        if (context != null) appContext = context.applicationContext
        TunnelGate.invalidate("SSH sedang disambungkan ulang")
        lastSettings = NetworkTunnel.normalizeSettings(settings)
        manualDisconnect = false
        // Sambungan manual membatalkan loop reconnect lama supaya
        // tidak ada dua percobaan SSH balapan.
        reconnectGeneration++
        reconnecting = false
        return connectInternal(lastSettings!!)
    }

    private suspend fun connectInternal(settings: NetSettings): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        disconnectInternal()
        if (settings.sshHost.isBlank() || settings.sshUser.isBlank()) {
            return@withContext false to "Host & Username SSH wajib diisi"
        }
        isConnecting.value = true
        statusText.value = "Menghubungkan ke ${settings.sshHost}..."
        try {
            val jsch = JSch()
            val sess = jsch.getSession(settings.sshUser.trim(), settings.sshHost.trim(), settings.sshPort)
            sess.setPassword(settings.sshPass)
            sess.setConfig("StrictHostKeyChecking", "no")
            sess.setConfig("PreferredAuthentications", "password,keyboard-interactive")
            sess.serverAliveInterval = 5000
            sess.serverAliveCountMax = 2
            sess.timeout = 12000
            sess.connect(12000)

            val ss = ServerSocket(0, 128, InetAddress.getByName("127.0.0.1"))
            localSocksPort = ss.localPort
            session = sess
            serverSocket = ss
            isRunning.value = true
            isConnecting.value = false
            statusText.value = "Terhubung (127.0.0.1:$localSocksPort)"

            pool.execute { acceptLoop(ss, sess) }
            pool.execute { monitorLoop(ss, sess) }
            // Jaga proses tetap hidup di latar belakang (anti dibunuh Android).
            appContext?.let { ctx ->
                TunnelKeepAliveService.start(ctx, "SSH terhubung • ${settings.sshHost.trim()}")
                // Port SOCKS lokal bisa berubah tiap connect. Di
                // Musepisu45 ini hanya memasang proxy; halaman tetap
                // terkunci sampai TunnelGate memverifikasi negara IP.
                NetworkTunnel.applyToWebView(ctx) {}
            }
            true to "SSH Terhubung!"
        } catch (e: Exception) {
            disconnectInternal()
            val msg = e.message ?: "Gagal terhubung ke SSH"
            statusText.value = "Gagal: $msg"
            false to msg
        }
    }

    fun disconnect() {
        TunnelGate.invalidate("SSH diputus")
        // Putus manual oleh user: jangan sambung ulang otomatis.
        manualDisconnect = true
        reconnectGeneration++
        reconnecting = false
        disconnectInternal()
        statusText.value = "Terputus"
        appContext?.let { ctx ->
            TunnelKeepAliveService.stop(ctx)
            // Musepisu 1/2 kembali direct. Musepisu45 dipasang proxy
            // mati (fail-closed), tidak pernah direct.
            NetworkTunnel.applyToWebView(ctx) {}
        }
    }

    // Pantau sesi SSH: kalau server memutus diam-diam, tutup socket lokal
    // supaya acceptLoop keluar dan reconnect otomatis terpicu.
    private fun monitorLoop(ss: ServerSocket, sess: Session) {
        var ticks = 0
        while (!ss.isClosed && isRunning.value) {
            try { Thread.sleep(2_000) } catch (_: Exception) { break }
            ticks++
            // Keepalive aktif tiap ~6 detik: server mati terdeteksi jauh
            // lebih cepat daripada menunggu timeout TCP.
            if (ticks % 3 == 0) {
                try { sess.sendKeepAliveMsg() } catch (_: Exception) {
                    try { ss.close() } catch (_: Exception) {}
                    break
                }
            }
            if (!sess.isConnected) {
                try { ss.close() } catch (_: Exception) {}
                break
            }
        }
    }

    // Sambung ulang otomatis cepat dengan jeda bertahap kalau putus
    // bukan karena user: 1, 2, 4, 8, 15, lalu 30 detik. Sesudah itu
    // Browser tetap mencoba berkala selama halaman terkunci.
    private fun scheduleReconnect() {
        val settings = lastSettings ?: return
        if (manualDisconnect || reconnecting) return
        if (settings.sshHost.isBlank() || settings.sshUser.isBlank()) return
        reconnecting = true
        val generation = ++reconnectGeneration
        pool.execute {
            val delaysSec = listOf(1, 2, 4, 8, 15, 30, 30, 30)
            var restored = false
            for ((index, waitSec) in delaysSec.withIndex()) {
                if (manualDisconnect || generation != reconnectGeneration) break
                appContext?.let {
                    TunnelKeepAliveService.start(it, "SSH terputus, menyambung ulang...")
                }
                var remaining = waitSec
                while (remaining > 0) {
                    if (manualDisconnect || generation != reconnectGeneration) break
                    statusText.value =
                        "SSH terputus, menyambung ulang dalam $remaining detik (percobaan ${index + 1}/${delaysSec.size})..."
                    try { Thread.sleep(1_000L) } catch (_: Exception) { break }
                    remaining--
                }
                if (manualDisconnect || generation != reconnectGeneration) break
                statusText.value = "Menyambung ulang SSH (percobaan ${index + 1}/${delaysSec.size})..."
                val (ok, _) = kotlinx.coroutines.runBlocking { connectInternal(settings) }
                if (ok) { restored = true; break }
            }
            if (generation == reconnectGeneration) reconnecting = false
            if (!restored && !manualDisconnect && generation == reconnectGeneration) {
                statusText.value = if (TunnelLock.isLocked())
                    "SSH terputus, sambung ulang gagal. Halaman tetap terkunci; hubungkan manual di menu Jaringan."
                else
                    "SSH terputus, sambung ulang gagal. Halaman jalan direct; hubungkan manual di menu Jaringan."
                appContext?.let { ctx ->
                    TunnelKeepAliveService.stop(ctx)
                    NetworkTunnel.applyToWebView(ctx) {}
                }
            }
        }
    }

    private fun disconnectInternal() {
        isRunning.value = false
        isConnecting.value = false
        localSocksPort = 0
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        try { session?.disconnect() } catch (_: Exception) {}
        session = null
    }

    private fun acceptLoop(ss: ServerSocket, sess: Session) {
        while (!ss.isClosed && sess.isConnected) {
            try {
                val client = ss.accept()
                pool.execute { handleSocks5(client, sess) }
            } catch (_: Exception) {
                break
            }
        }
        if (isRunning.value) {
            TunnelGate.invalidate("Tunnel SSH terputus")
            isRunning.value = false
            localSocksPort = 0
            statusText.value = "Koneksi SSH terputus, menyambung ulang..."
            // Musepisu 1/2 dialihkan direct selagi reconnect.
            // Musepisu45 applyToWebView memasang proxy mati dan
            // BrowserActivity mengosongkan halaman (fail-closed).
            appContext?.let { NetworkTunnel.applyToWebView(it) {} }
            scheduleReconnect()
        }
    }

    private fun handleSocks5(client: Socket, sess: Session) {
        var channel: ChannelDirectTCPIP? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = 12000
            val inp = DataInputStream(client.getInputStream())
            val out = client.getOutputStream()

            // Greeting
            val ver = inp.readUnsignedByte()
            if (ver != 5) return
            val nMethods = inp.readUnsignedByte()
            val methods = ByteArray(nMethods)
            inp.readFully(methods)
            out.write(byteArrayOf(5, 0))
            out.flush()

            // Request
            val rVer = inp.readUnsignedByte()
            val cmd = inp.readUnsignedByte()
            inp.readUnsignedByte() // rsv
            val atyp = inp.readUnsignedByte()
            if (rVer != 5 || cmd != 1) {
                out.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0))
                out.flush()
                return
            }

            val destHost = when (atyp) {
                1 -> {
                    val b = ByteArray(4)
                    inp.readFully(b)
                    InetAddress.getByAddress(b).hostAddress ?: ""
                }
                3 -> {
                    val len = inp.readUnsignedByte()
                    val b = ByteArray(len)
                    inp.readFully(b)
                    String(b, Charsets.UTF_8)
                }
                4 -> {
                    val b = ByteArray(16)
                    inp.readFully(b)
                    InetAddress.getByAddress(b).hostAddress ?: ""
                }
                else -> return
            }
            val destPort = inp.readUnsignedShort()

            channel = sess.openChannel("direct-tcpip") as ChannelDirectTCPIP
            channel.setHost(destHost)
            channel.setPort(destPort)
            val chIn = channel.inputStream
            val chOut = channel.outputStream
            channel.connect(12000)

            client.soTimeout = 0
            out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            out.flush()

            val t = pool.submit { pipeStream(inp, chOut) }
            pipeStream(chIn, out)
            try { t.get() } catch (_: Exception) {}
        } catch (_: Exception) {
        } finally {
            try { channel?.disconnect() } catch (_: Exception) {}
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun pipeStream(src: InputStream, dst: OutputStream) {
        val buf = ByteArray(32768)
        try {
            while (true) {
                val n = src.read(buf)
                if (n <= 0) break
                dst.write(buf, 0, n)
                dst.flush()
            }
        } catch (_: Exception) {
        } finally {
            try { dst.close() } catch (_: Exception) {}
        }
    }
}

/**
 * Gerbang khusus Musepisu45. Terverifikasi hanya sesudah:
 * 1) SSH/proxy override terpasang tanpa DIRECT, atau VPN eksternal
 *    terdeteksi sebagai transport aktif Android,
 * 2) cek IP lewat rute itu menghasilkan negara + timezone != ID.
 * Mode VPN eksternal baru membersihkan ProxyController override
 * sesudah bukti itu lolos, supaya WebView memakai VPN sistem.
 * Setiap putus/reconnect/ganti jaringan/resume menginvalidate bukti.
 */
object TunnelGate {
    val verified = mutableStateOf(false)
    val checking = mutableStateOf(false)
    val statusText = mutableStateOf("Locked: tunnel not verified")
    val verifiedExit = mutableStateOf<IpStatus?>(null)
    @Volatile private var verifiedKey: String = ""
    @Volatile private var generation: Long = 0L

    fun invalidate(reason: String = "Tunnel perlu diverifikasi ulang") {
        // Bukti lama selalu dibuang, juga saat saklar 55 dimatikan:
        // menyalakan lagi tidak boleh memakai bukti basi.
        generation++
        verifiedKey = ""
        verified.value = false
        verifiedExit.value = null
        statusText.value = if (TunnelLock.isLocked()) "Locked: $reason" else reason
    }

    fun isVerifiedFor(settings: NetSettings): Boolean {
        if (!TunnelLock.isLocked()) return true
        val s = NetworkTunnel.normalizeSettings(settings)
        if (!verified.value || verifiedKey != NetworkTunnel.routeKey(s)) return false
        return when (s.mode) {
            TunnelMode.SSH -> SshTunnel.isRunning.value && SshTunnel.localSocksPort > 0
            TunnelMode.PROXY -> s.proxyHost.isNotBlank() && s.proxyPort in 1..65535
            // Tanpa Context, bukti VPN hanya sah bersama callback
            // invalidate + pemeriksaan transport di Browser/Main.
            TunnelMode.EXTERNAL_VPN -> true
            TunnelMode.DIRECT -> false
        }
    }

    fun isVerifiedFor(context: Context, settings: NetSettings): Boolean {
        if (!isVerifiedFor(settings)) return false
        val s = NetworkTunnel.normalizeSettings(settings)
        return s.mode != TunnelMode.EXTERNAL_VPN ||
            NetworkTunnel.hasExternalVpn(context)
    }

    /** Snapshot generasi bukti untuk unduhan native: putus/ganti
     *  jaringan menaikkan generasi, unduhan wajib gagal (fail-closed),
     *  tidak boleh lanjut lewat rute lain. */
    fun generationSnapshot(): Long = generation

    suspend fun verify(context: Context): IpStatus {
        if (!TunnelLock.isLocked()) return NetworkTunnel.fetchCurrentIp(context)
        val ctx = context.applicationContext
        NetworkTunnel.ensureNetworkWatch(ctx)
        checking.value = true
        try {
            var settings = NetworkTunnel.load(ctx)
            statusText.value = when (settings.mode) {
                TunnelMode.SSH -> "Connecting SSH..."
                TunnelMode.PROXY -> "Installing proxy..."
                TunnelMode.EXTERNAL_VPN -> "Checking external VPN..."
                TunnelMode.DIRECT -> "Direct mode is unavailable"
            }
            if (settings.mode == TunnelMode.EXTERNAL_VPN &&
                !NetworkTunnel.hasExternalVpn(ctx)
            ) {
                // Jangan cek IP sama sekali tanpa transport VPN:
                // cek itu sendiri akan keluar lewat IP asli.
                NetworkTunnel.installDeadProxyOverride(ctx)
                val err = IpStatus(
                    error = "External VPN is off. Turn on your VPN app first."
                )
                invalidate("external VPN is off")
                statusText.value = "Locked: ${err.error}"
                return err
            }
            if (settings.mode == TunnelMode.SSH && !SshTunnel.isRunning.value) {
                if (SshTunnel.isReconnecting()) {
                    val err = IpStatus(error = "SSH sedang menyambung ulang")
                    statusText.value = "Locked: ${SshTunnel.statusText.value}"
                    return err
                }
                if (settings.sshHost.isBlank() || settings.sshUser.isBlank()) {
                    val err = IpStatus(error = "Enter SSH host and username first")
                    statusText.value = "Locked: ${err.error}"
                    return err
                }
                val (ok, msg) = SshTunnel.connect(settings, ctx)
                if (!ok) {
                    val err = IpStatus(error = msg)
                    statusText.value = "Locked: SSH failed ($msg)"
                    return err
                }
                settings = NetworkTunnel.load(ctx)
            }
            if (settings.mode == TunnelMode.PROXY &&
                (settings.proxyHost.isBlank() || settings.proxyPort !in 1..65535)
            ) {
                val err = IpStatus(error = "Enter a valid proxy host and port")
                statusText.value = "Locked: ${err.error}"
                return err
            }
            // VPN eksternal yang belum terverifikasi tetap dipasangi
            // proxy mati untuk WebView selagi cek IP Java berjalan
            // lewat rute sistem/VPN. Override baru dibersihkan
            // sesudah negara + timezone terbukti non-Indonesia.
            // Verifikasi berkala yang sudah unlocked tidak diputus.
            val overrideReady = if (settings.mode == TunnelMode.EXTERNAL_VPN) {
                if (verified.value && verifiedKey == NetworkTunnel.routeKey(settings)) {
                    true
                } else {
                    NetworkTunnel.installDeadProxyOverride(ctx)
                }
            } else {
                NetworkTunnel.applyProxyOverride(ctx)
            }
            if (!overrideReady) {
                val err = IpStatus(error = "This WebView does not support Proxy Override")
                statusText.value = "Locked: ${err.error}"
                return err
            }
            statusText.value = if (settings.mode == TunnelMode.EXTERNAL_VPN) {
                "Checking exit country and timezone through external VPN..."
            } else {
                "Checking exit country and timezone through tunnel..."
            }
            val generationBeforeIpCheck = generation
            val ip = NetworkTunnel.fetchCurrentIp(ctx, forceFresh = true)
            val cc = ip.countryCode.trim().uppercase()
            if (ip.error != null || ip.ip.isBlank() || cc.isBlank()) {
                invalidate("exit IP check through tunnel failed")
                if (settings.mode == TunnelMode.EXTERNAL_VPN) {
                    NetworkTunnel.installDeadProxyOverride(ctx)
                }
                return if (ip.error != null) ip else IpStatus(error = "Tunnel exit country was not readable")
            }
            if (cc == "ID") {
                invalidate("tunnel exit is still Indonesia")
                if (settings.mode == TunnelMode.EXTERNAL_VPN) {
                    NetworkTunnel.installDeadProxyOverride(ctx)
                }
                return ip.copy(error = "Tunnel exit is still Indonesia (${ip.ip})")
            }
            val exitTimezone = ip.timezone.trim()
            val indonesianZones = setOf(
                "Asia/Jakarta", "Asia/Pontianak", "Asia/Makassar", "Asia/Jayapura"
            )
            if (exitTimezone.isBlank() || exitTimezone in indonesianZones ||
                exitTimezone !in java.util.TimeZone.getAvailableIDs()
            ) {
                invalidate("exit timezone missing or Indonesian")
                if (settings.mode == TunnelMode.EXTERNAL_VPN) {
                    NetworkTunnel.installDeadProxyOverride(ctx)
                }
                return ip.copy(error = "Exit timezone missing or Indonesian: $exitTimezone")
            }
            val offsetMinutes = ip.timezoneOffsetMinutes
                ?: NetworkTunnel.timezoneOffsetMinutes(exitTimezone)
            val verifiedIp = ip.copy(timezoneOffsetMinutes = offsetMinutes)
            // Bukti hanya sah bila tidak ada putus/ganti jaringan
            // selama pemeriksaan berlangsung.
            if (generation != generationBeforeIpCheck) {
                // Putus/ganti jaringan selama cek IP membatalkan hasil.
                invalidate("network changed during verification")
                if (settings.mode == TunnelMode.EXTERNAL_VPN) {
                    NetworkTunnel.installDeadProxyOverride(ctx)
                }
                return IpStatus(error = "Network changed during verification")
            }
            if (settings.mode == TunnelMode.EXTERNAL_VPN &&
                !NetworkTunnel.hasExternalVpn(ctx)
            ) {
                invalidate("external VPN disconnected during verification")
                NetworkTunnel.installDeadProxyOverride(ctx)
                return IpStatus(error = "External VPN disconnected during verification")
            }
            verifiedKey = NetworkTunnel.routeKey(settings)
            verifiedExit.value = verifiedIp
            verified.value = true
            if (settings.mode == TunnelMode.EXTERNAL_VPN &&
                !NetworkTunnel.applyProxyOverride(ctx)
            ) {
                // Tanpa Proxy Override tidak ada rem fail-closed
                // saat VPN eksternal putus: jangan unlock.
                invalidate("Proxy Override unavailable for external VPN lock")
                NetworkTunnel.installDeadProxyOverride(ctx)
                return IpStatus(error = "This WebView does not support Proxy Override")
            }
            statusText.value =
                "Unlocked: ${verifiedIp.flag} ${verifiedIp.country} • ${verifiedIp.ip} • $exitTimezone"
            return verifiedIp
        } finally {
            checking.value = false
        }
    }
    fun localeForCountry(code: String): String = when (code.trim().uppercase()) {
        "SG" -> "en-SG"; "US" -> "en-US"; "CA" -> "en-CA"; "GB", "UK" -> "en-GB"
        "AU" -> "en-AU"; "NZ" -> "en-NZ"; "DE" -> "de-DE"; "NL" -> "nl-NL"
        "FR" -> "fr-FR"; "JP" -> "ja-JP"; "KR" -> "ko-KR"; "HK" -> "en-HK"
        "MY" -> "en-MY"; "PH" -> "en-PH"; "IN" -> "en-IN"; "AE" -> "en-AE"
        else -> "en-US"
    }

    /**
     * Best-effort document-start identity matching. Android WebView
     * has no official per-WebView system timezone/locale API, so this
     * overrides the JS surfaces sites commonly read. It does not
     * change the Android clock/epoch or hardware/canvas/font signals.
     */
    fun exitSpoofJs(): String? {
        val exit = verifiedExit.value ?: return null
        if (!verified.value) return null
        val tz = org.json.JSONObject.quote(exit.timezone)
        val locale = org.json.JSONObject.quote(localeForCountry(exit.countryCode))
        return """
        (function(){
          try {
            var TZ=$tz, LOCALE=$locale;
            var OriginalDTF=Intl.DateTimeFormat;
            function offsetMinutesFor(date){
              try {
                var parts=new OriginalDTF('en-US',{timeZone:TZ,hourCycle:'h23',year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit'}).formatToParts(date);
                var m={}; parts.forEach(function(p){m[p.type]=p.value;});
                var asUTC=Date.UTC(+m.year,+m.month-1,+m.day,+m.hour,+m.minute,+m.second);
                return Math.round((asUTC-date.getTime())/60000);
              } catch(e){ return 0; }
            }
            Date.prototype.getTimezoneOffset=function(){ return -offsetMinutesFor(this); };
            function WrappedDTF(locales,options){
              var opts={}; if(options){for(var k in options)opts[k]=options[k];}
              if(!opts.timeZone)opts.timeZone=TZ;
              return Reflect.construct(OriginalDTF,[locales||LOCALE,opts],new.target||WrappedDTF);
            }
            WrappedDTF.prototype=OriginalDTF.prototype;
            WrappedDTF.supportedLocalesOf=function(l,o){return OriginalDTF.supportedLocalesOf(l||LOCALE,o);};
            try{Object.defineProperty(Intl,'DateTimeFormat',{value:WrappedDTF,configurable:true,writable:true});}catch(e){Intl.DateTimeFormat=WrappedDTF;}
            var origResolved=OriginalDTF.prototype.resolvedOptions;
            OriginalDTF.prototype.resolvedOptions=function(){
              var r=origResolved.call(this); r.timeZone=TZ; r.locale=LOCALE; return r;
            };
            ['toLocaleString','toLocaleDateString','toLocaleTimeString'].forEach(function(name){
              var orig=Date.prototype[name];
              Date.prototype[name]=function(locales,options){
                var opts={}; if(options){for(var k in options)opts[k]=options[k];}
                if(!opts.timeZone)opts.timeZone=TZ;
                return orig.call(this,locales||LOCALE,opts);
              };
            });
            try{Object.defineProperty(navigator,'language',{get:function(){return LOCALE;},configurable:true});}catch(e){}
            try{Object.defineProperty(navigator,'languages',{get:function(){return [LOCALE,'en-US','en'];},configurable:true});}catch(e){}
          } catch(e){}
        })();
        """.trimIndent()
    }

}

object NetworkTunnel {
    private const val PREF = "musepisu_net"
    @Volatile private var networkWatchRegistered = false

    /**
     * Normalisasi menurut flavor tanpa mengubah format backup.
     * Musepisu45 tidak mengenal DIRECT: backup lama mode DIRECT
     * diarahkan ke SSH bila field SSH ada, ke proxy bila field proxy
     * bermakna ada, selain itu SSH kosong yang tetap terkunci.
     */
    fun normalizeSettings(s: NetSettings): NetSettings {
        if (!TunnelLock.isLocked()) return s.copy(
            // VPN eksternal hanya gerbang Musepisu45. Di Musepisu
            // 1/2 mode itu dinormalkan ke perilaku lama (direct,
            // yang tetap ikut VPN sistem bila user menyalakannya),
            // tanpa membuang field SSH/proxy dari backup.
            mode = if (s.mode == TunnelMode.EXTERNAL_VPN) TunnelMode.DIRECT else s.mode,
            strictLock = false,
            blockIdForMuse = false,
            allowThirdPartyCookies = true
        )
        val meaningfulProxy = s.proxyHost.isNotBlank() && s.proxyPort in 1..65535 &&
            (s.proxyHost.trim() != "127.0.0.1" || s.proxyUser.isNotBlank() || s.proxyPass.isNotBlank())
        val mode = when {
            s.mode != TunnelMode.DIRECT -> s.mode
            s.sshHost.isNotBlank() || s.sshUser.isNotBlank() -> TunnelMode.SSH
            meaningfulProxy -> TunnelMode.PROXY
            else -> TunnelMode.SSH
        }
        return s.copy(
            mode = mode,
            strictLock = true,
            blockIdForMuse = true,
            allowThirdPartyCookies = false
        )
    }

    fun routeKey(s: NetSettings): String {
        val n = normalizeSettings(s)
        return when (n.mode) {
            TunnelMode.DIRECT -> "DIRECT"
            TunnelMode.PROXY -> "PROXY:${n.proxyType}:${n.proxyHost.trim()}:${n.proxyPort}:${n.proxyUser}"
            TunnelMode.EXTERNAL_VPN -> "EXTERNAL_VPN"
            TunnelMode.SSH -> "SSH:${n.sshHost.trim()}:${n.sshPort}:${n.sshUser.trim()}:${SshTunnel.localSocksPort}"
        }
    }

    @Volatile private var watchedDefaultNetwork: Network? = null
    @Volatile private var watchedDefaultHadVpn: Boolean = false
    @Volatile private var watchedVpnNetwork: Network? = null

    fun ensureNetworkWatch(context: Context) {
        if ((!TunnelLock.isLocked() && !BuildConfig.HAS_LOCK_SWITCH) || networkWatchRegistered) return
        synchronized(this) {
            if (networkWatchRegistered) return
            try {
                val cm = context.applicationContext
                    .getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                watchedDefaultNetwork = cm.activeNetwork
                watchedDefaultHadVpn = watchedDefaultNetwork?.let {
                    cm.getNetworkCapabilities(it)
                        ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                } ?: false
                if (watchedDefaultHadVpn) watchedVpnNetwork = watchedDefaultNetwork

                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        // Jaringan baru yang bukan default aplikasi
                        // tidak mengunci halaman. Default benar-benar
                        // berganti = bukti lama tidak sah.
                        if (network != watchedDefaultNetwork &&
                            network == cm.activeNetwork
                        ) {
                            watchedDefaultNetwork = network
                            TunnelGate.invalidate("jaringan berubah")
                        }
                    }
                    override fun onLost(network: Network) {
                        if (network == watchedDefaultNetwork) {
                            watchedDefaultNetwork = cm.activeNetwork
                            watchedDefaultHadVpn = false
                            TunnelGate.invalidate("jaringan terputus")
                        }
                    }
                    override fun onCapabilitiesChanged(
                        network: Network,
                        capabilities: NetworkCapabilities
                    ) {
                        // Perubahan sinyal/kecepatan pada jaringan
                        // yang sama bukan disconnect. Hanya perubahan
                        // transport VPN pada default yang membatalkan
                        // bukti; exit tetap dicek berkala.
                        if (network == watchedDefaultNetwork) {
                            val hasVpn = capabilities.hasTransport(
                                NetworkCapabilities.TRANSPORT_VPN
                            )
                            if (hasVpn != watchedDefaultHadVpn) {
                                watchedDefaultHadVpn = hasVpn
                                TunnelGate.invalidate("jaringan berubah")
                            }
                        }
                    }
                })
                // Callback khusus transport VPN: VPN eksternal
                // muncul/hilang langsung membatalkan bukti. Perubahan
                // capability biasa pada VPN yang sama diabaikan supaya
                // halaman tidak dikit-dikit membeku.
                val vpnRequest = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm.registerNetworkCallback(vpnRequest, object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (network != watchedVpnNetwork) {
                            watchedVpnNetwork = network
                            TunnelGate.invalidate("VPN eksternal berubah")
                        }
                    }
                    override fun onLost(network: Network) {
                        if (network == watchedVpnNetwork) {
                            watchedVpnNetwork = null
                            TunnelGate.invalidate("VPN eksternal terputus")
                        }
                    }
                    override fun onCapabilitiesChanged(
                        network: Network,
                        capabilities: NetworkCapabilities
                    ) {
                        if (network == watchedVpnNetwork &&
                            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                        ) {
                            watchedVpnNetwork = null
                            TunnelGate.invalidate("VPN eksternal terputus")
                        }
                    }
                })
                networkWatchRegistered = true
            } catch (_: Exception) {}
        }
    }

    /**
     * VPN eksternal hanya diakui bila jaringan default aplikasi ini
     * benar-benar bertransport VPN. Memakai activeNetwork (bukan
     * semua network) supaya split-tunneling yang mengecualikan
     * Musepisu45 tidak memberi bukti palsu.
     */
    fun hasExternalVpn(context: Context): Boolean {
        return try {
            val cm = context.applicationContext
                .getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Rute unduhan native (streaming Java, bukan fetch di halaman).
     * Mengembalikan null hanya untuk Musepisu 1/2 tanpa tunnel aktif:
     * pemanggil memakai DownloadManager Android seperti biasa.
     * Musepisu45 tidak pernah null/direct: belum terverifikasi =
     * IllegalStateException dan unduhan diblokir.
     */
    data class DownloadRoute(
        val proxy: Proxy,
        val proxyAuthorization: String?,
        val settings: NetSettings,
        val routeKeyAtStart: String,
        val sshLocalPort: Int,
        val gateGeneration: Long,
        val lockGeneration: Long = TunnelLock.generationSnapshot()
    )

    fun downloadRoute(context: Context): DownloadRoute? {
        val s = load(context)
        if (TunnelLock.isLocked() &&
            !TunnelGate.isVerifiedFor(context, s)
        ) {
            throw IllegalStateException("Tunnel belum terverifikasi")
        }
        fun route(proxy: Proxy, auth: String? = null) = DownloadRoute(
            proxy = proxy,
            proxyAuthorization = auth,
            settings = s,
            routeKeyAtStart = routeKey(s),
            sshLocalPort = SshTunnel.localSocksPort,
            gateGeneration = TunnelGate.generationSnapshot()
        )
        return when (s.mode) {
            TunnelMode.DIRECT -> {
                if (TunnelLock.isLocked()) {
                    throw IllegalStateException("Mode direct tidak tersedia di Musepisu45")
                }
                null
            }
            TunnelMode.EXTERNAL_VPN -> {
                // Hanya Musepisu45 (1/2 menormalkan ke DIRECT).
                // NO_PROXY = rute sistem, sah hanya karena gerbang
                // sudah membuktikan transport VPN + exit non-ID.
                if (!hasExternalVpn(context)) {
                    throw IllegalStateException("VPN eksternal belum menyala")
                }
                route(Proxy.NO_PROXY)
            }
            TunnelMode.SSH -> {
                if (SshTunnel.isRunning.value && SshTunnel.localSocksPort > 0) {
                    route(
                        Proxy(
                            Proxy.Type.SOCKS,
                            InetSocketAddress("127.0.0.1", SshTunnel.localSocksPort)
                        )
                    )
                } else if (TunnelLock.isLocked()) {
                    throw IllegalStateException("SSH belum terhubung")
                } else {
                    null
                }
            }
            TunnelMode.PROXY -> {
                if (s.proxyHost.isBlank() || s.proxyPort !in 1..65535) {
                    if (TunnelLock.isLocked()) {
                        throw IllegalStateException("Proxy belum diisi")
                    }
                    null
                } else if (s.proxyType == "SOCKS5" && s.proxyUser.isNotBlank()) {
                    // HttpURLConnection tidak punya API kredensial
                    // SOCKS per-koneksi yang aman (Authenticator global
                    // bisa membocorkan kredensial ke tantangan lain).
                    // Gagal jelas, jangan diam-diam direct/tanpa auth.
                    throw IllegalStateException(
                        "Proxy SOCKS5 berpassword belum didukung untuk unduhan"
                    )
                } else {
                    val auth = if (s.proxyType != "SOCKS5" && s.proxyUser.isNotBlank()) {
                        "Basic " + Base64.getEncoder().encodeToString(
                            "${s.proxyUser}:${s.proxyPass}".toByteArray(Charsets.UTF_8)
                        )
                    } else null
                    route(
                        Proxy(
                            if (s.proxyType == "SOCKS5") Proxy.Type.SOCKS else Proxy.Type.HTTP,
                            InetSocketAddress.createUnresolved(s.proxyHost.trim(), s.proxyPort)
                        ),
                        auth
                    )
                }
            }
        }
    }

    /** Rute unduhan masih persis rute awal? Dicek sebelum redirect
     *  dan berkala saat streaming. Tunnel putus/berubah = false,
     *  unduhan dibatalkan dan file parsial dihapus pemanggil. */
    fun isDownloadRouteStillValid(context: Context, route: DownloadRoute): Boolean {
        val current = load(context)
        if (routeKey(current) != route.routeKeyAtStart) return false
        if (TunnelLock.generationSnapshot() != route.lockGeneration) return false
        if (TunnelLock.isLocked()) {
            if (TunnelGate.generationSnapshot() != route.gateGeneration) return false
            if (!TunnelGate.isVerifiedFor(context, current)) return false
        }
        return when (route.settings.mode) {
            TunnelMode.SSH ->
                SshTunnel.isRunning.value &&
                    SshTunnel.localSocksPort == route.sshLocalPort &&
                    route.sshLocalPort > 0
            TunnelMode.EXTERNAL_VPN -> hasExternalVpn(context)
            TunnelMode.PROXY ->
                current.proxyHost.isNotBlank() && current.proxyPort in 1..65535
            TunnelMode.DIRECT -> !TunnelLock.isLocked()
        }
    }

    // Cache hasil cek IP sukses 10 menit untuk pill dashboard, biar
    // tidak cek IP ulang tiap dashboard dibuka. Info saja, bukan gate.
    @Volatile private var cachedIp: IpStatus? = null
    @Volatile private var cachedIpKey: String = ""
    @Volatile private var cachedIpAtMs: Long = 0L

    private fun ipCacheKey(s: NetSettings): String = when (s.mode) {
        TunnelMode.DIRECT -> "DIRECT"
        TunnelMode.PROXY -> "PROXY:${s.proxyType}:${s.proxyHost.trim()}:${s.proxyPort}"
        TunnelMode.EXTERNAL_VPN -> "EXTERNAL_VPN"
        TunnelMode.SSH -> "SSH:${s.sshHost.trim()}:${s.sshPort}:${SshTunnel.localSocksPort}"
    }

    // Kartu IP & zona waktu terakhir (persisten, tampil walau SSH mati).
    val lastIpInfo = mutableStateOf<LastIpInfo?>(null)

    fun loadLastIp(context: Context): LastIpInfo? {
        val sp = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val ip = sp.getString("last_ip", "") ?: ""
        if (ip.isBlank()) return null
        val info = LastIpInfo(
            ip = ip,
            country = sp.getString("last_country", "") ?: "",
            countryCode = sp.getString("last_country_code", "") ?: "",
            flag = sp.getString("last_flag", "🌐") ?: "🌐",
            city = sp.getString("last_city", "") ?: "",
            timezone = sp.getString("last_timezone", "") ?: "",
            detectedAtMs = sp.getLong("last_detected_at", 0L)
        )
        lastIpInfo.value = info
        return info
    }

    private fun saveLastIp(context: Context, st: IpStatus) {
        val tz = st.timezone.ifBlank { timezoneForCountry(st.countryCode).first }
        val info = LastIpInfo(
            ip = st.ip,
            country = st.country,
            countryCode = st.countryCode,
            flag = st.flag,
            city = st.city,
            timezone = tz,
            detectedAtMs = System.currentTimeMillis()
        )
        lastIpInfo.value = info
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("last_ip", info.ip)
            .putString("last_country", info.country)
            .putString("last_country_code", info.countryCode)
            .putString("last_flag", info.flag)
            .putString("last_city", info.city)
            .putString("last_timezone", info.timezone)
            .putLong("last_detected_at", info.detectedAtMs)
            .apply()
    }

    private fun cacheIpIfGood(context: Context, key: String, st: IpStatus): IpStatus {
        if (st.error == null && st.ip.isNotBlank()) {
            cachedIp = st
            cachedIpKey = key
            cachedIpAtMs = System.currentTimeMillis()
            saveLastIp(context, st)
        }
        return st
    }

    fun load(context: Context): NetSettings {
        TunnelLock.syncFromPrefs(context)
        val sp = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val modeStr = sp.getString("mode", TunnelMode.DIRECT.name) ?: TunnelMode.DIRECT.name
        val mode = try { TunnelMode.valueOf(modeStr) } catch (_: Exception) { TunnelMode.DIRECT }
        return normalizeSettings(NetSettings(
            mode = mode,
            proxyType = sp.getString("proxyType", "SOCKS5") ?: "SOCKS5",
            proxyHost = sp.getString("proxyHost", "127.0.0.1") ?: "127.0.0.1",
            proxyPort = sp.getInt("proxyPort", 1080),
            proxyUser = sp.getString("proxyUser", "") ?: "",
            proxyPass = sp.getString("proxyPass", "") ?: "",
            sshHost = sp.getString("sshHost", "") ?: "",
            sshPort = sp.getInt("sshPort", 22),
            sshUser = sp.getString("sshUser", "") ?: "",
            sshPass = sp.getString("sshPass", "") ?: "",
            strictLock = sp.getBoolean("strictLock", TunnelLock.isLocked()),
            blockIdForMuse = sp.getBoolean("blockIdForMuse", TunnelLock.isLocked()),
            allowThirdPartyCookies = sp.getBoolean(
                "allowThirdPartyCookies", !TunnelLock.isLocked()
            )
        ))
    }

    fun save(context: Context, raw: NetSettings) {
        TunnelLock.syncFromPrefs(context)
        val s = normalizeSettings(raw)
        TunnelGate.invalidate("pengaturan jaringan berubah")
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("mode", s.mode.name)
            .putString("proxyType", s.proxyType)
            .putString("proxyHost", s.proxyHost.trim())
            .putInt("proxyPort", s.proxyPort)
            .putString("proxyUser", s.proxyUser)
            .putString("proxyPass", s.proxyPass)
            .putString("sshHost", s.sshHost.trim())
            .putInt("sshPort", s.sshPort)
            .putString("sshUser", s.sshUser.trim())
            .putString("sshPass", s.sshPass)
            .putBoolean("strictLock", s.strictLock)
            .putBoolean("blockIdForMuse", s.blockIdForMuse)
            .putBoolean("allowThirdPartyCookies", s.allowThirdPartyCookies)
            .apply()
        cachedIp = null
        cachedIpKey = ""
        cachedIpAtMs = 0L
    }

    /**
     * Rem fail-closed Musepisu45: override ke SOCKS lokal mati
     * 127.0.0.1:9. Mengembalikan true hanya bila override benar
     * terpasang; false bila WebView tidak mendukung Proxy Override.
     */
    suspend fun installDeadProxyOverride(context: Context): Boolean {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            return false
        }
        val exec = ContextCompat.getMainExecutor(context)
        return suspendCancellableCoroutine { cont ->
            fun done(ok: Boolean) { if (cont.isActive) cont.resume(ok) }
            try {
                val dead = ProxyConfig.Builder()
                    .addProxyRule("socks://127.0.0.1:9")
                    .build()
                ProxyController.getInstance().setProxyOverride(dead, exec) { done(true) }
            } catch (_: Exception) {
                done(false)
            }
        }
    }

    /**
     * Pasang ProxyController override. Musepisu45 TIDAK PERNAH
     * addDirect(). Override hanya dibersihkan pada mode VPN
     * eksternal yang sudah terverifikasi non-Indonesia dan transport
     * VPN masih aktif, supaya WebView memakai VPN sistem; selain
     * itu SSH/proxy belum siap atau VPN belum terbukti diarahkan ke
     * SOCKS lokal mati supaya request nyasar gagal, bukan bocor.
     */
    suspend fun applyProxyOverride(context: Context): Boolean {
        val s = load(context)
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            if (s.mode != TunnelMode.DIRECT) {
                Toast.makeText(context, "WebView perangkat ini belum mendukung Proxy Override", Toast.LENGTH_SHORT).show()
            }
            return !TunnelLock.isLocked()
        }
        val exec = ContextCompat.getMainExecutor(context)
        return suspendCancellableCoroutine { cont ->
            fun done(ok: Boolean) { if (cont.isActive) cont.resume(ok) }
            try {
                when (s.mode) {
                    TunnelMode.DIRECT -> {
                        if (TunnelLock.isLocked()) {
                            val dead = ProxyConfig.Builder()
                                .addProxyRule("socks://127.0.0.1:9")
                                .build()
                            ProxyController.getInstance().setProxyOverride(dead, exec) { done(false) }
                        } else {
                            ProxyController.getInstance().clearProxyOverride(exec) { done(true) }
                        }
                    }
                    TunnelMode.PROXY -> {
                        if (s.proxyHost.isBlank() || s.proxyPort !in 1..65535) {
                            if (TunnelLock.isLocked()) {
                                val dead = ProxyConfig.Builder()
                                    .addProxyRule("socks://127.0.0.1:9")
                                    .build()
                                ProxyController.getInstance().setProxyOverride(dead, exec) { done(false) }
                            } else {
                                ProxyController.getInstance().clearProxyOverride(exec) { done(true) }
                            }
                        } else {
                            val scheme = if (s.proxyType == "SOCKS5") "socks" else "http"
                            val b = ProxyConfig.Builder()
                                .addProxyRule("$scheme://${s.proxyHost.trim()}:${s.proxyPort}")
                            if (!TunnelLock.isLocked()) b.addDirect()
                            ProxyController.getInstance().setProxyOverride(b.build(), exec) { done(true) }
                        }
                    }
                    TunnelMode.EXTERNAL_VPN -> {
                        if (TunnelLock.isLocked() &&
                            TunnelGate.isVerifiedFor(context, s)
                        ) {
                            // Bukti negara/timezone sudah lolos dan
                            // transport VPN masih hidup: WebView
                            // memakai rute sistem = VPN eksternal.
                            ProxyController.getInstance().clearProxyOverride(exec) { done(true) }
                        } else if (TunnelLock.isLocked()) {
                            val dead = ProxyConfig.Builder()
                                .addProxyRule("socks://127.0.0.1:9")
                                .build()
                            ProxyController.getInstance().setProxyOverride(dead, exec) { done(false) }
                        } else {
                            ProxyController.getInstance().clearProxyOverride(exec) { done(true) }
                        }
                    }
                    TunnelMode.SSH -> {
                        val port = SshTunnel.localSocksPort
                        if (SshTunnel.isRunning.value && port > 0) {
                            val b = ProxyConfig.Builder()
                                .addProxyRule("socks://127.0.0.1:$port")
                            if (!TunnelLock.isLocked()) b.addDirect()
                            ProxyController.getInstance().setProxyOverride(b.build(), exec) { done(true) }
                        } else if (TunnelLock.isLocked()) {
                            val dead = ProxyConfig.Builder()
                                .addProxyRule("socks://127.0.0.1:9")
                                .build()
                            ProxyController.getInstance().setProxyOverride(dead, exec) { done(false) }
                        } else {
                            ProxyController.getInstance().clearProxyOverride(exec) { done(true) }
                        }
                    }
                }
            } catch (_: Exception) {
                done(!TunnelLock.isLocked())
            }
        }
    }

    fun applyToWebView(context: Context, onReady: () -> Unit) {
        // Callback lama dipertahankan untuk Musepisu 1/2 dan pemanggil
        // sinkron; hasil boolean dipakai TunnelGate lewat fungsi suspend.
        val exec = ContextCompat.getMainExecutor(context)
        Thread {
            kotlinx.coroutines.runBlocking { applyProxyOverride(context.applicationContext) }
            exec.execute { onReady() }
        }.start()
    }

    suspend fun fetchCurrentIp(context: Context, forceFresh: Boolean = false): IpStatus = withContext(Dispatchers.IO) {
        val s = load(context)
        val cacheKey = ipCacheKey(s)
        if (!forceFresh) {
            val hit = cachedIp
            if (hit != null && cachedIpKey == cacheKey &&
                System.currentTimeMillis() - cachedIpAtMs < 10 * 60 * 1000L
            ) {
                return@withContext hit
            }
        }
        val javaProxy: Proxy = when (s.mode) {
            TunnelMode.DIRECT -> {
                if (TunnelLock.isLocked()) {
                    return@withContext IpStatus(error = "Mode direct tidak tersedia di Musepisu45")
                }
                Proxy.NO_PROXY
            }
            TunnelMode.PROXY -> {
                if (s.proxyHost.isBlank() || s.proxyPort !in 1..65535) {
                    if (TunnelLock.isLocked()) {
                        return@withContext IpStatus(error = "Proxy belum diisi")
                    }
                    Proxy.NO_PROXY
                } else Proxy(
                    if (s.proxyType == "SOCKS5") Proxy.Type.SOCKS else Proxy.Type.HTTP,
                    // createUnresolved: DNS nama proxy/tujuan tidak
                    // diselesaikan lokal untuk SOCKS.
                    InetSocketAddress.createUnresolved(s.proxyHost.trim(), s.proxyPort)
                )
            }
            TunnelMode.EXTERNAL_VPN -> {
                // NO_PROXY di sini berarti rute sistem Android,
                // yang hanya boleh dipakai bila transport VPN aktif.
                // Tanpa VPN, jangan cek IP: ceknya sendiri bocor.
                if (TunnelLock.isLocked() && !hasExternalVpn(context)) {
                    return@withContext IpStatus(error = "VPN eksternal belum menyala")
                }
                Proxy.NO_PROXY
            }
            TunnelMode.SSH -> {
                if (SshTunnel.isRunning.value && SshTunnel.localSocksPort > 0) {
                    Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", SshTunnel.localSocksPort))
                } else if (TunnelLock.isLocked()) {
                    return@withContext IpStatus(error = "SSH belum terhubung")
                } else {
                    Proxy.NO_PROXY
                }
            }
        }
        fun addProxyAuth(conn: HttpURLConnection) {
            if (s.mode == TunnelMode.PROXY && s.proxyType != "SOCKS5" && s.proxyUser.isNotBlank()) {
                val raw = "${s.proxyUser}:${s.proxyPass}".toByteArray(Charsets.UTF_8)
                conn.setRequestProperty(
                    "Proxy-Authorization",
                    "Basic " + Base64.getEncoder().encodeToString(raw)
                )
            }
        }

        // Primary: ipwho.is
        try {
            val conn = (URL("https://ipwho.is/").openConnection(javaProxy) as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
                setRequestProperty("User-Agent", "Mozilla/5.0")
                addProxyAuth(this)
            }
            val body = conn.inputStream.bufferedReader().readText()
            val obj = JSONObject(body)
            if (obj.optBoolean("success", true) && obj.has("ip")) {
                val cc = obj.optString("country_code", "")
                return@withContext cacheIpIfGood(
                    context,
                    cacheKey,
                    IpStatus(
                        ip = obj.optString("ip", ""),
                        country = obj.optString("country", cc),
                        countryCode = cc,
                        flag = countryCodeToFlag(cc),
                        city = obj.optString("city", ""),
                        timezone = obj.optJSONObject("timezone")?.optString("id", "") ?: "",
                        timezoneOffsetMinutes = obj.optJSONObject("timezone")
                            ?.let { if (it.has("offset")) it.optInt("offset") / 60 else null }
                    )
                )
            }
        } catch (_: Exception) {}

        // Fallback: ipinfo.io
        val fallback = try {
            val conn = (URL("https://ipinfo.io/json").openConnection(javaProxy) as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
                setRequestProperty("User-Agent", "Mozilla/5.0")
                addProxyAuth(this)
            }
            val obj = JSONObject(conn.inputStream.bufferedReader().readText())
            val cc = obj.optString("country", "")
            IpStatus(
                ip = obj.optString("ip", ""),
                country = cc,
                countryCode = cc,
                flag = countryCodeToFlag(cc),
                city = obj.optString("city", ""),
                timezone = obj.optString("timezone", ""),
                timezoneOffsetMinutes = obj.optString("timezone", "")
                    .takeIf { it.isNotBlank() }?.let { timezoneOffsetMinutes(it) }
            )
        } catch (e: Exception) {
            IpStatus(error = "Gagal cek IP")
        }
        cacheIpIfGood(context, cacheKey, fallback)
    }

    fun timezoneOffsetMinutes(timezoneId: String): Int {
        val tz = java.util.TimeZone.getTimeZone(timezoneId)
        return tz.getOffset(System.currentTimeMillis()) / 60000
    }

    fun timezoneForCountry(code: String): Triple<String, Int, String> {
        return when (code.trim().uppercase()) {
            "CA" -> Triple("America/Toronto", 300, "en-CA")
            "US" -> Triple("America/New_York", 300, "en-US")
            "SG" -> Triple("Asia/Singapore", -480, "en-SG")
            "JP" -> Triple("Asia/Tokyo", -540, "ja-JP")
            "AU" -> Triple("Australia/Sydney", -600, "en-AU")
            "GB", "UK" -> Triple("Europe/London", 0, "en-GB")
            "DE" -> Triple("Europe/Berlin", -60, "en-US")
            "NL" -> Triple("Europe/Amsterdam", -60, "en-US")
            else -> Triple("America/New_York", 300, "en-US")
        }
    }

    private fun countryCodeToFlag(code: String): String {
        val c = code.trim().uppercase()
        if (c.length != 2 || c[0] !in 'A'..'Z' || c[1] !in 'A'..'Z') return "🌐"
        val first = Character.codePointAt(c, 0) - 0x41 + 0x1F1E6
        val second = Character.codePointAt(c, 1) - 0x41 + 0x1F1E6
        return String(Character.toChars(first)) + String(Character.toChars(second))
    }
}
