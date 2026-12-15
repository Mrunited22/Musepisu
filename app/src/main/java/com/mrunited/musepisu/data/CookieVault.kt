package com.mrunited.musepisu.data

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import com.mrunited.musepisu.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import kotlin.coroutines.resume

class CookieVault(private val context: Context) {

    private val stateFile = File(context.filesDir, "musepisu_state.json")

    private val commonAuthOrigins = listOf(
        "https://accounts.google.com",
        "https://www.google.com",
        "https://mail.google.com",
        "https://m.facebook.com",
        "https://www.facebook.com"
    )

    fun loadState(): AppState {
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
                loaded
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
                val merged = loaded.copy(
                    services = loaded.services + missingServices,
                    accounts = loaded.accounts + newAccounts
                )
                saveState(merged)
                merged
            }
        } catch (e: Exception) {
            DefaultCatalog.createInitialState()
        }
    }

    fun saveState(state: AppState) {
        stateFile.writeText(serializeStateJson(state).toString())
    }

    fun exportSyncJson(state: AppState): String = serializeStateJson(state).toString(2)

    fun importSyncJson(rawJson: String, current: AppState): AppState {
        val imported = parseStateJson(JSONObject(rawJson))
        val mergedServices = (current.services + imported.services).distinctBy { it.id }

        val currentById = current.accounts.associateBy { it.id }.toMutableMap()
        for (acc in imported.accounts) {
            val existing = currentById[acc.id]
            if (existing == null) {
                currentById[acc.id] = acc
            } else {
                currentById[acc.id] = existing.copy(
                    isFavorite = existing.isFavorite || acc.isFavorite,
                    cookies = mergeCookieLists(existing.cookies, acc.cookies),
                    visitedOrigins = (existing.visitedOrigins + acc.visitedOrigins).distinct()
                )
            }
        }
        val next = current.copy(services = mergedServices, accounts = currentById.values.toList())
        saveState(next)
        return next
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

    fun mergeCookieLists(oldList: List<CookieEntry>, newList: List<CookieEntry>): List<CookieEntry> {
        val map = LinkedHashMap<String, CookieEntry>()
        for (c in oldList) map["${c.domain}|${c.name}"] = c
        for (c in newList) map["${c.domain}|${c.name}"] = c
        return map.values.toList()
    }

    suspend fun snapshotActiveCookiesToAccount(accountId: String, extraOrigins: Collection<String>) {
        val state = loadState()
        val target = state.accounts.find { it.id == accountId } ?: return
        val svc = state.services.find { it.id == target.serviceId }

        val origins = LinkedHashSet<String>().apply {
            svc?.url?.let { add(normalizeOrigin(it)) }
            target.visitedOrigins.forEach { add(normalizeOrigin(it)) }
            extraOrigins.forEach { add(normalizeOrigin(it)) }
            commonAuthOrigins.forEach { add(it) }
        }

        val captured = withContext(Dispatchers.Main) {
            val cm = CookieManager.getInstance()
            val out = mutableListOf<CookieEntry>()
            val seen = HashSet<String>()
            for (origin in origins) {
                val raw = cm.getCookie(origin) ?: continue
                val host = extractHost(origin)
                raw.split(";").forEach { pair ->
                    val idx = pair.indexOf('=')
                    if (idx > 0) {
                        val name = pair.substring(0, idx).trim()
                        val value = pair.substring(idx + 1).trim()
                        val key = "$host|$name"
                        if (name.isNotEmpty() && seen.add(key)) {
                            out.add(CookieEntry(origin, host, name, value, "/"))
                        }
                    }
                }
            }
            out
        }

        val merged = mergeCookieLists(target.cookies, captured)
        val updatedAccounts = state.accounts.map {
            if (it.id == accountId) it.copy(cookies = merged, visitedOrigins = origins.toList().takeLast(20)) else it
        }
        saveState(state.copy(accounts = updatedAccounts))
    }

    suspend fun prepareWebViewForAccount(targetAccountId: String, extraOriginsBeforeSwitch: Collection<String>) {
        val state = loadState()
        val previousId = state.activeAccountId
        if (previousId != null && previousId != targetAccountId) {
            snapshotActiveCookiesToAccount(previousId, extraOriginsBeforeSwitch)
        }

        val freshState = loadState()
        val targetAccount = freshState.accounts.find { it.id == targetAccountId } ?: return

        if (previousId != targetAccountId) {
            clearCookiesOnly()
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
            // Di sini tidak ada referensi WebView, jadi pengaturan cookie
            // pihak ketiga tidak bisa diubah dari sini; itu diatur per
            // WebView di BrowserActivity.setupWebView (mati secara bawaan).
            cm.setAcceptCookie(true)
            for (c in cookies) {
                val cleanHost = c.domain.trimStart('.').ifBlank { extractHost(c.url) }
                val scheme = if (c.url.startsWith("http://")) "http" else "https"
                val targetUrl = "$scheme://$cleanHost"
                val isHost = c.name.startsWith("__Host-")
                val isSecure = isHost || c.name.startsWith("__Secure-")
                val domainAttr = if (!isHost && c.domain.startsWith(".")) "; Domain=${c.domain}" else ""
                val secureAttr = if (isSecure) "; Secure" else ""
                val pathAttr = if (isHost) "/" else c.path.ifBlank { "/" }
                val cookieStr = "${c.name}=${c.value}; Path=$pathAttr$domainAttr$secureAttr"
                cm.setCookie(targetUrl, cookieStr)
            }
            cm.flush()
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
                put("isFavorite", a.isFavorite); put("visitedOrigins", JSONArray(a.visitedOrigins))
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
        val finalServices = if (services.isEmpty()) DefaultCatalog.defaultServices else (services + DefaultCatalog.defaultServices).distinctBy { it.id }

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
            accounts.add(AccountSlot(o.getString("id"), o.getString("serviceId"), o.getString("label"), o.optBoolean("isFavorite", false), cookies, origins))
        }
        return AppState(finalServices, accounts, activeId)
    }
}
