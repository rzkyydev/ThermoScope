package dev.clynomious.thermoscope.adb

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import dev.clynomious.thermoscope.model.AdbStatus
import io.github.muntashirakon.adb.AdbStream
import io.github.muntashirakon.adb.AdbPairingRequiredException
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class AdbUnavailableException(message: String) : IllegalStateException(message)

/** In-app ADB client that pairs with this device's own adbd over Wireless debugging TLS. */
class AdbBridge(context: Context) {
    private val appContext = context.applicationContext
    private val manager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ThermoAdbConnectionManager(appContext)
    }
    private val preferences by lazy {
        appContext.getSharedPreferences("wireless_adb", Context.MODE_PRIVATE)
    }
    private var shellSession: ShellSession? = null
    private val nextCommandId = AtomicLong()

    fun status(): AdbStatus {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return AdbStatus.Unavailable("Wireless debugging ADB memerlukan Android 11 atau lebih baru.")
        }
        return try {
            when {
                manager.isConnected -> AdbStatus.Ready(ADB_SHELL_UID)
                isPaired() -> AdbStatus.NotRunning
                else -> AdbStatus.PairingRequired
            }
        } catch (error: Throwable) {
            AdbStatus.Unavailable(error.message ?: "Klien ADB tidak dapat dimuat.")
        }
    }

    fun isPaired(): Boolean = preferences.getBoolean(PAIRED_KEY, false)

    /** Pairing code is shown by Android Settings and is valid only while its dialog is open. */
    fun pairAndConnect(pairingPort: Int, pairingCode: String): AdbStatus {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            throw AdbUnavailableException("Wireless debugging ADB memerlukan Android 11 atau lebih baru.")
        }
        require(pairingPort in 1..65_535) { "Port pairing harus antara 1 dan 65535." }
        require(pairingCode.matches(Regex("\\d{6}"))) { "Kode pairing harus terdiri dari 6 digit." }

        withMulticastLock {
            manager.setHostAddress(LOOPBACK)
            manager.pair(LOOPBACK, pairingPort, pairingCode)
            preferences.edit().putBoolean(PAIRED_KEY, true).apply()
            connectDiscovered()
        }
        return status()
    }

    fun connect(): AdbStatus {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            throw AdbUnavailableException("Wireless debugging ADB memerlukan Android 11 atau lebih baru.")
        }
        if (!isPaired()) throw AdbUnavailableException("Pasangkan ThermoScope ke Wireless debugging dulu.")
        withMulticastLock { connectDiscovered() }
        return status()
    }

    @Synchronized
    fun execute(command: String): String {
        when (val current = status()) {
            is AdbStatus.Ready -> Unit
            AdbStatus.PairingRequired -> throw AdbUnavailableException(
                "Pasangkan ThermoScope melalui Wireless debugging terlebih dahulu."
            )
            AdbStatus.NotRunning -> throw AdbUnavailableException(
                "Wireless debugging belum aktif. Aktifkan di Developer options, lalu hubungkan ulang."
            )
            is AdbStatus.Unavailable -> throw AdbUnavailableException(current.message)
            AdbStatus.Checking -> throw AdbUnavailableException("Memeriksa koneksi ADB.")
        }
        require(command.isNotBlank() && command.length <= MAX_COMMAND_LENGTH) { "Perintah ADB tidak valid." }

        val session = shellSession
            ?.takeUnless { it.stream.isClosed }
            ?: openShellSession().also { shellSession = it }
        val finished = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val watchdog: ScheduledFuture<*> = READ_TIMEOUT_EXECUTOR.schedule({
            if (finished.compareAndSet(false, true)) {
                timedOut.set(true)
                runCatching { session.stream.close() }
                runCatching { manager.disconnect() }
            }
        }, READ_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        try {
            val marker = "$SHELL_END_MARKER-${nextCommandId.incrementAndGet()}"
            session.output.write("$command\nprintf '\\n$marker\\n'\n".toByteArray(StandardCharsets.UTF_8))
            session.output.flush()

            val result = StringBuilder()
            while (true) {
                val line = session.input.readLine()
                    ?: throw IOException("ADB shell menutup sesi sebelum laporan selesai.")
                if (line == marker) break
                result.append(line).append('\n')
                if (result.length > MAX_OUTPUT_LENGTH) {
                    throw AdbUnavailableException("Output ADB melewati batas ukuran laporan.")
                }
            }
            if (!finished.compareAndSet(false, true)) {
                throw AdbUnavailableException("Perintah ADB melewati batas waktu; sambungkan ulang.")
            }
            return result.toString().trimEnd()
        } catch (error: Throwable) {
            shellSession = null
            runCatching { session.stream.close() }
            runCatching { manager.disconnect() }
            if (timedOut.get()) {
                throw AdbUnavailableException("Perintah ADB melewati batas waktu; sambungkan ulang.")
            }
            if (error is AdbUnavailableException) throw error
            throw AdbUnavailableException(error.message ?: "Sesi ADB shell terputus.")
        } finally {
            finished.set(true)
            watchdog.cancel(false)
        }
    }

    @Synchronized
    fun close() {
        shellSession?.let { session -> runCatching { session.stream.close() } }
        shellSession = null
        if (runCatching { manager.isConnected }.getOrDefault(false)) {
            runCatching { manager.disconnect() }
        }
    }

    private fun openShellSession(): ShellSession {
        val stream = manager.openStream("shell:")
        return ShellSession(
            stream = stream,
            input = BufferedReader(InputStreamReader(stream.openInputStream(), StandardCharsets.UTF_8)),
            output = stream.openOutputStream()
        )
    }

    private fun connectDiscovered() {
        try {
            if (!manager.connectTls(appContext, DISCOVERY_TIMEOUT_MILLIS)) {
                throw AdbUnavailableException("Wireless debugging tidak menemukan endpoint ADB TLS.")
            }
        } catch (error: AdbPairingRequiredException) {
            preferences.edit().putBoolean(PAIRED_KEY, false).apply()
            throw AdbUnavailableException("Pairing ditolak Android. Buka ulang kode pairing lalu coba lagi.")
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw AdbUnavailableException("Pencarian endpoint ADB dibatalkan atau melewati batas waktu.")
        } catch (error: Throwable) {
            if (error is AdbUnavailableException) throw error
            throw AdbUnavailableException(error.message ?: "Gagal menghubungkan ke ADB Wireless debugging.")
        }
    }

    private inline fun <T> withMulticastLock(block: () -> T): T {
        val wifi = appContext.getSystemService(WifiManager::class.java)
        val lock = wifi.createMulticastLock("thermoscope-adb-mdns").apply { setReferenceCounted(false) }
        return try {
            lock.acquire()
            block()
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    private data class ShellSession(
        val stream: AdbStream,
        val input: BufferedReader,
        val output: java.io.OutputStream
    )

    private companion object {
        const val ADB_SHELL_UID = 2_000
        const val LOOPBACK = "127.0.0.1"
        const val DISCOVERY_TIMEOUT_MILLIS = 7_000L
        const val MAX_COMMAND_LENGTH = 8_192
        const val MAX_OUTPUT_LENGTH = 256_000
        const val READ_TIMEOUT_MILLIS = 25_000L
        const val SHELL_END_MARKER = "__THERMOSCOPE_ADB_COMPLETE__"
        const val PAIRED_KEY = "paired"
        val READ_TIMEOUT_EXECUTOR = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "thermoscope-adb-timeout").apply { isDaemon = true }
        }
    }
}
