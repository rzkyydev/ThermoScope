package dev.clynomious.thermoscope.model

enum class ScanSource(val label: String) {
    ON_DEVICE("ON-DEVICE"),
    ADB_SHELL("ADB SHELL")
}

enum class RiskLevel(val label: String) {
    HIGH("TINGGI"),
    ELEVATED("MENINGKAT"),
    NORMAL("NORMAL");

    companion object {
        fun fromScore(score: Int) = when {
            score >= 12 -> HIGH
            score >= 5 -> ELEVATED
            else -> NORMAL
        }
    }
}

data class DeviceSnapshot(
    val model: String = "Perangkat Android",
    val androidVersion: String = "—",
    val batteryLevel: Int? = null,
    val temperatureC: Float? = null,
    val voltageMv: Int? = null,
    val health: String = "Tidak tersedia",
    val chargeState: String = "Tidak tersedia",
    val screenState: String = "Tidak tersedia",
    val collectedAtMillis: Long = System.currentTimeMillis()
)

data class ProcessSample(
    val packageName: String,
    val label: String,
    val cpuPercent: Float
)

data class HeatSuspect(
    val packageName: String,
    val label: String,
    val score: Int,
    val reasons: List<String>,
    val cpuPercent: Float? = null,
    val usageMinutes: Long? = null,
    val powerMah: Double? = null,
    val holdsWakeLock: Boolean = false,
    val alarmEntries: Int = 0,
    val dozeExempt: Boolean = false,
    val cleanable: Boolean = false
) {
    val riskLevel: RiskLevel get() = RiskLevel.fromScore(score)
}

data class DiagnosticFact(
    val label: String,
    val value: String,
    val highlight: Boolean = false
)

data class DiagnosticReport(
    val source: ScanSource,
    val device: DeviceSnapshot,
    val suspects: List<HeatSuspect>,
    val topProcesses: List<ProcessSample> = emptyList(),
    val facts: List<DiagnosticFact> = emptyList(),
    val notices: List<String> = emptyList()
)

sealed interface AdbStatus {
    data object Checking : AdbStatus
    data object NotRunning : AdbStatus
    data object PairingRequired : AdbStatus
    data class Ready(val uid: Int) : AdbStatus
    data class Unavailable(val message: String) : AdbStatus
}
