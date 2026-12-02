package dev.clynomious.thermoscope.data

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.app.usage.UsageStatsManager
import dev.clynomious.thermoscope.model.DeviceSnapshot
import dev.clynomious.thermoscope.model.DiagnosticFact
import dev.clynomious.thermoscope.model.DiagnosticReport
import dev.clynomious.thermoscope.model.HeatSuspect
import dev.clynomious.thermoscope.model.ScanSource
import kotlin.math.roundToInt

data class InstalledApp(
    val packageName: String,
    val label: String,
    val uid: Int,
    val isSystem: Boolean
)

/**
 * The permission-safe baseline. It deliberately uses only public Android APIs, so it remains
 * useful before the user connects the built-in Wireless debugging ADB bridge.
 */
class NativeDiagnosticsRepository(private val context: Context) {
    private val packageManager = context.packageManager

    fun scan(): DiagnosticReport {
        val device = readDeviceSnapshot()
        val usageGranted = hasUsageAccess()
        val apps = installedApps()
        val suspects = if (usageGranted) usageSuspects(apps, device) else emptyList()
        val facts = buildList {
            add(DiagnosticFact("MODE", "Public Android API"))
            add(DiagnosticFact("USAGE ACCESS", if (usageGranted) "DIIZINKAN" else "DIPERLUKAN", !usageGranted))
            add(DiagnosticFact("CAKUPAN", "baterai · layar · foreground app"))
        }
        val notices = buildList {
            if (!usageGranted) {
                add("Aktifkan Usage Access untuk melihat aplikasi dengan waktu foreground tertinggi.")
            }
            add("CPU lintas aplikasi, wakelock, alarm, dan force-stop tersedia setelah Wireless debugging dipasangkan.")
        }
        return DiagnosticReport(
            source = ScanSource.ON_DEVICE,
            device = device,
            suspects = suspects,
            facts = facts,
            notices = notices
        )
    }

    fun installedApps(): Map<String, InstalledApp> {
        @Suppress("DEPRECATION")
        return packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
            .asSequence()
            .filter { it.packageName != context.packageName }
            .associate { info ->
                val label = info.loadLabel(packageManager)?.toString()?.ifBlank { info.packageName }
                    ?: info.packageName
                info.packageName to InstalledApp(
                    packageName = info.packageName,
                    label = label,
                    uid = info.uid,
                    isSystem = info.flags and ApplicationInfo.FLAG_SYSTEM != 0
                )
            }
    }

    @Suppress("DEPRECATION")
    fun hasUsageAccess(): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java)
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun readDeviceSnapshot(): DeviceSnapshot {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val levelRaw = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val level = if (levelRaw >= 0 && scale > 0) {
            (levelRaw * 100f / scale).roundToInt()
        } else {
            null
        }
        val deciDegrees = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val temperature = deciDegrees?.takeIf { it != Int.MIN_VALUE }?.div(10f)
        val voltage = battery?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)?.takeIf { it >= 0 }
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val health = battery?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1) ?: -1
        val power = context.getSystemService(PowerManager::class.java)
        return DeviceSnapshot(
            model = listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }.joinToString(" "),
            androidVersion = "Android ${Build.VERSION.RELEASE}",
            batteryLevel = level,
            temperatureC = temperature,
            voltageMv = voltage,
            health = healthName(health),
            chargeState = chargeName(status),
            screenState = if (power.isInteractive) "Layar aktif" else "Layar mati"
        )
    }

    private fun usageSuspects(
        apps: Map<String, InstalledApp>,
        device: DeviceSnapshot
    ): List<HeatSuspect> {
        val end = System.currentTimeMillis()
        val start = end - DAY_MILLIS
        val manager = context.getSystemService(UsageStatsManager::class.java)
        val stats = runCatching { manager.queryAndAggregateUsageStats(start, end) }.getOrDefault(emptyMap())
        return stats.values
            .asSequence()
            .mapNotNull { stat ->
                val app = apps[stat.packageName] ?: return@mapNotNull null
                if (app.isSystem || stat.totalTimeInForeground <= 0) return@mapNotNull null
                buildUsageSuspect(app, stat.totalTimeInForeground, device)
            }
            .filter { it.score >= 2 }
            .sortedByDescending { it.score }
            .take(MAX_SUSPECTS)
            .toList()
    }

    private fun buildUsageSuspect(
        app: InstalledApp,
        foregroundMillis: Long,
        device: DeviceSnapshot
    ): HeatSuspect {
        var score = when {
            foregroundMillis >= 2 * HOUR_MILLIS -> 12
            foregroundMillis >= HOUR_MILLIS -> 8
            foregroundMillis >= 20 * MINUTE_MILLIS -> 4
            foregroundMillis >= 5 * MINUTE_MILLIS -> 1
            else -> 0
        }
        val reasons = mutableListOf<String>()
        if (score > 0) {
            reasons += "foreground ${formatDuration(foregroundMillis)} dalam 24 jam"
        }
        if (device.temperatureC != null && device.temperatureC >= HOT_TEMPERATURE && foregroundMillis >= 5 * MINUTE_MILLIS) {
            score += 3
            reasons += "aktif saat perangkat ≥ ${HOT_TEMPERATURE.toInt()}°C"
        }
        val ignoresBatteryOptimization = runCatching {
            context.getSystemService(PowerManager::class.java)
                .isIgnoringBatteryOptimizations(app.packageName)
        }.getOrDefault(false)
        if (ignoresBatteryOptimization) {
            score += 1
            reasons += "dikecualikan dari optimasi baterai"
        }
        return HeatSuspect(
            packageName = app.packageName,
            label = app.label,
            score = score,
            reasons = reasons,
            usageMinutes = foregroundMillis / MINUTE_MILLIS,
            dozeExempt = ignoresBatteryOptimization
        )
    }

    private fun chargeName(status: Int) = when (status) {
        BatteryManager.BATTERY_STATUS_CHARGING -> "Mengisi daya"
        BatteryManager.BATTERY_STATUS_DISCHARGING -> "Dipakai"
        BatteryManager.BATTERY_STATUS_FULL -> "Penuh"
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Tidak mengisi"
        else -> "Tidak tersedia"
    }

    private fun healthName(health: Int) = when (health) {
        BatteryManager.BATTERY_HEALTH_GOOD -> "Baik"
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Panas berlebih"
        BatteryManager.BATTERY_HEALTH_DEAD -> "Rusak"
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Tegangan berlebih"
        BatteryManager.BATTERY_HEALTH_COLD -> "Terlalu dingin"
        else -> "Tidak diketahui"
    }

    private fun formatDuration(millis: Long): String {
        val hours = millis / HOUR_MILLIS
        val minutes = (millis % HOUR_MILLIS) / MINUTE_MILLIS
        return when {
            hours > 0 -> "${hours}j ${minutes}m"
            else -> "${minutes}m"
        }
    }

    private companion object {
        const val MINUTE_MILLIS = 60_000L
        const val HOUR_MILLIS = 60 * MINUTE_MILLIS
        const val DAY_MILLIS = 24 * HOUR_MILLIS
        const val HOT_TEMPERATURE = 42f
        const val MAX_SUSPECTS = 12
    }
}
