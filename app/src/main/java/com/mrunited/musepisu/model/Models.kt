package com.mrunited.musepisu.model

import java.util.UUID

enum class ServiceCategory(val label: String) {
    AI("AI"),
    SOCIAL("Sosial & Mail")
}

data class ServiceDef(
    val id: String,
    val name: String,
    val url: String,
    val category: ServiceCategory,
    val badgeColorHex: Long,
    val isCustom: Boolean = false
)

data class CookieEntry(
    val url: String,
    val domain: String,
    val name: String,
    val value: String,
    val path: String = "/"
)

data class AccountSlot(
    val id: String = UUID.randomUUID().toString(),
    val serviceId: String,
    val label: String,
    val isFavorite: Boolean = false,
    // v1.4.1 tab akun: akun yang user pin masuk bar tab di browser.
    val isTabPinned: Boolean = false,
    val cookies: List<CookieEntry> = emptyList(),
    val visitedOrigins: List<String> = emptyList()
)

data class AppState(
    val services: List<ServiceDef>,
    val accounts: List<AccountSlot>,
    val activeAccountId: String? = null,
    // Sudah pernah ditentukan pilihan tab-nya (oleh user / migrasi
    // awal). False = state lama, tab awal diisi akun yang sudah login.
    val tabPinsSet: Boolean = false,
    // v1.4.2 Mode Hemat Baterai: hanya akun yang dipakai yang hidup.
    val batterySaver: Boolean = false,
    // v1.4.8 Mode Gelap kulit aplikasi. Default pastel terang.
    // darkModeSet membedakan backup lama (belum ada field tema,
    // tema HP sekarang dipertahankan) dari pilihan eksplisit user.
    val darkMode: Boolean = false,
    val darkModeSet: Boolean = false,
    // v1.4.9 Musepisu55: saklar Kunci Luar Negeri + Papan Komando.
    // Field aditif: backup lama tanpa field ini default OFF dan
    // aplikasi lama mengabaikannya. lockSwitchSet membedakan
    // pilihan eksplisit dari backup lama.
    val lockSwitchOn: Boolean = false,
    val lockSwitchSet: Boolean = false,
    val commandRoles: Map<String, String> = emptyMap(),
    val commandMainSlotId: String? = null,
    val commandSelectedIds: List<String> = emptyList()
)

object DefaultCatalog {
    val defaultServices = listOf(
        ServiceDef("museai", "Muse AI", "https://muse.ai", ServiceCategory.AI, 0xFF2563EB)
    )

    fun createInitialState(): AppState {
        val muse = defaultServices.first()
        val initialAccounts = (1..9).map { n ->
            AccountSlot(
                id = "init_museai_$n",
                serviceId = muse.id,
                label = "Akun Muse $n",
                visitedOrigins = listOf(muse.url)
            )
        }
        return AppState(
            services = defaultServices,
            accounts = initialAccounts,
            activeAccountId = null
        )
    }
}
