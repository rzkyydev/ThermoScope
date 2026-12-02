package dev.clynomious.thermoscope.adb

import dev.clynomious.thermoscope.data.InstalledApp
import dev.clynomious.thermoscope.model.DeviceSnapshot
import dev.clynomious.thermoscope.model.DiagnosticFact
import dev.clynomious.thermoscope.model.DiagnosticReport
import dev.clynomious.thermoscope.model.HeatSuspect
import dev.clynomious.thermoscope.model.ProcessSample
import dev.clynomious.thermoscope.model.ScanSource
import kotlin.math.roundToInt

/** Maps the source CLI's read-only ADB report to structured data for the Compose UI. */
class AdbDiagnosticsRepository(private val bridge: AdbBridge) {
    suspend fun scan(
        fallbackDevice: DeviceSnapshot,
        applications: Map<String, InstalledApp>
    ): DiagnosticReport {
        val failures = mutableListOf<String>()
        suspend fun command(name: String, script: String): String = try {
            bridge.execute(script).also { output ->
                if (isCommandFailure(output)) failures += name
            }
        } catch (error: Throwable) {
            failures += name
            "__THERMOSCOPE_ERROR__: ${error.message ?: error.javaClass.simpleName}"
        }

        val basic = command("device", BASIC_COMMAND)
        val cpu = command("CPU", CPU_COMMAND)
        val batteryStats = command("power", BATTERY_STATS_COMMAND)
        val wakelocks = command("wakelock", WAKELOCK_COMMAND)
        val alarms = command("alarm", ALARM_COMMAND)
        val doze = command("Doze", DOZE_COMMAND)
        val events = command("crash/ANR", EVENTS_COMMAND)

        val device = parseDevice(basic, fallbackDevice)
        val cpuSamples = parseCpu(cpu, applications)
        val alarmEntries = extractKnownPackages(alarms, applications).groupingBy { it }.eachCount()
        val wakeLockPackages = parseWakeLockPackages(wakelocks, applications)
        val dozePackages = extractKnownPackages(doze, applications).toSet()
        val powerByPackage = parsePowerMah(batteryStats, applications)
        val suspects = scoreSuspects(
            applications = applications,
            cpuSamples = cpuSamples,
            wakeLockPackages = wakeLockPackages,
            alarmEntries = alarmEntries,
            dozePackages = dozePackages,
            powerByPackage = powerByPackage,
            screenIsOff = device.screenState == "Layar mati"
        )
        val crashCount = CRASH_OR_ANR.findAll(events).count()
        val facts = listOf(
            DiagnosticFact("IDENTITAS", shellIdentity()),
            DiagnosticFact("CPU", "${cpuSamples.size} proses aplikasi terurai"),
            DiagnosticFact(
                "BATTERYSTATS",
                if (isCommandFailure(batteryStats)) "tidak tersedia" else "${powerByPackage.size} paket mAh"
            ),
            DiagnosticFact("WAKELOCK", "${wakeLockPackages.size} paket teramati", wakeLockPackages.isNotEmpty()),
            DiagnosticFact("ALARM", "${alarmEntries.size} paket teramati", alarmEntries.isNotEmpty()),
            DiagnosticFact("DOZE", "${dozePackages.size} pengecualian", dozePackages.isNotEmpty()),
            DiagnosticFact("CRASH / ANR", "$crashCount event log", crashCount > 0)
        )
        val notices = buildList {
            add("Laporan ini dijalankan sebagai ADB shell melalui Wireless debugging; hasil dapat berbeda di tiap OEM.")
            if (failures.isNotEmpty()) {
                add("Sinyal tidak tersedia: ${failures.distinct().joinToString()}. Nilai tidak diperlakukan sebagai nol.")
            }
            if (suspects.isEmpty()) add("Tidak ada aplikasi user dengan skor ≥ 2 pada sampel ADB ini.")
        }
        return DiagnosticReport(
            source = ScanSource.ADB_SHELL,
            device = device,
            suspects = suspects,
            topProcesses = cpuSamples,
            facts = facts,
            notices = notices
        )
    }

    suspend fun forceStop(packageName: String) {
        require(PACKAGE_NAME.matches(packageName)) { "Nama paket tidak valid." }
        val result = bridge.execute("am force-stop $packageName")
        check(!isCommandFailure(result)) { "ADB tidak dapat menghentikan $packageName." }
    }

    private fun parseDevice(raw: String, fallback: DeviceSnapshot): DeviceSnapshot {
        fun sectionValue(marker: String): String? = raw.substringAfter(marker, "")
            .lineSequence()
            .map(String::trim)
            .firstOrNull { it.isNotBlank() }
            ?.takeUnless { it.startsWith("__THERMOSCOPE") }

        fun batteryInt(field: String): Int? = Regex("(?m)^${Regex.escape(field)}:\\s*(-?\\d+)")
            .find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val model = sectionValue("__MODEL__")?.takeIf { it != "unknown" } ?: fallback.model
        val version = sectionValue("__ANDROID__")?.takeIf { it.isNotBlank() }?.let { "Android $it" }
            ?: fallback.androidVersion
        val temperature = batteryInt("temperature")?.takeIf { it >= 0 }?.div(10f) ?: fallback.temperatureC
        val status = batteryInt("status")?.let(::chargeName) ?: fallback.chargeState
        val health = batteryInt("health")?.let(::healthName) ?: fallback.health
        val level = batteryInt("level")?.takeIf { it in 0..100 } ?: fallback.batteryLevel
        val voltage = batteryInt("voltage")?.takeIf { it >= 0 } ?: fallback.voltageMv
        val wakefulness = Regex("mWakefulness=(\\w+)").find(raw)?.groupValues?.getOrNull(1)
        val screenState = when (wakefulness?.lowercase()) {
            "awake", "dreaming" -> "Layar aktif"
            "asleep", "dozing" -> "Layar mati"
            else -> fallback.screenState
        }
        return DeviceSnapshot(
            model = model,
            androidVersion = version,
            batteryLevel = level,
            temperatureC = temperature,
            voltageMv = voltage,
            health = health,
            chargeState = status,
            screenState = screenState
        )
    }

    private fun parseCpu(raw: String, applications: Map<String, InstalledApp>): List<ProcessSample> {
        val highestCpu = mutableMapOf<String, Float>()
        val appsByUid = applications.values.associateBy { it.uid }
        raw.lineSequence().forEach { line ->
            val percent = CPU_PERCENT.find(line)?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: return@forEach
            val packageName = PACKAGE_IN_TEXT.find(line)?.groupValues?.getOrNull(1)
            val app = packageName?.let(applications::get)
                ?: USER_APP_ID.find(line)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.toIntOrNull()
                    ?.let { appsByUid[10_000 + it] }
                ?: return@forEach
            if (app.isSystem) return@forEach
            highestCpu[app.packageName] = maxOf(highestCpu[app.packageName] ?: 0f, percent)
        }
        return highestCpu
            .mapNotNull { (packageName, percent) ->
                applications[packageName]?.let { app ->
                    ProcessSample(packageName, app.label, percent)
                }
            }
            .sortedByDescending { it.cpuPercent }
            .take(MAX_TOP_PROCESSES)
    }

    private fun scoreSuspects(
        applications: Map<String, InstalledApp>,
        cpuSamples: List<ProcessSample>,
        wakeLockPackages: Set<String>,
        alarmEntries: Map<String, Int>,
        dozePackages: Set<String>,
        powerByPackage: Map<String, Double>,
        screenIsOff: Boolean
    ): List<HeatSuspect> {
        val candidates = linkedMapOf<String, Candidate>()
        fun candidate(packageName: String): Candidate? {
            val app = applications[packageName] ?: return null
            if (app.isSystem) return null
            return candidates.getOrPut(packageName) { Candidate(app) }
        }

        cpuSamples.forEach { sample ->
            val item = candidate(sample.packageName) ?: return@forEach
            item.cpuPercent = sample.cpuPercent
            val points = when {
                sample.cpuPercent >= 50f -> 12
                sample.cpuPercent >= 20f -> 8
                sample.cpuPercent >= 5f -> 4
                sample.cpuPercent >= 1f -> 1
                else -> 0
            }
            if (points > 0) item.add(points, "CPU ${formatCpu(sample.cpuPercent)}")
            if (screenIsOff && sample.cpuPercent >= 1f) item.add(3, "CPU aktif saat layar mati")
        }
        wakeLockPackages.forEach { packageName ->
            candidate(packageName)?.apply {
                holdsWakeLock = true
                add(6, "wakelock teramati")
            }
        }
        alarmEntries.forEach { (packageName, entries) ->
            val points = when {
                entries >= 100 -> 6
                entries >= 50 -> 5
                entries >= 20 -> 4
                entries >= 5 -> 3
                entries >= 1 -> 2
                else -> 0
            }
            if (points > 0) candidate(packageName)?.apply {
                this.alarmEntries = entries
                add(points, "$entries entri alarm / wakeup teramati")
            }
        }
        dozePackages.forEach { packageName ->
            candidate(packageName)?.apply {
                dozeExempt = true
                add(1, "dikecualikan dari Doze")
            }
        }
        powerByPackage.forEach { (packageName, mah) ->
            val points = when {
                mah >= 20.0 -> 10
                mah >= 10.0 -> 7
                mah >= 5.0 -> 4
                mah >= 2.0 -> 2
                mah >= 1.0 -> 1
                else -> 0
            }
            if (points > 0) candidate(packageName)?.apply {
                powerMah = mah
                add(points, "${formatMah(mah)} mAh sejak pengisian terakhir")
            }
        }
        return candidates.values
            .asSequence()
            .filter { it.score >= 2 }
            .map { item ->
                HeatSuspect(
                    packageName = item.app.packageName,
                    label = item.app.label,
                    score = item.score,
                    reasons = item.reasons,
                    cpuPercent = item.cpuPercent,
                    powerMah = item.powerMah,
                    holdsWakeLock = item.holdsWakeLock,
                    alarmEntries = item.alarmEntries,
                    dozeExempt = item.dozeExempt,
                    cleanable = item.app.packageName !in PROTECTED_PACKAGES
                )
            }
            .sortedByDescending { it.score }
            .take(MAX_SUSPECTS)
            .toList()
    }

    private fun extractKnownPackages(raw: String, applications: Map<String, InstalledApp>): List<String> =
        PACKAGE_IN_TEXT.findAll(raw)
            .map { it.groupValues[1] }
            .filter { packageName -> applications[packageName]?.isSystem == false }
            .toList()

    private fun parseWakeLockPackages(
        raw: String,
        applications: Map<String, InstalledApp>
    ): Set<String> {
        val appsByUid = applications.values.associateBy { it.uid }
        return buildSet {
            addAll(extractKnownPackages(raw, applications))
            WORK_SOURCE.findAll(raw).forEach { match ->
                val uid = match.groupValues[1].toIntOrNull()
                val namedPackage = match.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() }
                when {
                    namedPackage != null && applications[namedPackage]?.isSystem == false -> add(namedPackage)
                    uid != null && appsByUid[uid]?.isSystem == false -> add(appsByUid.getValue(uid).packageName)
                }
            }
        }
    }

    private fun parsePowerMah(
        raw: String,
        applications: Map<String, InstalledApp>
    ): Map<String, Double> {
        val appsByUid = applications.values.associateBy { it.uid }
        return POWER_ENTRY.findAll(raw)
            .mapNotNull { match ->
                val uid = uidFromBatteryToken(match.groupValues[1]) ?: return@mapNotNull null
                val mah = match.groupValues[2].toDoubleOrNull() ?: return@mapNotNull null
                val app = appsByUid[uid]?.takeUnless { it.isSystem } ?: return@mapNotNull null
                app.packageName to mah
            }
            .toMap()
    }

    private fun uidFromBatteryToken(token: String): Int? = when {
        token.matches(Regex("u0a\\d+")) -> 10_000 + token.removePrefix("u0a").toInt()
        token.matches(Regex("u0_a\\d+")) -> 10_000 + token.removePrefix("u0_a").toInt()
        token.matches(Regex("u999a\\d+")) -> 99_900_000 + 10_000 + token.removePrefix("u999a").toInt()
        token.all(Char::isDigit) -> token.toIntOrNull()?.takeIf { it >= 10_000 }
        else -> null
    }

    private fun isCommandFailure(output: String): Boolean =
        output.contains("__THERMOSCOPE_ERROR__") ||
            output.contains("__THERMOSCOPE_EXIT_") ||
            output.contains("Permission Denial", ignoreCase = true)

    private fun shellIdentity(): String = when (val status = bridge.status()) {
        is dev.clynomious.thermoscope.model.AdbStatus.Ready ->
            if (status.uid == 0) "ROOT (UID 0)" else "ADB SHELL (UID ${status.uid})"
        else -> "ADB terputus"
    }

    private fun formatCpu(value: Float): String = "${(value * 10).roundToInt() / 10f}%"
    private fun formatMah(value: Double): String = "%.1f".format(java.util.Locale.US, value)

    private fun chargeName(status: Int) = when (status) {
        2 -> "Mengisi daya"
        3 -> "Dipakai"
        4 -> "Tidak mengisi"
        5 -> "Penuh"
        else -> "Tidak diketahui"
    }

    private fun healthName(health: Int) = when (health) {
        2 -> "Baik"
        3 -> "Panas berlebih"
        4 -> "Rusak"
        5 -> "Tegangan berlebih"
        6 -> "Gagal"
        7 -> "Terlalu dingin"
        else -> "Tidak diketahui"
    }

    private data class Candidate(
        val app: InstalledApp,
        var score: Int = 0,
        var cpuPercent: Float? = null,
        var powerMah: Double? = null,
        var holdsWakeLock: Boolean = false,
        var alarmEntries: Int = 0,
        var dozeExempt: Boolean = false,
        val reasons: MutableList<String> = mutableListOf()
    ) {
        fun add(points: Int, reason: String) {
            score += points
            reasons += reason
        }
    }

    private companion object {
        val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")
        val PACKAGE_IN_TEXT = Regex("(?<![A-Za-z0-9_])(${PACKAGE_NAME.pattern})(?::[A-Za-z0-9_]+)?")
        val CPU_PERCENT = Regex("^\\s*(\\d+(?:\\.\\d+)?)%")
        val USER_APP_ID = Regex("\\bu0_?a(\\d+)\\b")
        val POWER_ENTRY = Regex("(?m)^\\s*UID\\s+([A-Za-z0-9_]+):\\s+([0-9.]+)")
        val WORK_SOURCE = Regex("WorkSource\\{(\\d+)(?:\\s+([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+))?[^}]*\\}")
        val CRASH_OR_ANR = Regex("am_crash|am_anr", RegexOption.IGNORE_CASE)
        val PROTECTED_PACKAGES = setOf("com.whatsapp", "com.termux")
        const val MAX_TOP_PROCESSES = 8
        const val MAX_SUSPECTS = 12

        val BASIC_COMMAND = """
            printf '__MODEL__\\n'
            getprop ro.product.model
            printf '__ANDROID__\\n'
            getprop ro.build.version.release
            printf '__BATTERY__\\n'
            dumpsys battery
            printf '__POWER__\\n'
            dumpsys power | grep -m 1 'mWakefulness='
        """.trimIndent()
        val CPU_COMMAND = """
            top -b -n 1 -o USER,%CPU,PID,NAME 2>/dev/null | head -n 60
            printf '\\n__CPUINFO__\\n'
            dumpsys cpuinfo | head -n 80
        """.trimIndent()
        val BATTERY_STATS_COMMAND = "dumpsys batterystats --charged | head -n 700"
        val WAKELOCK_COMMAND = "dumpsys power | grep -i -A 40 'Wake Locks' | head -n 120"
        val ALARM_COMMAND = "dumpsys alarm | head -n 280"
        val DOZE_COMMAND = "dumpsys deviceidle whitelist"
        val EVENTS_COMMAND = "logcat -d -b events -t 1800 | grep -E 'am_crash|am_anr' | tail -n 140"
    }
}
