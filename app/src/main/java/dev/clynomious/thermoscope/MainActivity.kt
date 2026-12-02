package dev.clynomious.thermoscope

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.window.DialogProperties
import dev.clynomious.thermoscope.model.AdbStatus
import dev.clynomious.thermoscope.model.DeviceSnapshot
import dev.clynomious.thermoscope.model.DiagnosticFact
import dev.clynomious.thermoscope.model.DiagnosticReport
import dev.clynomious.thermoscope.model.HeatSuspect
import dev.clynomious.thermoscope.model.ProcessSample
import dev.clynomious.thermoscope.model.RiskLevel
import dev.clynomious.thermoscope.model.ScanSource
import dev.clynomious.thermoscope.ui.ThermoColors
import dev.clynomious.thermoscope.ui.ThermoScopeTheme
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val thermoViewModel: ThermoViewModel by viewModels {
        ThermoViewModel.Factory(application)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            ThermoScopeTheme {
                ThermoScopeApp(thermoViewModel)
            }
        }
        thermoViewModel.refreshNative()
    }

    override fun onResume() {
        super.onResume()
        thermoViewModel.refreshBridgeStatus()
    }
}

@Composable
private fun ThermoScopeApp(viewModel: ThermoViewModel) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsState()
    var pendingForceStop by remember { mutableStateOf<HeatSuspect?>(null) }

    Scaffold(
        containerColor = ThermoColors.Ink
    ) { scaffoldPadding ->
        LazyColumn(
            modifier = Modifier
                .background(ThermoColors.Ink)
                .padding(scaffoldPadding),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item { BrandHeader() }
            item {
                AdbConnectionCard(
                    status = state.adbStatus,
                    loading = state.isLoading,
                    onPair = viewModel::pairAdb,
                    onConnect = viewModel::connectAdb,
                    onScanAdb = viewModel::scanAdb,
                    onOpenSettings = { openWirelessDebugging(context) }
                )
            }
            item {
                CommandBar(
                    isLoading = state.isLoading,
                    isMonitoring = state.isMonitoring,
                    monitorSamples = state.monitorSamples,
                    onRefreshNative = viewModel::refreshNative,
                    onToggleMonitor = viewModel::toggleMonitoring
                )
            }
            state.message?.let { message ->
                item { InlineMessage(message = message, onDismiss = viewModel::consumeMessage) }
            }
            val report = state.report
            if (report == null) {
                item { LoadingPanel() }
            } else {
                item { DevicePanel(report.device, report.source) }
                if (state.isLoading) {
                    item {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = ThermoColors.Coral,
                            trackColor = ThermoColors.SurfaceRaised
                        )
                    }
                }
                if (report.facts.isNotEmpty()) {
                    item { FactsPanel(report.facts) }
                }
                item {
                    SectionHeading(
                        label = if (report.source == ScanSource.ADB_SHELL) "HEAT SUSPECTS" else "AKTIVITAS FOREGROUND",
                        detail = if (report.source == ScanSource.ADB_SHELL) "SKOR / ADB" else "24 JAM TERAKHIR"
                    )
                }
                if (report.suspects.isEmpty()) {
                    item { EmptySuspects(report.source) }
                } else {
                    items(report.suspects, key = { it.packageName }) { suspect ->
                        SuspectPanel(
                            suspect = suspect,
                            source = report.source,
                            onForceStop = { pendingForceStop = suspect }
                        )
                    }
                }
                if (report.topProcesses.isNotEmpty()) {
                    item { SectionHeading(label = "TOP CPU", detail = "SAMPLE ADB") }
                    item { TopProcessesPanel(report.topProcesses) }
                }
                if (report.notices.isNotEmpty()) {
                    item { NoticePanel(report.notices) }
                }
                item { LastUpdated(report.device.collectedAtMillis) }
            }
        }
    }

    pendingForceStop?.let { suspect ->
        ForceStopDialog(
            suspect = suspect,
            onDismiss = { pendingForceStop = null },
            onConfirm = {
                pendingForceStop = null
                viewModel.forceStop(suspect)
            }
        )
    }
}

@Composable
private fun BrandHeader() {
    Column {
        Text(
            text = "THERMO",
            color = ThermoColors.Text,
            fontSize = 34.sp,
            fontWeight = FontWeight.Black,
            letterSpacing = (-1).sp,
            lineHeight = 34.sp
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "SCOPE",
                color = ThermoColors.Coral,
                fontSize = 34.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = (-1).sp,
                lineHeight = 34.sp
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = "ANDROID DIAGNOSTICS / 3.0",
                color = ThermoColors.Muted,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 0.5.sp
            )
        }
    }
}

@Composable
private fun AdbConnectionCard(
    status: AdbStatus,
    loading: Boolean,
    onPair: (Int, String) -> Unit,
    onConnect: () -> Unit,
    onScanAdb: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val headline: String
    val detail: String
    val indicator: Color
    val action: String
    val actionHandler: () -> Unit
    val needsPairing: Boolean
    when (status) {
        is AdbStatus.Ready -> {
            headline = "ADB ONLINE · ${if (status.uid == 0) "ROOT" else "SHELL"}"
            detail = "Terhubung langsung ke Wireless debugging perangkat ini."
            indicator = ThermoColors.Lime
            action = "JALANKAN LAPORAN ADB"
            actionHandler = onScanAdb
            needsPairing = false
        }
        AdbStatus.PairingRequired -> {
            headline = "PAIRING WIRELESS ADB"
            detail = "Aktifkan Wireless debugging di Developer options. Pilih Pair device with pairing code, lalu masukkan port dan kode yang tampil."
            indicator = ThermoColors.Orange
            action = "PAIR & CONNECT"
            actionHandler = {}
            needsPairing = true
        }
        AdbStatus.NotRunning -> {
            headline = "WIRELESS ADB OFFLINE"
            detail = "ThermoScope sudah dipasangkan. Pastikan Wireless debugging masih aktif, lalu sambungkan kembali."
            indicator = ThermoColors.Orange
            action = "SAMBUNGKAN KEMBALI"
            actionHandler = onConnect
            needsPairing = false
        }
        is AdbStatus.Unavailable -> {
            headline = "BRIDGE TIDAK TERSEDIA"
            detail = status.message
            indicator = ThermoColors.Coral
            action = "BUKA DEVELOPER OPTIONS"
            actionHandler = onOpenSettings
            needsPairing = false
        }
        AdbStatus.Checking -> {
            headline = "MEMERIKSA ADB"
            detail = "Memeriksa koneksi Wireless debugging pada perangkat ini."
            indicator = ThermoColors.Blue
            action = "TUNGGU"
            actionHandler = {}
            needsPairing = false
        }
    }
    var pairingPortText by remember { mutableStateOf("") }
    var pairingCodeText by remember { mutableStateOf("") }
    val pairingPort = pairingPortText.toIntOrNull()
    val pairingInputValid = pairingPort != null && pairingPort in 1..65_535 && pairingCodeText.matches(Regex("\\d{6}"))
    HardPanel(borderColor = indicator) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .background(indicator)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = headline,
                color = ThermoColors.Text,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                letterSpacing = 0.3.sp
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(text = detail, color = ThermoColors.Muted, fontSize = 13.sp, lineHeight = 18.sp)
        if (needsPairing) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Android 11+ · gunakan split screen agar kode di Settings bisa disalin ke sini.",
                color = ThermoColors.Blue,
                fontSize = 11.sp,
                lineHeight = 16.sp
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = pairingPortText,
                    onValueChange = { pairingPortText = it.filter(Char::isDigit).take(5) },
                    modifier = Modifier.weight(1f),
                    label = { Text("PAIR PORT") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = ThermoColors.Coral,
                        unfocusedBorderColor = ThermoColors.Line,
                        focusedLabelColor = ThermoColors.Coral,
                        unfocusedLabelColor = ThermoColors.Muted,
                        cursorColor = ThermoColors.Coral
                    )
                )
                OutlinedTextField(
                    value = pairingCodeText,
                    onValueChange = { pairingCodeText = it.filter(Char::isDigit).take(6) },
                    modifier = Modifier.weight(1f),
                    label = { Text("6-DIGIT CODE") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = ThermoColors.Coral,
                        unfocusedBorderColor = ThermoColors.Line,
                        focusedLabelColor = ThermoColors.Coral,
                        unfocusedLabelColor = ThermoColors.Muted,
                        cursorColor = ThermoColors.Coral
                    )
                )
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onOpenSettings,
                enabled = !loading,
                modifier = Modifier.fillMaxWidth(),
                shape = HardButtonShape,
                border = BorderStroke(1.dp, ThermoColors.Line),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = ThermoColors.Text)
            ) {
                Text("BUKA DEVELOPER OPTIONS", fontFamily = FontFamily.Monospace, fontSize = 10.sp)
            }
        } else if (status is AdbStatus.NotRunning) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Jika Android menolak koneksi, buka Developer options dan nyalakan Wireless debugging lagi.",
                color = ThermoColors.Muted,
                fontSize = 11.sp,
                lineHeight = 16.sp
            )
        }
        Spacer(Modifier.height(14.dp))
        Button(
            onClick = if (needsPairing && pairingInputValid) {
                { onPair(pairingPort!!, pairingCodeText) }
            } else actionHandler,
            enabled = !loading && status !is AdbStatus.Checking && (!needsPairing || pairingInputValid),
            modifier = Modifier.fillMaxWidth(),
            shape = HardButtonShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = indicator,
                contentColor = ThermoColors.Ink,
                disabledContainerColor = ThermoColors.SurfaceRaised,
                disabledContentColor = ThermoColors.Muted
            )
        ) {
            Text(action, fontWeight = FontWeight.Black, fontSize = 12.sp, letterSpacing = 0.4.sp)
        }
    }
}

@Composable
private fun CommandBar(
    isLoading: Boolean,
    isMonitoring: Boolean,
    monitorSamples: Int,
    onRefreshNative: () -> Unit,
    onToggleMonitor: () -> Unit
) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(
            onClick = onRefreshNative,
            enabled = !isLoading,
            modifier = Modifier.weight(1f),
            shape = HardButtonShape,
            border = BorderStroke(1.dp, ThermoColors.Line),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = ThermoColors.Text)
        ) {
            Text("REFRESH", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
        }
        Button(
            onClick = onToggleMonitor,
            enabled = !isLoading,
            modifier = Modifier.weight(1f),
            shape = HardButtonShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isMonitoring) ThermoColors.Coral else ThermoColors.SurfaceRaised,
                contentColor = ThermoColors.Text
            )
        ) {
            Text(
                if (isMonitoring) "STOP WATCH" else "WATCH 30S",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp
            )
        }
    }
    if (isMonitoring) {
        Spacer(Modifier.height(8.dp))
        Text(
            text = "WATCH BERJALAN · ${monitorSamples} SAMPLE",
            color = ThermoColors.Lime,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            letterSpacing = 0.3.sp
        )
    }
}

@Composable
private fun DevicePanel(device: DeviceSnapshot, source: ScanSource) {
    val isHot = (device.temperatureC ?: 0f) >= 42f
    val temperatureColor = when {
        device.temperatureC == null -> ThermoColors.Text
        isHot -> ThermoColors.Coral
        else -> ThermoColors.Lime
    }
    HardPanel(borderColor = if (isHot) ThermoColors.Coral else ThermoColors.Line) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                TechLabel("PERANGKAT / ${source.label}")
                Spacer(Modifier.height(6.dp))
                Text(
                    text = device.model,
                    color = ThermoColors.Text,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = device.androidVersion,
                    color = ThermoColors.Muted,
                    fontSize = 12.sp
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                TechLabel("SUHU")
                Text(
                    text = device.temperatureC?.let { "${formatTemperature(it)}°" } ?: "—",
                    color = temperatureColor,
                    fontWeight = FontWeight.Black,
                    fontSize = 42.sp,
                    lineHeight = 44.sp,
                    letterSpacing = (-2).sp
                )
                Text("CELSIUS", color = ThermoColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 9.sp)
            }
        }
        Spacer(Modifier.height(16.dp))
        HorizontalDivider(color = ThermoColors.Line)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCell("BATERAI", device.batteryLevel?.let { "$it%" } ?: "—", Modifier.weight(1f))
            MetricCell("STATUS", device.chargeState, Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCell("HEALTH", device.health, Modifier.weight(1f))
            MetricCell("LAYAR", device.screenState, Modifier.weight(1f))
        }
    }
}

@Composable
private fun FactsPanel(facts: List<DiagnosticFact>) {
    HardPanel {
        TechLabel("SINYA L DIAGNOSTIK")
        Spacer(Modifier.height(10.dp))
        facts.chunked(2).forEachIndexed { rowIndex, row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { fact ->
                    FactCell(fact = fact, modifier = Modifier.weight(1f))
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
            if (rowIndex != facts.chunked(2).lastIndex) Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun FactCell(fact: DiagnosticFact, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(HardPanelShape)
            .background(ThermoColors.SurfaceRaised)
            .padding(10.dp)
    ) {
        Text(fact.label, color = ThermoColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 9.sp)
        Spacer(Modifier.height(4.dp))
        Text(
            fact.value.uppercase(Locale.getDefault()),
            color = if (fact.highlight) ThermoColors.Orange else ThermoColors.Text,
            fontWeight = FontWeight.SemiBold,
            fontSize = 11.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SuspectPanel(
    suspect: HeatSuspect,
    source: ScanSource,
    onForceStop: () -> Unit
) {
    var expanded by remember(suspect.packageName, suspect.score) { mutableStateOf(false) }
    val riskColor = when (suspect.riskLevel) {
        RiskLevel.HIGH -> ThermoColors.Coral
        RiskLevel.ELEVATED -> ThermoColors.Orange
        RiskLevel.NORMAL -> ThermoColors.Lime
    }
    HardPanel(
        borderColor = if (expanded) riskColor else ThermoColors.Line,
        modifier = Modifier.clickable { expanded = !expanded }
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = suspect.label,
                    color = ThermoColors.Text,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = suspect.packageName,
                    color = ThermoColors.Muted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = suspect.score.toString().padStart(2, '0'),
                    color = riskColor,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 27.sp,
                    lineHeight = 27.sp
                )
                Text(suspect.riskLevel.label, color = riskColor, fontFamily = FontFamily.Monospace, fontSize = 9.sp)
            }
        }
        if (expanded) {
            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = ThermoColors.Line)
            Spacer(Modifier.height(10.dp))
            suspect.reasons.forEach { reason ->
                Text("+ $reason", color = ThermoColors.Text, fontSize = 12.sp, lineHeight = 18.sp)
            }
            val metadata = buildList {
                suspect.cpuPercent?.let { add("CPU ${formatCpu(it)}") }
                suspect.usageMinutes?.let { add("${it}m foreground") }
                suspect.powerMah?.let { add("${formatMah(it)} mAh") }
                if (suspect.holdsWakeLock) add("wakelock")
                if (suspect.alarmEntries > 0) add("${suspect.alarmEntries} alarm")
                if (suspect.dozeExempt) add("Doze exempt")
            }
            if (metadata.isNotEmpty()) {
                Spacer(Modifier.height(9.dp))
                Text(
                    metadata.joinToString("  /  "),
                    color = ThermoColors.Muted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                )
            }
            if (source == ScanSource.ADB_SHELL && suspect.cleanable) {
                Spacer(Modifier.height(14.dp))
                OutlinedButton(
                    onClick = onForceStop,
                    modifier = Modifier.fillMaxWidth(),
                    shape = HardButtonShape,
                    border = BorderStroke(1.dp, ThermoColors.Coral),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = ThermoColors.Coral)
                ) {
                    Text("FORCE-STOP DENGAN KONFIRMASI", fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                }
            }
        } else {
            Spacer(Modifier.height(7.dp))
            Text(
                text = suspect.reasons.firstOrNull() ?: "Ketuk untuk detail",
                color = ThermoColors.Muted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun TopProcessesPanel(samples: List<ProcessSample>) {
    HardPanel {
        samples.forEachIndexed { index, sample ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "${(index + 1).toString().padStart(2, '0')}",
                    color = ThermoColors.Muted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = sample.label,
                    color = ThermoColors.Text,
                    modifier = Modifier.weight(1f),
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = formatCpu(sample.cpuPercent),
                    color = ThermoColors.Coral,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp
                )
            }
            if (index != samples.lastIndex) {
                Spacer(Modifier.height(9.dp))
                HorizontalDivider(color = ThermoColors.Line)
                Spacer(Modifier.height(9.dp))
            }
        }
    }
}

@Composable
private fun NoticePanel(notices: List<String>) {
    HardPanel(borderColor = ThermoColors.Blue) {
        TechLabel("CATATAN RUANG LINGKUP")
        Spacer(Modifier.height(8.dp))
        notices.forEach { notice ->
            Text("• $notice", color = ThermoColors.Muted, fontSize = 12.sp, lineHeight = 18.sp)
            Spacer(Modifier.height(6.dp))
        }
    }
}

@Composable
private fun EmptySuspects(source: ScanSource) {
    HardPanel {
        Text(
            text = if (source == ScanSource.ADB_SHELL) "TIDAK ADA SINYAL MENONJOL" else "DATA AKTIVITAS BELUM TERSEDIA",
            color = ThermoColors.Text,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = if (source == ScanSource.ADB_SHELL) {
                "Tidak ada aplikasi user dengan skor minimal 2 pada sampel ini."
            } else {
                "Aktifkan Usage Access atau hubungkan ADB untuk melihat sinyal lintas aplikasi."
            },
            color = ThermoColors.Muted,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
    }
}

@Composable
private fun InlineMessage(message: String, onDismiss: () -> Unit) {
    HardPanel(borderColor = ThermoColors.Blue) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(message, color = ThermoColors.Text, modifier = Modifier.weight(1f), fontSize = 12.sp, lineHeight = 17.sp)
            Spacer(Modifier.width(12.dp))
            Text(
                text = "TUTUP",
                color = ThermoColors.Blue,
                modifier = Modifier.clickable(onClick = onDismiss).padding(4.dp),
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp
            )
        }
    }
}

@Composable
private fun LoadingPanel() {
    HardPanel {
        Text("MEMUAT DIAGNOSTIK", color = ThermoColors.Text, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        LinearProgressIndicator(
            modifier = Modifier.fillMaxWidth(),
            color = ThermoColors.Coral,
            trackColor = ThermoColors.SurfaceRaised
        )
    }
}

@Composable
private fun ForceStopDialog(suspect: HeatSuspect, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ThermoColors.Surface,
        titleContentColor = ThermoColors.Text,
        textContentColor = ThermoColors.Muted,
        title = {
            Text("FORCE-STOP?", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Black)
        },
        text = {
            Text(
                "ThermoScope akan menjalankan `am force-stop ${suspect.packageName}` melalui ADB. Ini sementara; aplikasi dapat aktif kembali sendiri.",
                fontSize = 13.sp,
                lineHeight = 19.sp
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                shape = HardButtonShape,
                colors = ButtonDefaults.buttonColors(containerColor = ThermoColors.Coral, contentColor = ThermoColors.Ink)
            ) { Text("LANJUTKAN", fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                shape = HardButtonShape,
                border = BorderStroke(1.dp, ThermoColors.Line),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = ThermoColors.Text)
            ) { Text("BATAL", fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
        },
        properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = true)
    )
}

@Composable
private fun MetricCell(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(HardPanelShape)
            .background(ThermoColors.SurfaceRaised)
            .padding(10.dp)
    ) {
        TechLabel(label)
        Spacer(Modifier.height(4.dp))
        Text(
            text = value,
            color = ThermoColors.Text,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SectionHeading(label: String, detail: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = ThermoColors.Text, fontWeight = FontWeight.Black, fontSize = 14.sp, letterSpacing = 0.4.sp)
        Spacer(Modifier.width(8.dp))
        Text(detail, color = ThermoColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 10.sp)
    }
}

@Composable
private fun LastUpdated(timeMillis: Long) {
    Text(
        text = "TERAKHIR DIPINDAI ${DateFormat.getTimeInstance(DateFormat.SHORT, Locale.forLanguageTag("id-ID")).format(Date(timeMillis))}",
        color = ThermoColors.Muted,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.sp,
        letterSpacing = 0.2.sp,
        modifier = Modifier.padding(bottom = 14.dp)
    )
}

@Composable
private fun TechLabel(text: String) {
    Text(
        text = text,
        color = ThermoColors.Muted,
        fontFamily = FontFamily.Monospace,
        fontSize = 9.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.5.sp
    )
}

@Composable
private fun HardPanel(
    modifier: Modifier = Modifier,
    borderColor: Color = ThermoColors.Line,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = ThermoColors.Surface,
        contentColor = ThermoColors.Text,
        shape = HardPanelShape,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(Modifier.padding(14.dp), content = { content() })
    }
}

private fun openWirelessDebugging(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
}

private fun formatTemperature(value: Float): String = String.format(Locale.US, "%.1f", value)
private fun formatCpu(value: Float): String = String.format(Locale.US, "%.1f%%", value)
private fun formatMah(value: Double): String = String.format(Locale.US, "%.1f", value)

private val HardPanelShape = androidx.compose.foundation.shape.RoundedCornerShape(2.dp)
private val HardButtonShape = androidx.compose.foundation.shape.CutCornerShape(topEnd = 10.dp, bottomStart = 10.dp)
