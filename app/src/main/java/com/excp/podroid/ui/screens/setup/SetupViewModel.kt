package com.excp.podroid.ui.screens.setup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.excp.podroid.data.repository.SettingsRepository
import com.excp.podroid.engine.VmEngine
import com.excp.podroid.engine.usb.UsbPassthroughManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SetupViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val engine: VmEngine,
) : ViewModel() {

    private val _setupComplete = MutableStateFlow(false)
    val setupComplete: StateFlow<Boolean> = _setupComplete.asStateFlow()

    /**
     * During first-run the engine pick may still be settling on its QEMU seed,
     * so on a phone whose AVF has no USB support this can briefly read
     * available; the choice is inert there and Settings shows the correct gate.
     */
    fun usbPassthroughAvailable(): Boolean = UsbPassthroughManager.backendSupportsPassthrough(engine.backendId)

    /**
     * Persists all setup choices in a single DataStore transaction so a process
     * kill mid-write can't leave the app in a half-completed setup state.
     */
    fun completeSetup(
        storageSizeGb: Int,
        vmRamMb: Int,
        vmCpus: Int,
        sshEnabled: Boolean,
        storageAccessEnabled: Boolean,
        usbPassthroughEnabled: Boolean,
        loadBalanceEnabled: Boolean,
        bandwidthMbps: Int,
    ) {
        viewModelScope.launch {
            settingsRepository.completeSetup(
                storageSizeGb = storageSizeGb,
                vmRamMb = vmRamMb,
                vmCpus = vmCpus,
                sshEnabled = sshEnabled,
                storageAccessEnabled = storageAccessEnabled,
                usbPassthroughEnabled = usbPassthroughEnabled,
                loadBalanceEnabled = loadBalanceEnabled,
                bandwidthMbps = bandwidthMbps,
            )
            _setupComplete.value = true
        }
    }
}
