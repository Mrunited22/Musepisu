package com.mrunited.musepisu.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mrunited.musepisu.data.IpStatus
import com.mrunited.musepisu.data.NetSettings
import com.mrunited.musepisu.data.SshTunnel
import com.mrunited.musepisu.BuildConfig
import com.mrunited.musepisu.data.NetworkTunnel
import com.mrunited.musepisu.data.TunnelMode
import com.mrunited.musepisu.data.TunnelLock
import com.mrunited.musepisu.model.AccountSlot
import com.mrunited.musepisu.model.ServiceDef
import com.mrunited.musepisu.ui.theme.*

@Composable
fun ServiceGroupCard(
    service: ServiceDef,
    accounts: List<AccountSlot>,
    isExpanded: Boolean,
    onToggleExpand: () -> Unit,
    onAddSlot: () -> Unit,
    onOpenAccount: (AccountSlot) -> Unit,
    onPressDownAccount: (AccountSlot) -> Unit = {},
    onToggleFavorite: (AccountSlot) -> Unit,
    onToggleTab: (AccountSlot) -> Unit = {},
    onMoreClick: (AccountSlot) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(CardWhite)
            .border(1.dp, BorderSoft, RoundedCornerShape(24.dp))
            .padding(12.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggleExpand() }
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(service.badgeColorHex))
            ) {
                Text(service.name.take(1).uppercase(), color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 18.sp)
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(service.name, color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text("${accounts.size}/100 slot", color = TextSecondary, fontSize = 12.sp)
            }
            IconButton(
                onClick = onAddSlot,
                modifier = Modifier.size(34.dp).clip(CircleShape).border(1.5.dp, AccentBlue, CircleShape)
            ) {
                Icon(Icons.Default.Add, contentDescription = "Tambah Slot", tint = AccentBlue, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(6.dp))
            Icon(
                imageVector = if (isExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                tint = TextSecondary
            )
        }

        if (isExpanded && accounts.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            val rows = accounts.chunked(2)
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                rows.forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        pair.forEach { acc ->
                            Box(modifier = Modifier.weight(1f)) {
                                AccountCard(
                                    account = acc,
                                    badgeColor = Color(service.badgeColorHex),
                                    badgeLetter = service.name.take(1).uppercase(),
                                    onOpen = { onOpenAccount(acc) },
                                    onPressDown = { onPressDownAccount(acc) },
                                    onToggleFav = { onToggleFavorite(acc) },
                                    onToggleTab = { onToggleTab(acc) },
                                    onMore = { onMoreClick(acc) }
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

@Composable
fun AccountCard(
    account: AccountSlot,
    badgeColor: Color,
    badgeLetter: String,
    onOpen: () -> Unit,
    onPressDown: () -> Unit = {},
    onToggleFav: () -> Unit,
    onToggleTab: () -> Unit = {},
    onMore: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(CardSoft)
            .border(1.dp, BorderSoft, RoundedCornerShape(20.dp))
            .padding(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(26.dp).clip(RoundedCornerShape(7.dp)).background(badgeColor)
            ) {
                Text(badgeLetter, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
            Spacer(Modifier.width(6.dp))
            Text(
                text = account.label,
                color = TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = Icons.Default.Star,
                contentDescription = "Favorit",
                tint = if (account.isFavorite) AccentBlue else BorderSoft,
                modifier = Modifier.size(20.dp).clickable { onToggleFav() }
            )
        }

        Spacer(Modifier.height(10.dp))

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Brush.horizontalGradient(listOf(Color(0xFFF9734F), Color(0xFF7C6CE0))))
                    .pointerInput(account.id) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (event.changes.any { it.pressed && !it.previousPressed }) {
                                    onPressDown()
                                }
                            }
                        }
                    }
                    .clickable { onOpen() }
                    .padding(vertical = 8.dp)
            ) {
                Text("BUKA", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 13.sp)
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(CardWhite)
                    .border(1.dp, BorderSoft, RoundedCornerShape(10.dp))
                    .clickable { onMore() }
            ) {
                Icon(Icons.Default.MoreVert, contentDescription = "Menu", tint = AccentBlue, modifier = Modifier.size(18.dp))
            }
        }

        Spacer(Modifier.height(8.dp))

        // Pin ke bar tab browser: akun yang di-pin bisa dipindah
        // satset dari dalam Muse tanpa keluar dashboard.
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 36.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (account.isTabPinned) AccentBlue else CardWhite)
                .border(1.dp, if (account.isTabPinned) AccentBlue else BorderSoft, RoundedCornerShape(12.dp))
                .clickable { onToggleTab() }
                .padding(vertical = 7.dp)
        ) {
            Text(
                if (account.isTabPinned) "✓ Masuk Tab" else "+ Masuk ke Tab",
                color = if (account.isTabPinned) Color.White else TextSecondary,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
fun NetworkTunnelDialog(
    initial: NetSettings,
    ipStatus: IpStatus,
    onDismiss: () -> Unit,
    onSave: (NetSettings) -> Unit,
    onConnectSsh: (NetSettings) -> Unit,
    onDisconnectSsh: () -> Unit,
    onRefreshIp: (NetSettings) -> Unit
) {
    var mode by remember { mutableStateOf(NetworkTunnel.normalizeSettings(initial).mode) }
    var proxyType by remember { mutableStateOf(initial.proxyType) }
    var proxyHost by remember { mutableStateOf(initial.proxyHost) }
    var proxyPort by remember { mutableStateOf(initial.proxyPort.toString()) }
    var proxyUser by remember { mutableStateOf(initial.proxyUser) }
    var proxyPass by remember { mutableStateOf(initial.proxyPass) }
    var sshHost by remember { mutableStateOf(initial.sshHost) }
    var sshPort by remember { mutableStateOf(initial.sshPort.toString()) }
    var sshUser by remember { mutableStateOf(initial.sshUser) }
    var sshPass by remember { mutableStateOf(initial.sshPass) }

    val sshRunning by SshTunnel.isRunning
    val sshConnecting by SshTunnel.isConnecting
    val sshStatus by SshTunnel.statusText

    fun current() = NetworkTunnel.normalizeSettings(NetSettings(
        mode = mode,
        proxyType = proxyType,
        proxyHost = proxyHost.trim(),
        proxyPort = proxyPort.toIntOrNull() ?: 1080,
        proxyUser = proxyUser.trim(),
        proxyPass = proxyPass,
        sshHost = sshHost.trim(),
        sshPort = sshPort.toIntOrNull() ?: 22,
        sshUser = sshUser.trim(),
        sshPass = sshPass,
        strictLock = TunnelLock.isLocked(),
        blockIdForMuse = TunnelLock.isLocked(),
        allowThirdPartyCookies = !TunnelLock.isLocked()
    ))

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardWhite,
        title = { Text(when { BuildConfig.HAS_LOCK_SWITCH && TunnelLock.isLocked() -> "Musepisu55: Kunci ON — SSH / Proxy / VPN"; BuildConfig.HAS_LOCK_SWITCH -> "Musepisu55: Mode Normal — SSH & Proxy"; TunnelLock.isLocked() -> "Musepisu45: SSH / Proxy / VPN Terkunci"; else -> "Jaringan: SSH & Proxy" }, color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                // Live IP Box
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(CardSoft)
                        .border(1.dp, BorderSoft, RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    val info = when {
                        ipStatus.loading -> "Mengecek IP & negara..."
                        ipStatus.error != null -> ipStatus.error
                        ipStatus.ip.isNotBlank() -> "${ipStatus.flag} ${ipStatus.country} • ${ipStatus.ip}"
                        else -> "Belum dicek"
                    }
                    Text(info, color = AccentBlue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    IconButton(onClick = { onRefreshIp(current()) }, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.Refresh, contentDescription = "Cek IP", tint = AccentBlue, modifier = Modifier.size(18.dp))
                    }
                }

                // Mode Selector
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    TunnelMode.entries.filter {
                        if (TunnelLock.isLocked()) it != TunnelMode.DIRECT
                        else it != TunnelMode.EXTERNAL_VPN
                    }.forEach { m ->
                        val selected = mode == m
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) AccentBlue else CardSoft)
                                .border(1.dp, if (selected) AccentBlue else BorderSoft, RoundedCornerShape(10.dp))
                                .clickable { mode = m }
                                .padding(vertical = 8.dp)
                        ) {
                            Text(
                                text = if (TunnelLock.isLocked()) when (m) {
                                    TunnelMode.SSH -> "SSH"
                                    TunnelMode.PROXY -> "Proxy"
                                    TunnelMode.EXTERNAL_VPN -> "VPN Luar"
                                    TunnelMode.DIRECT -> m.label
                                } else m.label,
                                color = if (selected) Color.White else TextSecondary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                        }
                    }
                }

                if (mode == TunnelMode.DIRECT) {
                    Text(
                        "SSH mati: halaman jalan direct memakai koneksi normal HP. " +
                            "Muse bisa menolak wilayah bila IP Indonesia; nyalakan SSH bila itu terjadi.",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                } else if (mode == TunnelMode.SSH) {
                    Text(
                        if (TunnelLock.isLocked())
                            "SSH required. Pages unlock only after exit country and timezone are verified non-Indonesia. Disconnect locks the page, reconnects the same server, verifies again, then unlocks."
                        else
                            "SSH opsional. Isi akun SSH (Port 22 / Dropbear 143) dari situs SSH gratis 3/7 hari. " +
                            "SSH menyala = halaman lewat tunnel; SSH putus = halaman tetap jalan direct dan menyambung ulang otomatis.",
                        color = TextSecondary,
                        fontSize = 11.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = sshHost,
                            onValueChange = { sshHost = it },
                            label = { Text("Host / IP") },
                            singleLine = true,
                            modifier = Modifier.weight(2f)
                        )
                        OutlinedTextField(
                            value = sshPort,
                            onValueChange = { sshPort = it.filter { ch -> ch.isDigit() } },
                            label = { Text("Port") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = sshUser,
                            onValueChange = { sshUser = it },
                            label = { Text("Username") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = sshPass,
                            onValueChange = { sshPass = it },
                            label = { Text("Password") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Text(
                        "Status SSH: $sshStatus",
                        color = if (sshRunning) Color(0xFF1F9D6B) else TextSecondary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Button(
                        onClick = {
                            if (sshRunning) onDisconnectSsh() else onConnectSsh(current())
                        },
                        enabled = !sshConnecting,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (sshRunning) Color(0xFFDC2626) else AccentBlue,
                            contentColor = Color.White
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = when {
                                sshConnecting -> "MENGHUBUNGKAN..."
                                sshRunning -> "PUTUSKAN SSH"
                                else -> "CONNECT SSH"
                            },
                            fontWeight = FontWeight.Bold
                        )
                    }
                } else if (mode == TunnelMode.EXTERNAL_VPN) {
                    Text(
                        "Turn on your external VPN app first (WireGuard, OpenVPN, or another VPN) " +
                            "with a non-Indonesia server, then save and refresh the IP check. " +
                            "Pages unlock only after Android reports an active VPN and the exit " +
                            "country/timezone are verified non-Indonesia. If the VPN drops, " +
                            "the page locks immediately and never falls back to your real IP.\n\n" +
                            "Strongest kill switch: in Android Settings > Network & internet > VPN, " +
                            "enable Always-on VPN and Block connections without VPN for that VPN app. " +
                            "If the VPN app uses split tunneling, Musepisu45 must be included in the VPN.",
                        color = TextSecondary,
                        fontSize = 11.sp
                    )
                } else {
                    if (TunnelLock.isLocked()) {
                        Text(
                            "Proxy required. Pages unlock only after exit country and timezone are verified non-Indonesia. A dead/changed proxy locks the page; never direct.",
                            color = TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        FilterChip(selected = proxyType == "SOCKS5", onClick = { proxyType = "SOCKS5" }, label = { Text("SOCKS5") })
                        FilterChip(selected = proxyType == "HTTP", onClick = { proxyType = "HTTP" }, label = { Text("HTTP") })
                        TextButton(onClick = { proxyHost = "127.0.0.1"; proxyPort = "1080"; proxyType = "SOCKS5" }) {
                            Text("Termux", color = AccentBlue, fontSize = 12.sp)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = proxyHost,
                            onValueChange = { proxyHost = it },
                            label = { Text("Host / IP") },
                            singleLine = true,
                            modifier = Modifier.weight(2f)
                        )
                        OutlinedTextField(
                            value = proxyPort,
                            onValueChange = { proxyPort = it.filter { ch -> ch.isDigit() } },
                            label = { Text("Port") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (proxyType == "HTTP") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = proxyUser,
                                onValueChange = { proxyUser = it },
                                label = { Text("User") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = proxyPass,
                                onValueChange = { proxyPass = it },
                                label = { Text("Pass") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }

            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(current()) }) { Text("SIMPAN", color = AccentBlue) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("TUTUP", color = TextSecondary) }
        }
    )
}

@Composable
fun AboutOnepisuDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardWhite,
        title = { Text(when { BuildConfig.HAS_COMMAND_BOARD -> "Musepisu55 v${BuildConfig.VERSION_NAME}"; TunnelLock.isLocked() -> "Musepisu45 v${BuildConfig.VERSION_NAME}"; BuildConfig.IS_SECOND -> "Musepisu 2 v${BuildConfig.VERSION_NAME}"; else -> "Musepisu v${BuildConfig.VERSION_NAME}" }, color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Text(
                text = "Semua akun Muse dalam satu aplikasi, fokus Muse saja.\n\n" +
                    "• Multi-Akun Muse: 9 slot akun Muse siap pakai, klik + untuk menambah slot. Akun terakhir tetap hidup di latar belakang, jadi pindah akun terasa instan.\n\n" +
                    if (TunnelLock.isLocked())
                        "• Locked Outside Indonesia: SSH, proxy, or external VPN only, never direct. Pages unlock after exit country/timezone verification. Disconnect/network change locks and blanks the page, then verifies again before unlocking. For external VPN, enable Android Always-on VPN + Block connections without VPN for the strongest kill switch. JS timezone/locale follow the verified exit on a best-effort basis.\n\n"
                    else
                        "• Mode Bebas + SSH Opsional: klik akun langsung membuka halaman, tanpa pemeriksaan IP dan tanpa blokir. SSH menyala = lewat tunnel, SSH mati/putus = direct (Muse bisa menolak wilayah IP Indonesia). Atur di menu Jaringan.\n\n" +
                    "• Fullscreen & Split Screen: Di dalam browser, tekan tombol Full untuk layar penuh 100% atau Split untuk Google 55%/45%.\n\n" +
                    "• Sync Offline: Export Sync terenkripsi password dan ikut membawa pengaturan SSH, jadi pindah HP tinggal Import dan masukkan password. File lama tanpa password tetap bisa diimport.",
                color = TextSecondary,
                fontSize = 13.sp,
                lineHeight = 19.sp
            )
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("TUTUP", color = AccentBlue) }
        }
    )
}
