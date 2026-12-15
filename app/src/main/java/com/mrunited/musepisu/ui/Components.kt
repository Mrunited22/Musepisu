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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mrunited.musepisu.data.IpStatus
import com.mrunited.musepisu.data.NetSettings
import com.mrunited.musepisu.data.SshTunnel
import com.mrunited.musepisu.data.TunnelMode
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
    onToggleFavorite: (AccountSlot) -> Unit,
    onMoreClick: (AccountSlot) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(NavyCard)
            .border(1.dp, NavyBorder, RoundedCornerShape(18.dp))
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
                modifier = Modifier.size(34.dp).clip(CircleShape).border(1.5.dp, GoldAccent, CircleShape)
            ) {
                Icon(Icons.Default.Add, contentDescription = "Tambah Slot", tint = GoldAccent, modifier = Modifier.size(18.dp))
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
                                    onToggleFav = { onToggleFavorite(acc) },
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
    onToggleFav: () -> Unit,
    onMore: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(NavyCardInner)
            .border(1.dp, NavyBorder, RoundedCornerShape(14.dp))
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
                tint = if (account.isFavorite) GoldAccent else NavyBorder,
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
                    .background(Brush.horizontalGradient(listOf(CoralOrange, GoldAccent)))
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
                    .background(NavyCard)
                    .border(1.dp, NavyBorder, RoundedCornerShape(10.dp))
                    .clickable { onMore() }
            ) {
                Icon(Icons.Default.MoreVert, contentDescription = "Menu", tint = GoldAccent, modifier = Modifier.size(18.dp))
            }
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
    var mode by remember { mutableStateOf(initial.mode) }
    var proxyType by remember { mutableStateOf(initial.proxyType) }
    var proxyHost by remember { mutableStateOf(initial.proxyHost) }
    var proxyPort by remember { mutableStateOf(initial.proxyPort.toString()) }
    var proxyUser by remember { mutableStateOf(initial.proxyUser) }
    var proxyPass by remember { mutableStateOf(initial.proxyPass) }
    var sshHost by remember { mutableStateOf(initial.sshHost) }
    var sshPort by remember { mutableStateOf(initial.sshPort.toString()) }
    var sshUser by remember { mutableStateOf(initial.sshUser) }
    var sshPass by remember { mutableStateOf(initial.sshPass) }
    var strictLock by remember { mutableStateOf(initial.strictLock) }
    var blockIdForMuse by remember { mutableStateOf(initial.blockIdForMuse) }
    var allowThirdPartyCookies by remember { mutableStateOf(initial.allowThirdPartyCookies) }

    val sshRunning by SshTunnel.isRunning
    val sshConnecting by SshTunnel.isConnecting
    val sshStatus by SshTunnel.statusText

    fun current() = NetSettings(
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
        strictLock = strictLock,
        blockIdForMuse = blockIdForMuse,
        allowThirdPartyCookies = allowThirdPartyCookies
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = NavyCard,
        title = { Text("Jaringan: SSH & Proxy", color = TextPrimary, fontWeight = FontWeight.Bold) },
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
                        .background(NavyCardInner)
                        .border(1.dp, NavyBorder, RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    val info = when {
                        ipStatus.loading -> "Mengecek IP & negara..."
                        ipStatus.error != null -> ipStatus.error
                        ipStatus.ip.isNotBlank() -> "${ipStatus.flag} ${ipStatus.country} • ${ipStatus.ip}"
                        else -> "Belum dicek"
                    }
                    Text(info, color = GoldAccent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    IconButton(onClick = { onRefreshIp(current()) }, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.Refresh, contentDescription = "Cek IP", tint = GoldAccent, modifier = Modifier.size(18.dp))
                    }
                }

                // Mode Selector
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    TunnelMode.entries.forEach { m ->
                        val selected = mode == m
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) GoldAccent else NavyCardInner)
                                .border(1.dp, if (selected) GoldAccent else NavyBorder, RoundedCornerShape(10.dp))
                                .clickable { mode = m }
                                .padding(vertical = 8.dp)
                        ) {
                            Text(
                                text = m.label,
                                color = if (selected) Color(0xFF0F172A) else TextSecondary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                        }
                    }
                }

                if (mode == TunnelMode.DIRECT) {
                    Text(
                        "Menggunakan koneksi normal HP atau VPN sistem yang sedang aktif.",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                } else if (mode == TunnelMode.SSH) {
                    Text(
                        "Isi akun SSH (Port 22 / Dropbear 143) dari situs SSH gratis 3/7 hari:",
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
                        color = if (sshRunning) Color(0xFF4ADE80) else TextSecondary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Button(
                        onClick = {
                            if (sshRunning) onDisconnectSsh() else onConnectSsh(current())
                        },
                        enabled = !sshConnecting,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (sshRunning) Color(0xFFDC2626) else GoldAccent,
                            contentColor = if (sshRunning) Color.White else Color(0xFF0F172A)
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
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        FilterChip(selected = proxyType == "SOCKS5", onClick = { proxyType = "SOCKS5" }, label = { Text("SOCKS5") })
                        FilterChip(selected = proxyType == "HTTP", onClick = { proxyType = "HTTP" }, label = { Text("HTTP") })
                        TextButton(onClick = { proxyHost = "127.0.0.1"; proxyPort = "1080"; proxyType = "SOCKS5" }) {
                            Text("Termux", color = GoldAccent, fontSize = 12.sp)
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

                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Anti-Indonesia Khusus Muse AI", color = GoldAccent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text("Blokir jika IP ID + samarkan zona waktu & WebRTC", color = TextSecondary, fontSize = 10.sp)
                    }
                    Switch(checked = blockIdForMuse, onCheckedChange = { blockIdForMuse = it })
                }

                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Cookie Pihak Ketiga", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text("Mati = pelacak antar-situs diblokir. Nyalakan hanya jika ada login yang gagal.", color = TextSecondary, fontSize = 10.sp)
                    }
                    Switch(checked = allowThirdPartyCookies, onCheckedChange = { allowThirdPartyCookies = it })
                }

                if (mode != TunnelMode.DIRECT) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Kunci Ketat (Anti Bocor IP)", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Text("Blokir koneksi jika SSH/Proxy putus", color = TextSecondary, fontSize = 10.sp)
                        }
                        Switch(checked = strictLock, onCheckedChange = { strictLock = it })
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(current()) }) { Text("SIMPAN", color = GoldAccent) }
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
        containerColor = NavyCard,
        title = { Text("Musepisu v1.1.0", color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Text(
                text = "Semua akun Muse dalam satu aplikasi, fokus Muse saja.\n\n" +
                    "• Multi-Akun Muse: 9 slot akun Muse siap pakai, klik + untuk menambah slot.\n\n" +
                    "• Indikator IP & Built-in SSH: Lihat negara & IP aktif langsung di header, atau tempel akun SSH gratis 3/7 hari (Port 22) di menu Jaringan.\n\n" +
                    "• Fullscreen & Split Screen: Di dalam browser, tekan tombol Full untuk layar penuh 100% atau Split untuk Google 55%/45%.\n\n" +
                    "• Sync Offline: Export Sync kini terenkripsi password dan ikut membawa pengaturan SSH, jadi pindah HP tinggal Import dan masukkan password. File lama tanpa password tetap bisa diimport.",
                color = TextSecondary,
                fontSize = 13.sp,
                lineHeight = 19.sp
            )
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("TUTUP", color = GoldAccent) }
        }
    )
}
