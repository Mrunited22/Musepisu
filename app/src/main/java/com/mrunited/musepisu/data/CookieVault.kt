package com.mrunited.musepisu.data

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import com.mrunited.musepisu.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import kotlin.coroutines.resume

/** Hasil import sync: state gabungan + pengaturan jaringan bila file membawanya. */
data class SyncImportResult(
    val state: AppState,
    val netSettings: NetSettings?
)

class CookieVault(private val context: Context) {

    private val stateFile = File(context.filesDir, "musepisu_state.json")

    // v1.4 ngebut: state di-cache di memori (tidak baca+parse JSON dari
    // disk tiap buka akun) dan tulis file di latar belakang, tidak
    // memblokir UI. Cache dalam proses adalah sumber kebenaran.
    companion object {
        @Volatile private var cachedState: AppState? = null
        private val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        // v1.4: semua operasi cookie/state diserialkan. Snapshot latar
        // belakang saat tutup TIDAK boleh balapan dengan ganti akun:
        // tanpa kunci ini snapshot akun lama bisa menangkap cookie akun
        // baru (atau menimpa activeAccountId) -> sesi tertukar antar
        // slot, gejala "login ulang terus".
        private val cookieMutex = Mutex()
    }

    // Origin auth yang ikut ditangkap hanya untuk keluarga layanan yang
    // relevan (login Muse bisa lewat Google): sesi Google hidup di
    // cookie domain .google.com dari accounts.google.com.
    // Semua origin Google yang sesi loginnya saling terkait. Urutan
    // penting: accounts/mail duluan supaya nilai cookie auth dari
    // origin yang paling otoritatif yang menang saat dedupe, bukan
    // salinan parsial dari www.google.com (gejala: avatar Google
    // muncul tapi Gmail minta login lagi).
    private val googleAuthOrigins = listOf(
        "https://accounts.google.com",
        "https://mail.google.com",
        "https://drive.google.com",
        "https://myaccount.google.com",
        "https://www.google.com"
    )

    private val facebookAuthOrigins = listOf(
        "https://m.facebook.com",
        "https://www.facebook.com"
    )

    private fun isGoogleHost(host: String): Boolean =
        host == "google.com" || host.endsWith(".google.com") ||
        host == "youtube.com" || host.endsWith(".youtube.com")

    /** Domain simpan cookie: cookie keluarga domain disimpan sebagai
     *  domain induk (.muse.ai/.google.com/.facebook.com) supaya saat
     *  di-inject terlihat di semua subdomain, bukan terkunci satu host. */
    private fun storageDomainFor(host: String): String = when {
        host == "muse.ai" || host.endsWith(".muse.ai") -> ".muse.ai"
        host == "meta.ai" || host.endsWith(".meta.ai") -> ".meta.ai"
        host == "google.com" || host.endsWith(".google.com") -> ".google.com"
        host == "facebook.com" || host.endsWith(".facebook.com") -> ".facebook.com"
        else -> host
    }

    /** Samakan identitas cookie dari sumber mana pun (snapshot HP,
     *  file backup lama, export desktop): cookie Google yang sama
     *  bisa tercatat sebagai .google.com / google.com /
     *  accounts.google.com / mail.google.com dengan path berbeda.
     *  Dulu varian-varian itu dianggap cookie BERBEDA, jadi cookie
     *  basi dari file import hidup berdampingan dengan yang segar
     *  dan yang basi bisa terkirim ke Gmail -> sesi parsial (avatar
     *  Google muncul, Gmail minta login). Sekarang semuanya
     *  dinormalkan ke domain induk keluarga, kecuali __Host- yang
     *  wajib host-only: domainnya diambil dari host URL asalnya
     *  (mis. __Host-GAPS -> accounts.google.com), bukan .google.com
     *  yang membuat cookie terpasang di host yang salah. */
    private fun normalizeCookie(c: CookieEntry): CookieEntry {
        val cleanDomain = c.domain.trim().lowercase().trimStart('.')
        val urlHost = extractHost(c.url).lowercase()
        val domain = if (c.name.startsWith("__Host-")) {
            urlHost.ifBlank { cleanDomain }
        } else {
            storageDomainFor(cleanDomain.ifBlank { urlHost })
        }
        return c.copy(domain = domain)
    }

    private fun cookieKey(c: CookieEntry): String = "${c.domain}|${c.name}"

    private fun isGoogleCookie(c: CookieEntry): Boolean {
        val d = c.domain.trimStart('.')
        return d == "google.com" || d.endsWith(".google.com")
    }

    /** Tab awal untuk state lama: akun yang sudah login (punya cookie
     *  tersimpan) langsung masuk tab, maks 4 sesuai pool, supaya user
     *  yang sudah pasang beberapa akun langsung bisa pindah satset
     *  tanpa mengatur apa pun. Sekali ditentukan, pilihan user yang
     *  berlaku (tabPinsSet). */
    private fun withDefaultTabPins(state: AppState): AppState {
        if (state.tabPinsSet) return state
        val loggedIn = state.accounts.filter { it.cookies.isNotEmpty() }.take(4).map { it.id }.toSet()
        if (loggedIn.isEmpty()) return state
        return state.copy(
            accounts = state.accounts.map { if (it.id in loggedIn) it.copy(isTabPinned = true) else it },
            tabPinsSet = true
        )
    }

    fun loadState(): AppState {
        cachedState?.let { return it }
        if (!stateFile.exists()) {
            val initial = DefaultCatalog.createInitialState()
            saveState(initial)
            return initial
        }
        return try {
            val loaded = parseStateJson(JSONObject(stateFile.readText()))
            // Layanan bawaan baru (mis. Google AI Studio) harus muncul juga
            // di instalasi lama yang state-nya sudah tersimpan.
            val missingServices = DefaultCatalog.defaultServices.filter { def ->
                loaded.services.none { it.id == def.id }
            }
            if (missingServices.isEmpty()) {
                val withTabs = withDefaultTabPins(loaded)
                if (withTabs !== loaded) saveState(withTabs) else cachedState = loaded
                withTabs
            } else {
                val newAccounts = missingServices
                    .filter { def -> loaded.accounts.none { it.serviceId == def.id } }
                    .map { def ->
                        AccountSlot(
                            id = "init_${def.id}_1",
                            serviceId = def.id,
                            label = "1 ${def.name}",
                            visitedOrigins = listOf(def.url)
                        )
                    }
                val merged = withDefaultTabPins(loaded.copy(
                    services = loaded.services + missingServices,
                    accounts = loaded.accounts + newAccounts
                ))
                saveState(merged)
                merged
            }
        } catch (e: Exception) {
            DefaultCatalog.createInitialState()
        }
    }

    fun saveState(state: AppState) {
        synchronized(CookieVault::class.java) { cachedState = state }
        ioExecutor.execute {
            // Tulis state TERBARU saat giliran jalan, bukan salinan lama
            // yang ditangkap saat antre: snapshot lama tidak boleh
            // menimpa file dengan activeAccountId/akun yang sudah basi.
            try {
                val latest = cachedState ?: state
                stateFile.writeText(serializeStateJson(latest).toString())
            } catch (_: Exception) {}
        }
    }

    /** Export yang snapshot dulu: cookie login terbaru (terutama
     *  Google/Gmail dari Split) yang masih hidup di CookieManager
     *  ditangkap ke state sebelum file ditulis. Dulu export hanya
     *  membaca state tersimpan, jadi login Google yang belum sempat
     *  ter-snapshot tidak ikut / ikut versi basi di file backup. */
    suspend fun exportSyncJsonFresh(netSettings: NetSettings? = null): String {
        val activeId = loadState().activeAccountId
        if (activeId != null) {
            try { snapshotActiveCookiesToAccount(activeId, emptyList()) } catch (_: Exception) {}
        }
        return exportSyncJson(loadState(), netSettings)
    }

    /** Import yang snapshot dulu: sesi segar di HP ditangkap sebelum
     *  merge, supaya aturan "cookie HP menang" membandingkan dengan
     *  sesi paling baru, bukan salinan tersimpan yang mungkin basi. */
    suspend fun importSyncFresh(
        rawJson: String,
        useFileGoogleSession: Boolean = false
    ): SyncImportResult {
        val activeId = loadState().activeAccountId
        if (activeId != null) {
            try { snapshotActiveCookiesToAccount(activeId, emptyList()) } catch (_: Exception) {}
        }
        return importSync(rawJson, loadState(), useFileGoogleSession)
    }

    /** Berapa slot Muse di file ini yang membawa sesi login Google
     *  inti (SID/__Secure-1PSID/__Secure-3PSID), bukan sekadar
     *  cookie avatar/NID. Dipakai dialog import untuk
     *  memperingatkan bila file ternyata tidak membawa sesi Gmail,
     *  supaya user tahu harus login Gmail dulu di sumbernya dan
     *  export ulang, bukan menyalahkan import-nya. */
    fun googleSessionSlotCount(rawJson: String): Int {
        return try {
            val imported = parseStateJson(JSONObject(rawJson))
            val museServiceId = DefaultCatalog.defaultServices.first().id
            val core = setOf("SID", "__Secure-1PSID", "__Secure-3PSID")
            imported.accounts.count { acc ->
                acc.serviceId == museServiceId && acc.cookies.any {
                    val n = normalizeCookie(it)
                    isGoogleCookie(n) && n.name in core
                }
            }
        } catch (_: Exception) { 0 }
    }

    fun exportSyncJson(state: AppState, netSettings: NetSettings? = null): String {
        val root = serializeStateJson(state)
        // Pengaturan SSH/proxy ikut di dalam file (yang kini terenkripsi
        // password), biar pindah HP tidak perlu isi SSH ulang.
        if (netSettings != null) root.put("netSettings", netSettingsToJson(netSettings))
        return root.toString(2)
    }

    fun importSyncJson(
        rawJson: String,
        current: AppState,
        useFileGoogleSession: Boolean = false
    ): AppState = importSync(rawJson, current, useFileGoogleSession).state

    fun importSync(
        rawJson: String,
        current: AppState,
        useFileGoogleSession: Boolean = false
    ): SyncImportResult {
        val root = JSONObject(rawJson)
        val imported = parseStateJson(root)
        val importedNet = root.optJSONObject("netSettings")?.let { parseNetSettings(it) }
        // Musepisu is Muse-only: importing a full Onepisu backup must not
        // bring back its other services. Keep only Muse accounts, so a
        // Onepisu Export Sync file moves Muse logins here (or to another
        // phone) without re-login and without the extra services.
        val museServiceId = DefaultCatalog.defaultServices.first().id
        val mergedServices = current.services

        val currentById = current.accounts.associateBy { it.id }.toMutableMap()
        for (acc in imported.accounts.filter { it.serviceId == museServiceId }) {
            val existing = currentById[acc.id]
            if (existing == null) {
                // Akun baru dari file (format lama/desktop sekalipun):
                // cookie dinormalkan dan origin Google dicatat bila
                // file membawa sesi Google, supaya snapshot/export
                // berikutnya menangkap semua origin Google-nya.
                val normalized = mergeCookieLists(emptyList(), acc.cookies)
                val origins = if (normalized.any { isGoogleCookie(it) }) {
                    (acc.visitedOrigins + googleAuthOrigins).distinct()
                } else acc.visitedOrigins
                currentById[acc.id] = acc.copy(cookies = normalized, visitedOrigins = origins)
            } else {
                currentById[acc.id] = existing.copy(
                    isFavorite = existing.isFavorite || acc.isFavorite,
                    isTabPinned = existing.isTabPinned || acc.isTabPinned,
                    // Default aman: cookie yang SUDAH ada di HP menang
                    // atas file import, import hanya mengisi yang kosong.
                    // Tapi aturan itu juga mengunci sesi Google BASI di
                    // HP: backup segar dari desktop (Gmail sudah login)
                    // tidak bisa masuk karena cookie Google lama di HP
                    // bernama sama -> Muse masuk, Gmail minta login
                    // ulang. Bila user memilih eksplisit "pakai sesi
                    // dari file", cookie Google/Gmail file menggantikan
                    // varian basi di slot ini; cookie lain (Muse dll)
                    // tetap yang di HP menang.
                    cookies = mergeImportCookies(existing.cookies, acc.cookies, useFileGoogleSession),
                    visitedOrigins = (existing.visitedOrigins + acc.visitedOrigins +
                        if ((acc.cookies + existing.cookies).any { isGoogleCookie(normalizeCookie(it)) }) googleAuthOrigins else emptyList()
                    ).distinct()
                )
            }
        }
        val next = withDefaultTabPins(current.copy(
            services = mergedServices,
            accounts = currentById.values.toList(),
            tabPinsSet = current.tabPinsSet || imported.tabPinsSet,
            batterySaver = current.batterySaver || imported.batterySaver,
            // Backup baru membawa pilihan tema eksplisit; backup lama
            // tanpa field tema tidak mengubah tema HP sekarang.
            darkMode = if (imported.darkModeSet) imported.darkMode else current.darkMode,
            darkModeSet = current.darkModeSet || imported.darkModeSet,
            // Saklar 55: pilihan eksplisit file menang; backup lama
            // tanpa field tidak mengubah saklar HP sekarang.
            lockSwitchOn = if (imported.lockSwitchSet) imported.lockSwitchOn else current.lockSwitchOn,
            lockSwitchSet = current.lockSwitchSet || imported.lockSwitchSet,
            commandRoles = current.commandRoles + imported.commandRoles,
            commandMainSlotId = imported.commandMainSlotId ?: current.commandMainSlotId,
            commandSelectedIds = imported.commandSelectedIds.ifEmpty { current.commandSelectedIds }
        ))
        saveState(next)
        return SyncImportResult(next, importedNet)
    }

    private fun netSettingsToJson(s: NetSettings): JSONObject = JSONObject().apply {
        put("mode", s.mode.name)
        put("proxyType", s.proxyType)
        put("proxyHost", s.proxyHost)
        put("proxyPort", s.proxyPort)
        put("proxyUser", s.proxyUser)
        put("proxyPass", s.proxyPass)
        put("sshHost", s.sshHost)
        put("sshPort", s.sshPort)
        put("sshUser", s.sshUser)
        put("sshPass", s.sshPass)
        put("strictLock", s.strictLock)
        put("blockIdForMuse", s.blockIdForMuse)
        put("allowThirdPartyCookies", s.allowThirdPartyCookies)
    }

    private fun parseNetSettings(o: JSONObject): NetSettings {
        val mode = try {
            TunnelMode.valueOf(o.optString("mode", TunnelMode.DIRECT.name))
        } catch (_: Exception) {
            TunnelMode.DIRECT
        }
        return NetworkTunnel.normalizeSettings(NetSettings(
            mode = mode,
            proxyType = o.optString("proxyType", "SOCKS5"),
            proxyHost = o.optString("proxyHost", "127.0.0.1"),
            proxyPort = o.optInt("proxyPort", 1080),
            proxyUser = o.optString("proxyUser", ""),
            proxyPass = o.optString("proxyPass", ""),
            sshHost = o.optString("sshHost", ""),
            sshPort = o.optInt("sshPort", 22),
            sshUser = o.optString("sshUser", ""),
            sshPass = o.optString("sshPass", ""),
            // Format file tidak berubah. Musepisu 1/2 menetralkan
            // gerbang lama; Musepisu45 mengaktifkan kunci dan
            // mengarahkan DIRECT lama ke SSH/proxy.
            strictLock = o.optBoolean("strictLock", false),
            blockIdForMuse = o.optBoolean("blockIdForMuse", false),
            allowThirdPartyCookies = o.optBoolean("allowThirdPartyCookies", true)
        ))
    }

    fun exportAccountCookiesJson(account: AccountSlot): String {
        val arr = JSONArray()
        for (c in account.cookies) {
            arr.put(JSONObject().apply {
                put("url", c.url)
                put("domain", c.domain)
                put("name", c.name)
                put("value", c.value)
                put("path", c.path)
            })
        }
        return arr.toString(2)
    }

    fun parseImportedCookies(raw: String, fallbackUrl: String): List<CookieEntry> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        val list = mutableListOf<CookieEntry>()

        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            val arr = if (trimmed.startsWith("[")) JSONArray(trimmed)
            else JSONObject(trimmed).optJSONArray("cookies") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name")
                val value = obj.optString("value")
                if (name.isBlank()) continue
                val domain = obj.optString("domain").ifBlank { extractHost(fallbackUrl) }
                val cleanHost = domain.trimStart('.')
                val url = obj.optString("url").ifBlank { "https://$cleanHost" }
                val path = obj.optString("path", "/")
                list.add(CookieEntry(url, domain, name, value, path))
            }
        } else {
            trimmed.lines().forEach { line ->
                val l = line.trim()
                if (l.isNotEmpty() && !l.startsWith("#")) {
                    val parts = l.split("\t")
                    if (parts.size >= 7) {
                        val domain = parts[0].trim()
                        val path = parts[2].trim().ifBlank { "/" }
                        val name = parts[5].trim()
                        val value = parts[6].trim()
                        if (name.isNotEmpty()) {
                            list.add(CookieEntry("https://${domain.trimStart('.')}", domain, name, value, path))
                        }
                    }
                }
            }
        }
        return list
    }

    /** Gabung dua daftar cookie; daftar kedua menang. Identitas
     *  cookie dinormalkan dulu (domain keluarga + nama, path tidak
     *  membedakan) supaya varian domain/path dari file backup lama
     *  atau export desktop tidak hidup berdampingan dengan cookie
     *  segar bernama sama. Dipakai import sebagai
     *  mergeCookieLists(fileImport, cookieHP): cookie HP menang,
     *  file hanya mengisi yang kosong. */
    fun mergeCookieLists(oldList: List<CookieEntry>, newList: List<CookieEntry>): List<CookieEntry> {
        val map = LinkedHashMap<String, CookieEntry>()
        for (c in oldList) { val n = normalizeCookie(c); map[cookieKey(n)] = n }
        for (c in newList) { val n = normalizeCookie(c); map[cookieKey(n)] = n }
        return map.values.toList()
    }

    /** Merge import per slot. Default (useFileGoogleSession=false):
     *  cookie HP menang semua, file hanya mengisi kosong.
     *  Pilihan eksplisit user "pakai sesi dari file": bila file
     *  membawa cookie Google untuk slot ini, SELURUH cookie Google
     *  lama di HP dibuang dan diganti punya file (ternormalisasi,
     *  termasuk __Host- host-only), supaya sesi Gmail segar dari
     *  desktop benar-benar terpasang. Cookie non-Google tetap HP
     *  menang. File tanpa cookie Google tidak menghapus apa pun. */
    fun mergeImportCookies(
        existing: List<CookieEntry>,
        imported: List<CookieEntry>,
        useFileGoogleSession: Boolean
    ): List<CookieEntry> {
        val fileHasGoogle = imported.any { isGoogleCookie(normalizeCookie(it)) }
        if (!useFileGoogleSession || !fileHasGoogle) {
            return mergeCookieLists(imported, existing)
        }
        val existingNonGoogle = existing.filter { !isGoogleCookie(normalizeCookie(it)) }
        return mergeCookieLists(imported, existingNonGoogle)
    }

    suspend fun snapshotActiveCookiesToAccount(accountId: String, extraOrigins: Collection<String>) {
        cookieMutex.withLock { snapshotLocked(accountId, extraOrigins) }
    }

    private suspend fun snapshotLocked(accountId: String, extraOrigins: Collection<String>) {
        val state = loadState()
        // Penjaga balapan: cookie global sekarang milik akun aktif.
        // Snapshot untuk akun lain akan menangkap cookie akun yang
        // salah, jadi lewati. (Snapshot saat tutup/ganti akun terjadi
        // selagi akun itu masih aktif, jadi tetap jalan.)
        val active = state.activeAccountId
        if (active != null && active != accountId) return
        val target = state.accounts.find { it.id == accountId } ?: return
        val svc = state.services.find { it.id == target.serviceId }

        val visitedHosts = (target.visitedOrigins + extraOrigins).map { extractHost(it) }
        // Slot yang pernah login Google di Split (punya cookie Google
        // tersimpan) tetap relevan walau visitedOrigins-nya belum
        // mencatat origin Google, mis. hasil import backup: snapshot
        // harus menangkap SEMUA origin Google, bukan hanya yang
        // kebetulan tercatat.
        val isGoogleService = svc != null && isGoogleHost(extractHost(svc.url)) ||
            visitedHosts.any { isGoogleHost(it) } ||
            target.cookies.any { isGoogleCookie(normalizeCookie(it)) }
        val isFacebookService = svc != null && extractHost(svc.url).endsWith("facebook.com") ||
            visitedHosts.any { it.endsWith("facebook.com") }

        val origins = LinkedHashSet<String>().apply {
            svc?.url?.let { add(normalizeOrigin(it)) }
            // Origin auth keluarga relevan SEBELUM visited: nilai dari
            // accounts/mail menang dedupe atas salinan www. Origin
            // auth hanya untuk keluarga yang relevan: dulu origin
            // Google/Facebook ditangkap untuk SEMUA akun, cookie bisa
            // nyangkut ke slot layanan lain.
            if (isGoogleService) googleAuthOrigins.forEach { add(it) }
            if (isFacebookService) facebookAuthOrigins.forEach { add(it) }
            target.visitedOrigins.forEach { add(normalizeOrigin(it)) }
            extraOrigins.forEach { add(normalizeOrigin(it)) }
        }

        val captured = withContext(Dispatchers.Main) {
            val cm = CookieManager.getInstance()
            val out = mutableListOf<CookieEntry>()
            val seen = HashSet<String>()
            for (origin in origins) {
                val raw = cm.getCookie(origin) ?: continue
                val host = extractHost(origin)
                val domain = storageDomainFor(host)
                raw.split(";").forEach { pair ->
                    val idx = pair.indexOf('=')
                    if (idx > 0) {
                        val name = pair.substring(0, idx).trim()
                        val value = pair.substring(idx + 1).trim()
                        // __Host- wajib host-only, jangan digabung ke domain induk.
                        val entryDomain = if (name.startsWith("__Host-")) host else domain
                        val key = "$entryDomain|$name"
                        if (name.isNotEmpty() && seen.add(key)) {
                            out.add(CookieEntry(origin, entryDomain, name, value, "/"))
                        }
                    }
                }
            }
            // Paksa cookie store menulis ke disk sekarang: login yang
            // baru selesai tidak hilang kalau proses dimatikan Android.
            try { cm.flush() } catch (_: Exception) {}
            out
        }

        // Ganti (bukan gabung buta) cookie untuk domain yang berhasil
        // ditangkap: cookie yang sudah dihapus/di-logout situs atau
        // dirotasi tidak boleh hidup lagi dari salinan lama. Domain
        // yang tangkapannya kosong dipertahankan (halaman mungkin
        // belum sempat muat, jangan hapus sesi tersimpan).
        val capturedDomains = captured.map { it.domain }.toSet()
        // Pengaman tangkapan parsial: bila cookie Google tersimpan
        // punya cookie auth inti tapi tangkapan kali ini tidak
        // (halaman belum sempat memulihkan sesi penuh), jangan hapus
        // sesi Google tersimpan — gabungkan saja, tangkapan menang
        // per nama. Tanpa ini satu snapshot parsial menghapus cookie
        // accounts/mail dan menyisakan avatar saja.
        val coreGoogleNames = setOf("SID", "__Secure-1PSID", "__Secure-3PSID")
        val storedHasGoogleAuth = target.cookies.any {
            val n = normalizeCookie(it); isGoogleCookie(n) && n.name in coreGoogleNames
        }
        val capturedHasGoogleAuth = captured.any { isGoogleCookie(it) && it.name in coreGoogleNames }
        val keepStoredGoogle = storedHasGoogleAuth && !capturedHasGoogleAuth
        val retained = target.cookies.filter { old ->
            val n = normalizeCookie(old)
            (keepStoredGoogle && isGoogleCookie(n)) || n.domain !in capturedDomains
        }
        val merged = mergeCookieLists(retained, captured)
        // Baca state segar sebelum simpan supaya tidak menimpa
        // perubahan lain (mis. activeAccountId) yang terjadi barusan.
        // Origin layanan + auth Google diprioritaskan di depan supaya
        // tidak terpotong batas 30 oleh origin kunjungan lain.
        val fresh = loadState()
        val updatedAccounts = fresh.accounts.map {
            if (it.id == accountId) it.copy(cookies = merged, visitedOrigins = origins.toList().take(30)) else it
        }
        saveState(fresh.copy(accounts = updatedAccounts))
    }

    suspend fun prepareWebViewForAccount(targetAccountId: String, extraOriginsBeforeSwitch: Collection<String>) {
        cookieMutex.withLock {
            val state = loadState()
            val previousId = state.activeAccountId
            if (previousId != null) {
                // Selalu snapshot akun sebelumnya (termasuk membuka
                // akun yang sama lagi) sebelum cookie global
                // dibersihkan, supaya cookie login terbaru, termasuk
                // Google/Gmail dari Split, tidak hilang.
                snapshotLocked(previousId, extraOriginsBeforeSwitch)
            }
            val freshState = loadState()
            val targetAccount = freshState.accounts.find { it.id == targetAccountId } ?: return@withLock
            // Selalu bersihkan store sebelum inject, juga untuk akun
            // yang sama: varian cookie basi beda domain/path yang
            // tertinggal di store (mis. sisa sebelum import) tidak
            // boleh ikut terkirim berdampingan dengan sesi segar.
            clearCookiesOnly()
            // Inject SELALU, termasuk membuka akun yang sama lagi:
            // setelah proses aplikasi mati, cookie sesi di store bisa
            // kosong walau activeAccountId masih menunjuk akun ini;
            // dulu early-return membuat minta login ulang.
            injectCookies(targetAccount.cookies)
            saveState(freshState.copy(activeAccountId = targetAccountId))
        }
    }

    suspend fun clearCookiesOnly() {
        withContext(Dispatchers.Main) {
            val cm = CookieManager.getInstance()
            suspendCancellableCoroutine<Unit> { cont ->
                cm.removeAllCookies {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        }
    }

    suspend fun clearWebViewSession() {
        clearCookiesOnly()
        withContext(Dispatchers.Main) {
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
        }
    }

    private suspend fun injectCookies(cookies: List<CookieEntry>) {
        if (cookies.isEmpty()) return
        withContext(Dispatchers.Main) {
            val cm = CookieManager.getInstance()
            // Cookie pihak ketiga diatur per WebView di
            // BrowserActivity.setupWebView (sejak v1.4 selalu menyala).
            cm.setAcceptCookie(true)
            for (raw in cookies) {
                // Normalkan dulu: cookie Google dari file lama/desktop
                // terpasang sebagai .google.com (terlihat di accounts,
                // mail, drive, www), dan __Host- terpasang di host
                // asalnya, bukan di google.com.
                val c = normalizeCookie(raw)
                val cleanHost = c.domain.trimStart('.').ifBlank { extractHost(c.url) }
                val scheme = if (c.url.startsWith("http://")) "http" else "https"
                val targetUrl = "$scheme://$cleanHost"
                val isHost = c.name.startsWith("__Host-")
                val isSecure = isHost || c.name.startsWith("__Secure-")
                val domainAttr = if (!isHost && c.domain.startsWith(".")) "; Domain=${c.domain}" else ""
                val secureAttr = if (isSecure) "; Secure" else ""
                val pathAttr = if (isHost) "/" else c.path.ifBlank { "/" }
                // Max-Age panjang: tanpa ini cookie hasil inject adalah
                // cookie sesi yang dibuang saat proses WebView mati,
                // salah satu penyebab minta login ulang.
                val cookieStr = "${c.name}=${c.value}; Path=$pathAttr$domainAttr$secureAttr; Max-Age=31536000"
                cm.setCookie(targetUrl, cookieStr)
            }
            try { cm.flush() } catch (_: Exception) {}
        }
    }

    fun normalizeOrigin(url: String): String {
        return try {
            val u = URI(url)
            val scheme = u.scheme ?: "https"
            val host = u.host ?: return url
            val port = if (u.port > 0) ":${u.port}" else ""
            "$scheme://$host$port"
        } catch (e: Exception) { url }
    }

    fun extractHost(url: String): String {
        return try {
            URI(url).host ?: url.removePrefix("https://").removePrefix("http://").substringBefore("/")
        } catch (e: Exception) { url }
    }

    private fun serializeStateJson(state: AppState): JSONObject {
        val root = JSONObject()
        root.put("activeAccountId", state.activeAccountId ?: JSONObject.NULL)
        root.put("tabPinsSet", state.tabPinsSet)
        root.put("batterySaver", state.batterySaver)
        root.put("darkMode", state.darkMode)
        root.put("darkModeSet", state.darkModeSet)
        root.put("lockSwitchOn", state.lockSwitchOn)
        root.put("lockSwitchSet", state.lockSwitchSet)
        root.put("commandRoles", JSONObject(state.commandRoles))
        root.put("commandMainSlotId", state.commandMainSlotId ?: JSONObject.NULL)
        root.put("commandSelectedIds", JSONArray(state.commandSelectedIds))
        val svcArr = JSONArray()
        for (s in state.services) {
            svcArr.put(JSONObject().apply {
                put("id", s.id); put("name", s.name); put("url", s.url)
                put("category", s.category.name); put("badgeColorHex", s.badgeColorHex); put("isCustom", s.isCustom)
            })
        }
        root.put("services", svcArr)
        val accArr = JSONArray()
        for (a in state.accounts) {
            accArr.put(JSONObject().apply {
                put("id", a.id); put("serviceId", a.serviceId); put("label", a.label)
                put("isFavorite", a.isFavorite); put("isTabPinned", a.isTabPinned)
                put("visitedOrigins", JSONArray(a.visitedOrigins))
                val cArr = JSONArray()
                for (c in a.cookies) {
                    cArr.put(JSONObject().apply {
                        put("url", c.url); put("domain", c.domain); put("name", c.name); put("value", c.value); put("path", c.path)
                    })
                }
                put("cookies", cArr)
            })
        }
        root.put("accounts", accArr)
        return root
    }

    private fun parseStateJson(root: JSONObject): AppState {
        val activeId = if (root.isNull("activeAccountId")) null else root.optString("activeAccountId", "").ifBlank { null }
        val services = mutableListOf<ServiceDef>()
        val svcArr = root.optJSONArray("services") ?: JSONArray()
        for (i in 0 until svcArr.length()) {
            val o = svcArr.optJSONObject(i) ?: continue
            val cat = try { ServiceCategory.valueOf(o.optString("category", "AI")) } catch (_: Exception) { ServiceCategory.AI }
            services.add(ServiceDef(o.getString("id"), o.getString("name"), o.getString("url"), cat, o.optLong("badgeColorHex", 0xFF3B82F6), o.optBoolean("isCustom", false)))
        }
        // Layanan bawaan memakai definisi terbaru (nama/URL/kategori)
        // supaya perbaikan URL berlaku juga di instalasi lama; layanan
        // custom pengguna dipertahankan apa adanya.
        val defaultsById = DefaultCatalog.defaultServices.associateBy { it.id }
        val refreshed = services.map { svc ->
            val def = defaultsById[svc.id]
            if (def != null && !svc.isCustom) def else svc
        }
        val finalServices = if (refreshed.isEmpty()) DefaultCatalog.defaultServices
            else (refreshed + DefaultCatalog.defaultServices).distinctBy { it.id }

        val accounts = mutableListOf<AccountSlot>()
        val accArr = root.optJSONArray("accounts") ?: JSONArray()
        for (i in 0 until accArr.length()) {
            val o = accArr.optJSONObject(i) ?: continue
            val origins = mutableListOf<String>()
            val oArr = o.optJSONArray("visitedOrigins") ?: JSONArray()
            for (j in 0 until oArr.length()) origins.add(oArr.optString(j))
            val cookies = mutableListOf<CookieEntry>()
            val cArr = o.optJSONArray("cookies") ?: JSONArray()
            for (j in 0 until cArr.length()) {
                val co = cArr.optJSONObject(j) ?: continue
                cookies.add(CookieEntry(co.optString("url"), co.optString("domain"), co.optString("name"), co.optString("value"), co.optString("path", "/")))
            }
            accounts.add(AccountSlot(o.getString("id"), o.getString("serviceId"), o.getString("label"), o.optBoolean("isFavorite", false), o.optBoolean("isTabPinned", false), cookies, origins))
        }
        val roles = mutableMapOf<String, String>()
        root.optJSONObject("commandRoles")?.let { obj ->
            obj.keys().forEach { k -> roles[k] = obj.optString(k) }
        }
        val selected = mutableListOf<String>()
        root.optJSONArray("commandSelectedIds")?.let { arr ->
            for (i in 0 until arr.length()) selected.add(arr.optString(i))
        }
        return AppState(
            services = finalServices,
            accounts = accounts,
            activeAccountId = activeId,
            tabPinsSet = root.optBoolean("tabPinsSet", false),
            batterySaver = root.optBoolean("batterySaver", false),
            darkMode = root.optBoolean("darkMode", false),
            darkModeSet = root.optBoolean("darkModeSet", root.has("darkMode")),
            lockSwitchOn = root.optBoolean("lockSwitchOn", false),
            lockSwitchSet = root.optBoolean("lockSwitchSet", root.has("lockSwitchOn")),
            commandRoles = roles,
            commandMainSlotId = if (root.isNull("commandMainSlotId")) null
                else root.optString("commandMainSlotId", "").ifBlank { null },
            commandSelectedIds = selected.filter { it.isNotBlank() }
        )
    }
}
