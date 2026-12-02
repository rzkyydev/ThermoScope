package dev.clynomious.thermoscope

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.clynomious.thermoscope.adb.AdbBridge
import dev.clynomious.thermoscope.adb.AdbDiagnosticsRepository
import dev.clynomious.thermoscope.data.NativeDiagnosticsRepository
import dev.clynomious.thermoscope.model.AdbStatus
import dev.clynomious.thermoscope.model.DiagnosticReport
import dev.clynomious.thermoscope.model.HeatSuspect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ThermoUiState(
    val report: DiagnosticReport? = null,
    val adbStatus: AdbStatus = AdbStatus.Checking,
    val isLoading: Boolean = false,
    val isMonitoring: Boolean = false,
    val monitorSamples: Int = 0,
    val message: String? = null
)

class ThermoViewModel(application: Application) : AndroidViewModel(application) {
    private val nativeDiagnostics = NativeDiagnosticsRepository(application)
    // Keep the Wireless debugging identity lazy so normal on-device metrics work without pairing.
    private val adbBridge by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { AdbBridge(application) }
    private val adbDiagnostics by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { AdbDiagnosticsRepository(adbBridge) }
    private val _state = MutableStateFlow(ThermoUiState())
    val state: StateFlow<ThermoUiState> = _state.asStateFlow()
    private var monitorJob: Job? = null

    fun refreshBridgeStatus() {
        _state.update { it.copy(adbStatus = adbBridge.status()) }
    }

    fun refreshNative() {
        viewModelScope.launch { loadNative(showSpinner = true) }
    }

    fun pairAdb(pairingPort: Int, pairingCode: String) {
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, message = null) }
            try {
                val result = withContext(Dispatchers.IO) {
                    adbBridge.pairAndConnect(pairingPort, pairingCode)
                }
                _state.update {
                    it.copy(
                        adbStatus = result,
                        message = "ThermoScope berhasil dipasangkan ke Wireless debugging."
                    )
                }
                loadAdb(showSpinner = false)
            } catch (error: Throwable) {
                _state.update {
                    it.copy(
                        adbStatus = adbBridge.status(),
                        message = "Pairing ADB gagal: ${error.message ?: "error tidak diketahui"}"
                    )
                }
            } finally {
                _state.update { it.copy(isLoading = false) }
            }
        }
    }

    fun connectAdb() {
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, message = null) }
            try {
                val result = withContext(Dispatchers.IO) { adbBridge.connect() }
                _state.update { it.copy(adbStatus = result) }
                loadAdb(showSpinner = false)
            } catch (error: Throwable) {
                _state.update {
                    it.copy(
                        adbStatus = adbBridge.status(),
                        message = "Koneksi ADB gagal: ${error.message ?: "error tidak diketahui"}"
                    )
                }
            } finally {
                _state.update { it.copy(isLoading = false) }
            }
        }
    }

    fun scanAdb() {
        viewModelScope.launch { loadAdb(showSpinner = true) }
    }

    fun toggleMonitoring() {
        if (monitorJob != null) {
            monitorJob?.cancel()
            monitorJob = null
            _state.update { it.copy(isMonitoring = false, message = "Mode pantau dihentikan.") }
            return
        }
        monitorJob = viewModelScope.launch {
            _state.update { it.copy(isMonitoring = true, monitorSamples = 0, message = "Memantau setiap 30 detik.") }
            while (isActive) {
                if (adbBridge.status() is AdbStatus.Ready) {
                    loadAdb(showSpinner = false)
                } else {
                    loadNative(showSpinner = false)
                }
                _state.update { it.copy(monitorSamples = it.monitorSamples + 1) }
                delay(MONITOR_INTERVAL_MILLIS)
            }
        }
    }

    fun forceStop(suspect: HeatSuspect) {
        if (!suspect.cleanable) {
            _state.update { it.copy(message = "Paket ini tidak diizinkan untuk force-stop dari ThermoScope.") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, message = null) }
            try {
                withContext(Dispatchers.IO) { adbDiagnostics.forceStop(suspect.packageName) }
                _state.update {
                    it.copy(message = "${suspect.label} telah diberi perintah force-stop.")
                }
                loadAdb(showSpinner = false)
            } catch (error: Throwable) {
                _state.update { it.copy(message = "Force-stop gagal: ${error.message ?: "error tidak diketahui"}") }
            } finally {
                _state.update { it.copy(isLoading = false, adbStatus = adbBridge.status()) }
            }
        }
    }

    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    private suspend fun loadNative(showSpinner: Boolean) {
        if (showSpinner) _state.update { it.copy(isLoading = true, message = null) }
        try {
            val report = withContext(Dispatchers.Default) { nativeDiagnostics.scan() }
            _state.update {
                it.copy(report = report, adbStatus = adbBridge.status(), isLoading = false)
            }
        } catch (error: Throwable) {
            _state.update {
                it.copy(
                    adbStatus = adbBridge.status(),
                    isLoading = false,
                    message = "Scan perangkat gagal: ${error.message ?: "error tidak diketahui"}"
                )
            }
        }
    }

    private suspend fun loadAdb(showSpinner: Boolean) {
        if (showSpinner) _state.update { it.copy(isLoading = true, message = null) }
        try {
            val baseline = withContext(Dispatchers.Default) { nativeDiagnostics.scan() }
            val applications = withContext(Dispatchers.Default) { nativeDiagnostics.installedApps() }
            val report = withContext(Dispatchers.IO) {
                adbDiagnostics.scan(baseline.device, applications)
            }
            _state.update {
                it.copy(report = report, adbStatus = adbBridge.status(), isLoading = false)
            }
        } catch (error: Throwable) {
            _state.update {
                it.copy(
                    adbStatus = adbBridge.status(),
                    isLoading = false,
                    message = "Scan ADB gagal: ${error.message ?: "error tidak diketahui"}"
                )
            }
        }
    }

    override fun onCleared() {
        monitorJob?.cancel()
        adbBridge.close()
        super.onCleared()
    }

    private companion object {
        const val MONITOR_INTERVAL_MILLIS = 30_000L
    }

    class Factory(private val application: Application) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (!modelClass.isAssignableFrom(ThermoViewModel::class.java)) {
                throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
            }
            @Suppress("UNCHECKED_CAST")
            return ThermoViewModel(application) as T
        }
    }
}
