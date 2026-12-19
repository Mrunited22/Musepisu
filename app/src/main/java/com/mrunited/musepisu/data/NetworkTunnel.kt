package com.mrunited.musepisu.data

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import kotlinx.coroutines.Dispatchers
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
import java.util.concurrent.Executors

enum class TunnelMode(val label: String) {
    DIRECT("Direct / VPN"),
    SSH("SSH Gratis"),
    PROXY("Proxy Manual")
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
    // v1.4 mode bebas (keputusan user 2026-12-19): gerbang anti-IP-
    // Indonesia dan Kunci Ketat DIHAPUS. Tiga field ini dipertahankan
    // hanya supaya file export/import lama tetap terbaca; nilainya
    // tidak lagi menegakkan apa pun. SSH murni saklar manual opsional:
    // nyala = lewat tunnel, mati/putus = direct, halaman tetap jalan.
    val strictLock: Boolean = false,
    val blockIdForMuse: Boolean = false,
    // Cookie pihak ketiga selalu menyala sejak v1.4 (sesi login lintas
    // domain tidak putus, tidak ada lagi login ulang gara-gara ini).
    val allowThirdPartyCookies: Boolean = true
)

data class IpStatus(
    val ip: String = "",
    val country: String = "",
    val countryCode: String = "",
    val flag: String = "🌐",
    val city: String = "",
    val timezone: String = "",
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

    suspend fun connect(settings: NetSettings, context: Context? = null): Pair<Boolean, String> {
        if (context != null) appContext = context.applicationContext
        lastSettings = settings
        manualDisconnect = false
        return connectInternal(settings)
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
            sess.serverAliveInterval = 10000
            sess.serverAliveCountMax = 2
            sess.timeout = 15000
            sess.connect(15000)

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
                // Port SOCKS lokal bisa berubah tiap connect: arahkan ulang
                // WebView ke port yang baru supaya halaman tidak nyangkut.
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
        // Putus manual oleh user: jangan sambung ulang otomatis.
        manualDisconnect = true
        reconnecting = false
        disconnectInternal()
        statusText.value = "Terputus"
        appContext?.let { ctx ->
            TunnelKeepAliveService.stop(ctx)
            // Arahkan WebView kembali direct supaya halaman yang sedang
            // terbuka tetap jalan, tidak nyangkut ke port SOCKS mati.
            NetworkTunnel.applyToWebView(ctx) {}
        }
    }

    // Pantau sesi SSH: kalau server memutus diam-diam, tutup socket lokal
    // supaya acceptLoop keluar dan reconnect otomatis terpicu.
    private fun monitorLoop(ss: ServerSocket, sess: Session) {
        var ticks = 0
        while (!ss.isClosed && isRunning.value) {
            try { Thread.sleep(3_000) } catch (_: Exception) { break }
            ticks++
            // Keepalive aktif tiap ~9 detik: server mati terdeteksi jauh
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

    // Sambung ulang otomatis dengan jeda bertahap kalau putus bukan
    // karena user. Maksimal 3 kali: 5, 15, 30 detik.
    private fun scheduleReconnect() {
        val settings = lastSettings ?: return
        if (manualDisconnect || reconnecting) return
        if (settings.sshHost.isBlank() || settings.sshUser.isBlank()) return
        reconnecting = true
        pool.execute {
            val delaysSec = listOf(1, 3, 7, 15)
            var restored = false
            for ((index, waitSec) in delaysSec.withIndex()) {
                if (manualDisconnect) break
                statusText.value =
                    "SSH terputus, menyambung ulang dalam $waitSec detik (percobaan ${index + 1}/${delaysSec.size})..."
                appContext?.let {
                    TunnelKeepAliveService.start(it, "SSH terputus, menyambung ulang...")
                }
                try { Thread.sleep(waitSec * 1000L) } catch (_: Exception) { break }
                if (manualDisconnect) break
                statusText.value = "Menyambung ulang SSH (percobaan ${index + 1}/${delaysSec.size})..."
                val (ok, _) = kotlinx.coroutines.runBlocking { connectInternal(settings) }
                if (ok) { restored = true; break }
            }
            reconnecting = false
            if (!restored && !manualDisconnect) {
                statusText.value = "SSH terputus, sambung ulang gagal. Halaman jalan direct; hubungkan manual di menu Jaringan."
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
            isRunning.value = false
            localSocksPort = 0
            statusText.value = "Koneksi SSH terputus, menyambung ulang..."
            // v1.4: tunnel putus TIDAK memblank/memblokir halaman.
            // WebView langsung dialihkan direct selagi reconnect jalan
            // di latar belakang; saat tunnel balik, connectInternal
            // memasang lagi proxy ke port SOCKS yang baru.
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

object NetworkTunnel {
    private const val PREF = "musepisu_net"

    // Cache hasil cek IP sukses 10 menit untuk pill dashboard, biar
    // tidak cek IP ulang tiap dashboard dibuka. Info saja, bukan gate.
    @Volatile private var cachedIp: IpStatus? = null
    @Volatile private var cachedIpKey: String = ""
    @Volatile private var cachedIpAtMs: Long = 0L

    private fun ipCacheKey(s: NetSettings): String = when (s.mode) {
        TunnelMode.DIRECT -> "DIRECT"
        TunnelMode.PROXY -> "PROXY:${s.proxyType}:${s.proxyHost.trim()}:${s.proxyPort}"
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
        val sp = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val modeStr = sp.getString("mode", TunnelMode.DIRECT.name) ?: TunnelMode.DIRECT.name
        val mode = try { TunnelMode.valueOf(modeStr) } catch (_: Exception) { TunnelMode.DIRECT }
        return NetSettings(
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
            // Nilai lama di penyimpanan dinetralkan (lihat NetSettings).
            strictLock = false,
            blockIdForMuse = false,
            allowThirdPartyCookies = true
        )
    }

    fun save(context: Context, s: NetSettings) {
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

    fun applyToWebView(context: Context, onReady: () -> Unit) {
        val s = load(context)
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            if (s.mode != TunnelMode.DIRECT) {
                Toast.makeText(context, "WebView perangkat ini belum mendukung Proxy Override", Toast.LENGTH_SHORT).show()
            }
            onReady()
            return
        }
        val exec = ContextCompat.getMainExecutor(context)
        try {
            when (s.mode) {
                TunnelMode.DIRECT -> {
                    ProxyController.getInstance().clearProxyOverride(exec) { onReady() }
                }
                TunnelMode.PROXY -> {
                    if (s.proxyHost.isBlank() || s.proxyPort <= 0) {
                        // v1.4 mode bebas: proxy belum diisi = direct,
                        // halaman tetap dimuat, tidak ada blokir.
                        ProxyController.getInstance().clearProxyOverride(exec) { onReady() }
                    } else {
                        // Skema resmi androidx ProxyConfig untuk SOCKS adalah "socks",
                        // bukan "socks5" (yang diam-diam gagal di sebagian perangkat).
                        val scheme = if (s.proxyType == "SOCKS5") "socks" else "http"
                        val b = ProxyConfig.Builder()
                            .addProxyRule("$scheme://${s.proxyHost.trim()}:${s.proxyPort}")
                            // Proxy mati di tengah jalan = fallback direct,
                            // halaman tidak blank.
                            .addDirect()
                        ProxyController.getInstance().setProxyOverride(b.build(), exec) { onReady() }
                    }
                }
                TunnelMode.SSH -> {
                    val port = SshTunnel.localSocksPort
                    if (SshTunnel.isRunning.value && port > 0) {
                        val b = ProxyConfig.Builder()
                            .addProxyRule("socks://127.0.0.1:$port")
                            // Tunnel putus di tengah jalan = fallback
                            // direct selagi reconnect otomatis berjalan.
                            .addDirect()
                        ProxyController.getInstance().setProxyOverride(b.build(), exec) { onReady() }
                    } else {
                        // SSH mati/belum tersambung = direct. Klik akun
                        // langsung memuat halaman, nol tunggu gate.
                        ProxyController.getInstance().clearProxyOverride(exec) { onReady() }
                    }
                }
            }
        } catch (e: Exception) {
            onReady()
        }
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
        val javaProxy = when (s.mode) {
            TunnelMode.DIRECT -> Proxy.NO_PROXY
            TunnelMode.PROXY -> {
                if (s.proxyHost.isBlank() || s.proxyPort <= 0) {
                    // Proxy belum diisi: cek IP direct apa adanya
                    // (pill dashboard info saja, bukan gate).
                    Proxy.NO_PROXY
                } else
                Proxy(
                    if (s.proxyType == "SOCKS5") Proxy.Type.SOCKS else Proxy.Type.HTTP,
                    InetSocketAddress(s.proxyHost.trim(), s.proxyPort)
                )
            }
            TunnelMode.SSH -> {
                if (SshTunnel.isRunning.value && SshTunnel.localSocksPort > 0) {
                    Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", SshTunnel.localSocksPort))
                } else {
                    // SSH mati: tampilkan IP direct apa adanya.
                    Proxy.NO_PROXY
                }
            }
        }

        // Primary: ipwho.is
        try {
            val conn = (URL("https://ipwho.is/").openConnection(javaProxy) as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
                setRequestProperty("User-Agent", "Mozilla/5.0")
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
                        timezone = obj.optJSONObject("timezone")?.optString("id", "") ?: ""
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
            }
            val obj = JSONObject(conn.inputStream.bufferedReader().readText())
            val cc = obj.optString("country", "")
            IpStatus(
                ip = obj.optString("ip", ""),
                country = cc,
                countryCode = cc,
                flag = countryCodeToFlag(cc),
                city = obj.optString("city", ""),
                timezone = obj.optString("timezone", "")
            )
        } catch (e: Exception) {
            IpStatus(error = "Gagal cek IP")
        }
        cacheIpIfGood(context, cacheKey, fallback)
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
