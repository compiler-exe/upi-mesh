package com.upimesh.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.upimesh.android.data.HistoryItem
import com.upimesh.android.data.UiState
import com.upimesh.android.mesh.MeshStatus
import com.upimesh.android.mesh.Peer
import com.upimesh.android.update.UpdateInfo
import com.upimesh.shared.Money
import com.upimesh.shared.Protocol
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class Screen { HOME, PAY, RECEIVE, WALLET, SETTINGS }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppRoot(vm: AppViewModel, onStartMesh: () -> Unit, onStopMesh: () -> Unit) {
    val state by vm.state.collectAsState()
    val busy by vm.busy.collectAsState()
    val message by vm.message.collectAsState()
    val peers by vm.peers.collectAsState()
    val mesh by vm.meshStatus.collectAsState()
    val update by vm.update.collectAsState()
    val updateProgress by vm.updateProgress.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }

    LaunchedEffect(message) {
        message?.let { snackbar.showSnackbar(it); vm.consumeMessage() }
    }
    BackHandler(enabled = screen != Screen.HOME) { screen = Screen.HOME }

    Scaffold(containerColor = Bg, snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(Modifier.padding(padding).consumeWindowInsets(padding).imePadding().fillMaxSize()) {
            if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Brand, trackColor = BrandSoft)
            if (state.profile == null) {
                OnboardingScreen(vm, busy)
            } else {
                val back = { screen = Screen.HOME }
                when (screen) {
                    Screen.HOME -> HomeScreen(state, mesh, peers.size, vm, busy, update, updateProgress) { screen = it }
                    Screen.PAY -> PayScreen(vm, state, peers, busy, back)
                    Screen.RECEIVE -> ReceiveScreen(state, mesh, back)
                    Screen.WALLET -> WalletScreen(vm, state, busy, back)
                    Screen.SETTINGS -> SettingsScreen(vm, state, mesh, busy, onStartMesh, onStopMesh, back)
                }
            }
        }
    }
}

// ---------------------------------------------------------------- onboarding

@Composable
private fun OnboardingScreen(vm: AppViewModel, busy: Boolean) {
    var url by rememberSaveable { mutableStateOf(vm.lastServerUrl()) }
    var name by rememberSaveable { mutableStateOf("") }
    var vpa by rememberSaveable { mutableStateOf("") }
    var pin by rememberSaveable { mutableStateOf("") }
    var opening by rememberSaveable { mutableStateOf("5000") }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Box(Modifier.fillMaxWidth().background(BrandGradient).padding(start = 24.dp, end = 24.dp, top = 36.dp, bottom = 64.dp)) {
            Column {
                Box(Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).background(Color(0x2EFFFFFF)), contentAlignment = Alignment.Center) {
                    Text("⇄", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(18.dp))
                Text("Pay without internet", color = Color.White, style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(6.dp))
                Text(
                    "Your phone signs payments with a key locked in its secure chip. Nearby phones carry them to the bank over Bluetooth.",
                    color = Color(0xE6FFFFFF), fontSize = 14.sp,
                )
            }
        }
        Panel(Modifier.padding(horizontal = 16.dp).offset(y = (-40).dp)) {
            Text("Set up this phone", style = MaterialTheme.typography.titleMedium)
            Text("Needs internet just this once", style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Field("Your name", name) { name = it }
                Field("UPI ID, e.g. ravi@demo", vpa, KeyboardType.Email) { vpa = it.lowercase().trim() }
                Field("UPI PIN (4–6 digits)", pin, KeyboardType.NumberPassword, password = true) { pin = it.filter(Char::isDigit).take(6) }
                Field("Opening balance ₹ (demo, new users)", opening, KeyboardType.Decimal) { opening = it }
                Field("Server address (your laptop's IP)", url, KeyboardType.Uri) { url = it.trim() }
            }
            Spacer(Modifier.height(16.dp))
            PrimaryButton("Register this phone", enabled = !busy && name.isNotBlank() && vpa.isNotBlank() && pin.length >= 4) {
                vm.register(url, name, vpa, pin, opening)
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "Already registered on another phone? Use the same UPI ID and PIN and this phone is added as a new device.",
                style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// --------------------------------------------------------------------- home

@Composable
private fun HomeScreen(
    state: UiState,
    mesh: MeshStatus,
    peerCount: Int,
    vm: AppViewModel,
    busy: Boolean,
    update: UpdateInfo?,
    updateProgress: Int?,
    go: (Screen) -> Unit,
) {
    val p = state.profile ?: return
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Box(Modifier.fillMaxWidth().background(BrandGradient).padding(start = 20.dp, end = 8.dp, top = 16.dp, bottom = 72.dp)) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(42.dp).clip(CircleShape).background(Color(0x33FFFFFF)), contentAlignment = Alignment.Center) {
                            Text(p.name.take(1).uppercase(), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Hi, ${p.name.substringBefore(' ')}", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                            Text(p.vpa, color = Color(0xCCFFFFFF), fontSize = 13.sp)
                        }
                        StatusChip(if (state.online) "ONLINE" else "OFFLINE")
                        IconButton(onClick = { go(Screen.SETTINGS) }) { Icon(Icons.Filled.Settings, "Settings", tint = Color.White) }
                    }
                    Spacer(Modifier.height(26.dp))
                    Text("Offline wallet", color = Color(0xCCFFFFFF), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text(Money.format(state.walletBalancePaise), color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-1).sp)
                    Text(
                        "Bank ${Money.format(state.bankBalancePaise)}" + if (state.lastSyncAt > 0) " · synced ${time(state.lastSyncAt)}" else "",
                        color = Color(0xCCFFFFFF), fontSize = 13.sp,
                    )
                }
            }
        }
        item {
            Panel(Modifier.padding(horizontal = 16.dp).offset(y = (-48).dp), padding = 10.dp) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    QuickAction(Icons.Filled.Send, "Pay", Modifier.weight(1f)) { go(Screen.PAY) }
                    QuickAction(Icons.Filled.Person, "Receive", Modifier.weight(1f)) { go(Screen.RECEIVE) }
                    QuickAction(Icons.Filled.Lock, "Wallet", Modifier.weight(1f)) { go(Screen.WALLET) }
                    QuickAction(Icons.Filled.Refresh, "Sync", Modifier.weight(1f)) { if (!busy) vm.sync() }
                }
            }
        }
        item {
            Panel(Modifier.padding(horizontal = 16.dp).offset(y = (-36).dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PulseDot(if (mesh.running) Good else Warn)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (mesh.running) "Mesh active · $peerCount phone${if (peerCount == 1) "" else "s"} nearby" else "Mesh paused",
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            mesh.error ?: "Carrying ${state.packetsCarried} encrypted payment${if (state.packetsCarried == 1) "" else "s"} for the bank",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                val note = mesh.lastActivity ?: state.lastSyncMessage
                if (note != null) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        note, fontSize = 13.sp, color = Ink2,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFFF8FAFC)).padding(10.dp),
                    )
                }
            }
        }
        if (update != null) {
            item {
                Panel(Modifier.padding(horizontal = 16.dp).offset(y = (-30).dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Update available: ${update.versionName}", fontWeight = FontWeight.SemiBold)
                            Text(
                                if (updateProgress != null) "Downloading… $updateProgress%" else "You have ${vm.appVersion}. Needs internet to download.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        SoftButton("Update", enabled = !busy && updateProgress == null) { vm.installUpdate() }
                    }
                }
            }
        }
        item {
            Row(Modifier.padding(horizontal = 20.dp).offset(y = (-24).dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Recent payments", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text("${state.history.size}", style = MaterialTheme.typography.bodySmall)
            }
        }
        item {
            Panel(Modifier.padding(horizontal = 16.dp).offset(y = (-16).dp), padding = 14.dp) {
                if (state.history.isEmpty()) {
                    Text(
                        "No payments yet. Load your wallet, then tap Pay.", style = MaterialTheme.typography.bodyMedium,
                        color = Muted, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
                    )
                }
                state.history.take(30).forEachIndexed { i, h ->
                    if (i > 0) RowDivider()
                    HistoryRow(h)
                }
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
    }
}

@Composable
private fun HistoryRow(h: HistoryItem) {
    PaymentRow(h.direction, h.counterpartyVpa, Money.format(h.amountPaise), h.status, time(h.createdAt) + (h.note?.let { " · $it" } ?: ""))
}

// ---------------------------------------------------------------------- pay

@Composable
private fun PayScreen(vm: AppViewModel, state: UiState, peers: List<Peer>, busy: Boolean, back: () -> Unit) {
    var toVpa by rememberSaveable { mutableStateOf("") }
    var amount by rememberSaveable { mutableStateOf("") }
    var pin by rememberSaveable { mutableStateOf("") }
    var peerAddress by rememberSaveable { mutableStateOf<String?>(null) }
    val paise = try { AppViewModel.parsePaise(amount) } catch (e: Exception) { 0L }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        ScreenHeader("Pay offline", "Wallet balance ${Money.format(state.walletBalancePaise)}", back)

        SectionLabel("People nearby", Modifier.padding(horizontal = 20.dp))
        if (peers.isEmpty()) {
            Row(Modifier.padding(horizontal = 20.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                PulseDot(Brand)
                Spacer(Modifier.width(10.dp))
                Text("Looking for phones running UPI Mesh…", style = MaterialTheme.typography.bodySmall)
            }
        } else {
            LazyRow(contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(peers, key = { it.address }) { peer ->
                    val profile = peer.profile
                    val selected = peer.address == peerAddress
                    Column(
                        Modifier
                            .width(84.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(if (selected) BrandSoft else Color.White)
                            .border(1.5.dp, if (selected) Brand else Line, RoundedCornerShape(16.dp))
                            .clickable(enabled = !busy) {
                                if (profile == null) vm.identify(peer.address)
                                else { peerAddress = peer.address; toVpa = profile.vpa }
                            }
                            .padding(vertical = 12.dp, horizontal = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (profile != null) Avatar(profile.vpa, profile.name, 44.dp)
                        else Box(Modifier.size(44.dp).clip(CircleShape).background(Color(0xFFE2E8F0)), contentAlignment = Alignment.Center) {
                            Text("?", fontWeight = FontWeight.Bold, color = Muted, fontSize = 18.sp)
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(profile?.name ?: "Tap to see", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Text(signal(peer.rssi), fontSize = 11.sp, color = Muted)
                    }
                }
            }
        }

        Panel(Modifier.padding(16.dp)) {
            Field("Pay to UPI ID", toVpa, KeyboardType.Email) {
                toVpa = it.lowercase().trim()
                peerAddress = peers.firstOrNull { p -> p.profile?.vpa == toVpa }?.address
            }
            if (Protocol.isValidVpa(toVpa)) {
                Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(toVpa, displayName(toVpa), 32.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("Paying ${displayName(toVpa)}", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    if (peerAddress != null) Text("nearby ✓", color = Good, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            // Big centred amount, like UPI apps
            Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Text("₹", fontSize = 34.sp, fontWeight = FontWeight.Bold, color = Muted)
                Spacer(Modifier.width(4.dp))
                BasicTextField(
                    value = amount,
                    onValueChange = { v -> amount = v.filter { it.isDigit() || it == '.' }.take(8) },
                    singleLine = true,
                    textStyle = TextStyle(fontSize = 46.sp, fontWeight = FontWeight.ExtraBold, color = Ink, textAlign = TextAlign.Start),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    cursorBrush = SolidColor(Brand),
                    modifier = Modifier.width(((amount.length.coerceAtLeast(1) + 1) * 28).dp),
                    decorationBox = { inner ->
                        Box {
                            if (amount.isEmpty()) Text("0", fontSize = 46.sp, fontWeight = FontWeight.ExtraBold, color = Color(0xFFCBD5E1))
                            inner()
                        }
                    },
                )
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                for (q in listOf("100", "250", "500", "1000")) Pill("₹$q", selected = amount == q) { amount = q }
            }
            Field("UPI PIN", pin, KeyboardType.NumberPassword, password = true) { pin = it.filter(Char::isDigit).take(6) }
            Spacer(Modifier.height(14.dp))
            PrimaryButton(
                if (paise > 0 && toVpa.isNotBlank()) "Pay ${Money.format(paise)}" else "Enter amount and UPI ID",
                enabled = !busy && paise > 0 && Protocol.isValidVpa(toVpa) && pin.length >= 4,
            ) {
                vm.pay(toVpa, amount, pin, peerAddress) { pin = ""; amount = ""; back() }
            }
        }
        Text(
            "🔒 Signed by this phone's secure key and encrypted so only the bank can read it. " +
                if (peerAddress != null) "Their phone will check it on the spot." else "Nearby phones will carry it to the bank.",
            style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 4.dp),
        )
        Spacer(Modifier.height(24.dp))
    }
}

private fun signal(rssi: Int) = when {
    rssi > -60 -> "very close"
    rssi > -75 -> "close"
    else -> "farther"
}

// ------------------------------------------------------------------ receive

@Composable
private fun ReceiveScreen(state: UiState, mesh: MeshStatus, back: () -> Unit) {
    val p = state.profile ?: return
    val received = state.history.filter { it.direction == "RECEIVED" }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        ScreenHeader("Receive", null, back)
        Box(
            Modifier.padding(16.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(BrandGradient).padding(vertical = 32.dp, horizontal = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(84.dp).clip(CircleShape).background(Color.White), contentAlignment = Alignment.Center) {
                    Text(p.name.take(1).uppercase(), fontSize = 36.sp, fontWeight = FontWeight.ExtraBold, color = Brand)
                }
                Spacer(Modifier.height(14.dp))
                Text(p.name, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                Text(p.vpa, color = Color(0xD9FFFFFF), fontSize = 15.sp)
                Spacer(Modifier.height(18.dp))
                Row(
                    Modifier.clip(RoundedCornerShape(50)).background(Color(0x26FFFFFF)).padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PulseDot(if (mesh.running) Color(0xFF4ADE80) else Color(0xFFFBBF24), 8.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (mesh.running) "Ready to receive over Bluetooth" else "Bluetooth mesh is paused",
                        color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        Text(
            "Keep this screen open near the payer. Their phone hands you the payment and yours checks it's genuine, " +
                "with no internet. It shows as pending until any phone reaches the bank.",
            style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp),
        )
        SectionLabel("Received", Modifier.padding(start = 20.dp, top = 16.dp))
        Panel(Modifier.padding(horizontal = 16.dp), padding = 14.dp) {
            if (received.isEmpty()) Text("Nothing yet", color = Muted, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(12.dp))
            received.forEachIndexed { i, h -> if (i > 0) RowDivider(); HistoryRow(h) }
        }
        Spacer(Modifier.height(24.dp))
    }
}

// ------------------------------------------------------------------- wallet

@Composable
private fun WalletScreen(vm: AppViewModel, state: UiState, busy: Boolean, back: () -> Unit) {
    var amount by rememberSaveable { mutableStateOf("") }
    var pin by rememberSaveable { mutableStateOf("") }
    val cap = Protocol.MAX_WALLET_PAISE
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        ScreenHeader("Offline wallet", "Spend without internet, up to ${Money.format(cap)}", back)
        Panel(Modifier.padding(16.dp)) {
            Text("Available offline", style = MaterialTheme.typography.bodySmall)
            Text(Money.format(state.walletBalancePaise), fontSize = 34.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.8).sp)
            Spacer(Modifier.height(10.dp))
            LinearProgressIndicator(
                progress = { (state.walletBalancePaise.toFloat() / cap).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(50)),
                color = Brand, trackColor = BrandSoft,
            )
            Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                Text("Bank ${Money.format(state.bankBalancePaise)}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                Text("limit ${Money.format(cap)}", style = MaterialTheme.typography.bodySmall)
            }
            state.certificateExpiresAt?.let {
                Spacer(Modifier.height(12.dp))
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(GoodBg).padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("✓", color = Good, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Bank certificate valid until ${time(it)}. Payees check it offline.",
                        fontSize = 13.sp, color = Good,
                    )
                }
            }
        }
        Panel(Modifier.padding(horizontal = 16.dp)) {
            Text("Move money", style = MaterialTheme.typography.titleMedium)
            Text("Needs internet", style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(12.dp))
            Field("Amount ₹", amount, KeyboardType.Decimal) { amount = it }
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (q in listOf("500", "1000", "2000")) Pill("₹$q", selected = amount == q) { amount = q }
            }
            Field("UPI PIN", pin, KeyboardType.NumberPassword, password = true) { pin = it.filter(Char::isDigit).take(6) }
            Spacer(Modifier.height(14.dp))
            PrimaryButton("Add to offline wallet", enabled = !busy && amount.isNotBlank() && pin.length >= 4) { vm.loadWallet(amount, pin) }
            Spacer(Modifier.height(8.dp))
            SoftButton("Move back to bank", enabled = !busy && amount.isNotBlank() && pin.length >= 4, modifier = Modifier.fillMaxWidth()) {
                vm.unloadWallet(amount, pin)
            }
        }
        Text(
            "Money in the offline wallet is set aside by the bank, so the people you pay know it really exists.",
            style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(28.dp),
        )
    }
}

// ----------------------------------------------------------------- settings

@Composable
private fun SettingsScreen(vm: AppViewModel, state: UiState, mesh: MeshStatus, busy: Boolean, onStartMesh: () -> Unit, onStopMesh: () -> Unit, back: () -> Unit) {
    val p = state.profile ?: return
    val reset by vm.reset.collectAsState()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        ScreenHeader("Settings", null, back)
        Panel(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(p.vpa, p.name, 48.dp)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(p.name, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                    Text(p.vpa, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        SectionLabel("This phone", Modifier.padding(horizontal = 20.dp))
        Panel(Modifier.padding(horizontal = 16.dp), padding = 6.dp) {
            Info("App version", vm.appVersion)
            RowDivider()
            Info("Server", p.serverUrl)
            RowDivider()
            Info("Device ID", p.deviceId)
            RowDivider()
            Info("Next payment number", state.nextCounter.toString())
            RowDivider()
            Info("Packets carried", state.packetsCarried.toString())
        }
        SoftButton("Check for updates", modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp).fillMaxWidth()) { vm.checkForUpdateNow() }
        SectionLabel("Bluetooth mesh", Modifier.padding(start = 20.dp, top = 12.dp))
        Panel(Modifier.padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PulseDot(if (mesh.running) Good else Warn)
                Spacer(Modifier.width(10.dp))
                Text(
                    if (mesh.running) "Relaying · advertising ${onOff(mesh.advertising)} · scanning ${onOff(mesh.scanning)}" else "Paused",
                    fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                )
            }
            mesh.error?.let { Text(it, color = Bad, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp)) }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SoftButton("Start", enabled = !mesh.running, modifier = Modifier.weight(1f), onClick = onStartMesh)
                SoftButton("Pause", enabled = mesh.running, modifier = Modifier.weight(1f), color = Ink2, onClick = onStopMesh)
            }
        }
        Spacer(Modifier.height(24.dp))
        SoftButton("Reset this phone", enabled = !busy, modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth(), color = Bad) { vm.askReset() }
        Spacer(Modifier.height(24.dp))
    }
    ResetDialog(vm, state, reset, busy)
}

@Composable
private fun ResetDialog(vm: AppViewModel, state: UiState, reset: ResetState, busy: Boolean) {
    var pin by remember { mutableStateOf("") }
    when (reset) {
        ResetState.Idle -> return
        is ResetState.AskPin -> AlertDialog(
            onDismissRequest = { pin = ""; vm.cancelReset() },
            title = { Text("Reset this phone?") },
            text = {
                Column {
                    Text(
                        "This uploads the payments this phone is carrying, returns your offline wallet money to your bank, " +
                            "then erases this phone's key, wallet and history. You need internet.",
                    )
                    Spacer(Modifier.height(12.dp))
                    Field("UPI PIN", pin, KeyboardType.NumberPassword, password = true) { pin = it.filter(Char::isDigit).take(6) }
                    reset.error?.let { Text(it, color = Bad, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp)) }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && pin.length >= 4, onClick = { vm.resetPhone(pin); pin = "" }) { Text("Reset", color = Bad) }
            },
            dismissButton = { TextButton(onClick = { pin = ""; vm.cancelReset() }) { Text("Cancel") } },
            containerColor = Color.White,
        )
        is ResetState.Working -> AlertDialog(
            onDismissRequest = { }, // can't be closed while working
            title = { Text("Resetting this phone") },
            text = {
                Column {
                    Text((reset.step?.label ?: "Checking PIN") + "…")
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Brand, trackColor = BrandSoft)
                }
            },
            confirmButton = { },
            containerColor = Color.White,
        )
        is ResetState.Failed -> AlertDialog(
            onDismissRequest = { vm.cancelReset() },
            title = { Text("Nothing was erased") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(reset.reason)
                    Spacer(Modifier.height(12.dp))
                    Text("If you erase anyway, you lose:", fontWeight = FontWeight.SemiBold)
                    Info("Offline wallet money", Money.format(state.walletBalancePaise))
                    Info("Payments not uploaded (yours or carried for others)", state.packetsCarried.toString())
                    Info("Sent, still pending", Money.format(state.pendingSentPaise))
                }
            },
            confirmButton = { TextButton(enabled = !busy, onClick = { vm.eraseAnyway() }) { Text("Erase anyway", color = Bad) } },
            dismissButton = { TextButton(onClick = { vm.cancelReset() }) { Text("Keep my data") } },
            containerColor = Color.White,
        )
    }
}

@Composable
private fun Info(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Muted, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Text(value, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.End, modifier = Modifier.weight(1.4f))
    }
}

private fun onOff(b: Boolean) = if (b) "on" else "off"

private fun time(millis: Long): String = SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(Date(millis))
