package com.excp.podroid.ui.screens.settings

import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.windowsizeclass.WindowHeightSizeClass
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.excp.podroid.BuildConfig
import com.excp.podroid.R
import com.excp.podroid.engine.usb.UsbPassthroughManager
import com.excp.podroid.data.repository.MAX_PORT_FORWARD_RULES
import com.excp.podroid.data.repository.PortForwardRepository
import com.excp.podroid.data.repository.PortForwardRule
import com.excp.podroid.engine.EngineSelection
import com.excp.podroid.engine.VmState
import com.excp.podroid.engine.avf.AvfCpuPolicy
import com.excp.podroid.engine.avf.AvfDiagnostics
import com.excp.podroid.engine.uml.UmlInfo
import com.excp.podroid.engine.uml.umlRetryOffered
import com.excp.podroid.service.PodroidService
import com.excp.podroid.x11.X11Constants
import com.excp.podroid.util.AppPermissions
import com.excp.podroid.util.openAllFilesAccessSettings
import com.excp.podroid.util.openAppDetailsSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.withContext
import com.excp.podroid.ui.components.AdaptiveContainer
import com.excp.podroid.ui.components.PodroidDestructiveButton
import com.excp.podroid.ui.components.PodroidGhostButton
import com.excp.podroid.ui.components.PodroidInlineAction
import com.excp.podroid.ui.components.PodroidListRow
import com.excp.podroid.ui.components.VmBandwidthChips
import com.excp.podroid.ui.components.VmCpuChips
import com.excp.podroid.ui.components.VmRamChips
import com.excp.podroid.ui.components.VmStorageChips
import com.excp.podroid.ui.components.PodroidChipColors
import com.excp.podroid.ui.components.PodroidSectionLabel
import com.excp.podroid.ui.components.PodroidSwitch
import com.excp.podroid.ui.components.PodroidTopBar
import com.excp.podroid.ui.theme.PodroidTokens
import com.excp.podroid.data.repository.LanguageManager

@Composable
private fun languageDisplayName(language: String, systemDefaultLanguage: String): String {
    val effectiveLang = if (language == "auto") systemDefaultLanguage else language
    return when (effectiveLang) {
        LanguageManager.LANGUAGE_ZH -> stringResource(R.string.language_zh)
        LanguageManager.LANGUAGE_EN -> stringResource(R.string.language_en)
        LanguageManager.LANGUAGE_PT -> stringResource(R.string.language_pt)
        else -> stringResource(R.string.system_default)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    windowSizeClass: WindowSizeClass,
    onNavigateBack: () -> Unit,
    onLanguageChanged: () -> Unit = {},
    onNavigateToContainerBackup: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    val portForwardRules by viewModel.portForwardRules.collectAsStateWithLifecycle()
    val vmState by viewModel.vmState.collectAsStateWithLifecycle()
    val exportError by viewModel.exportError.collectAsStateWithLifecycle()
    val portForwardPartialWarning by viewModel.portForwardPartialWarning.collectAsStateWithLifecycle()
    val umlRetryMessage by viewModel.umlRetryMessage.collectAsStateWithLifecycle()
    val usbPassthrough by viewModel.usbPassthroughEnabled.collectAsStateWithLifecycle()
    val autostartOnBoot by viewModel.autostartOnBoot.collectAsStateWithLifecycle()

    // rememberSaveable: changing the language calls activity.recreate(), which
    // would otherwise silently close any open dialog and collapse Advanced.
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var showResetDialog by rememberSaveable { mutableStateOf(false) }
    var showLanguageDialog by rememberSaveable { mutableStateOf(false) }
    var avfReportText by rememberSaveable { mutableStateOf<String?>(null) }
    // Not rememberSaveable: this flag only tracks the in-flight avfScope coroutine
    // below, which is cancelled on activity.recreate(); restoring a saved `true`
    // would permanently disable the diagnostic button since nothing would ever
    // clear it back to false.
    var avfRunning by remember { mutableStateOf(false) }
    val avfScope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val vmNotRunning = vmState !is VmState.Running && vmState !is VmState.Starting

    // Reactive: a backend swap (or the async first pick resolving after this
    // screen is already composed) must update the AVF diagnostic dialog and
    // the USB row without a re-navigation. A `remember { }` with no key used
    // to cache these forever, including a pre-first-pick QEMU seed (#66).
    val activeBackendId by viewModel.activeBackendIdFlow.collectAsStateWithLifecycle()
    val isUsbPassthroughAvailable = UsbPassthroughManager.backendSupportsPassthrough(activeBackendId)
    val backendFallback by viewModel.backendFallback.collectAsStateWithLifecycle()
    val avfUsable by viewModel.avfUsable.collectAsStateWithLifecycle()
    val avfCpuCap by viewModel.avfCpuCap.collectAsStateWithLifecycle()
    val umlInfo by viewModel.umlInfo.collectAsStateWithLifecycle()

    val runAvfDiagnostic: () -> Unit = {
        if (!avfRunning) {
            avfRunning = true
            avfReportText = ctx.getString(R.string.probing_avf)
            avfScope.launch {
                // probe() reaches the virtualization service over binder.
                val probe = withContext(Dispatchers.IO) { AvfDiagnostics.probe(ctx) }
                val smoke = if (probe.featureSupported && probe.managePermissionGranted) {
                    withContext(Dispatchers.IO) { AvfDiagnostics.runSmokeTest(ctx) }
                } else null
                avfReportText = probe.copy(
                    smokeTestResult = smoke,
                    activeBackend = activeBackendId,
                ).pretty()
                avfRunning = false
            }
        }
    }

    // Re-sync the persisted storageAccessEnabled flag against the real OS grant on
    // every resume (user may have denied all-files-access on the system screen we
    // sent them to, but the DataStore flag still reads true).
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                !Environment.isExternalStorageManager()
            ) {
                viewModel.setStorageAccessEnabled(false)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(exportError) {
        val msg = exportError ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearExportError()
    }
    LaunchedEffect(portForwardPartialWarning) {
        val msg = portForwardPartialWarning ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearPortForwardPartialWarning()
    }
    LaunchedEffect(umlRetryMessage) {
        val msg = umlRetryMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearUmlRetryMessage()
    }

    Scaffold(
        topBar = {
            PodroidTopBar(
                title = stringResource(R.string.settings),
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        val isCompactHeight = windowSizeClass.heightSizeClass == WindowHeightSizeClass.Compact
        AdaptiveContainer(
            windowSizeClass = windowSizeClass,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            maxWidth = if (isCompactHeight) 900 else 600,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    // The default Scaffold contentWindowInsets leave out the
                    // IME, so pad for it before scrolling (edge-to-edge does not
                    // resize the window) to keep the advanced fields reachable.
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = PodroidTokens.Spacing.XL),
            ) {
                // ── APPEARANCE ────────────────────────────────────────
                AppearanceSection(
                    darkTheme = ui.darkTheme,
                    onDarkThemeChange = viewModel::setDarkTheme,
                    dynamicColorEnabled = ui.dynamicColorEnabled,
                    onDynamicColorChange = viewModel::setDynamicColorEnabled,
                )

                // ── LANGUAGE ───────────────────────────────────────────
                LanguageSection(
                    language = ui.language,
                    systemDefaultLanguage = ui.systemDefaultLanguage,
                    onClick = { showLanguageDialog = true },
                )

                // ── VM RESOURCES ──────────────────────────────────────
                VmResourcesSection(
                    vmNotRunning = vmNotRunning,
                    loadBalanceEnabled = ui.loadBalanceEnabled,
                    onLoadBalanceChange = viewModel::setLoadBalanceEnabled,
                    vmRamMb = ui.vmRamMb,
                    onVmRamChange = viewModel::setVmRamMb,
                    vmCpus = ui.vmCpus,
                    onVmCpusChange = viewModel::setVmCpus,
                    avfCpuCap = if (activeBackendId == "avf") avfCpuCap else AvfCpuPolicy.NO_CAP,
                    bandwidthMbps = ui.bandwidthMbps,
                    onBandwidthChange = viewModel::setBandwidthMbps,
                    storageSizeGb = ui.storageSizeGb,
                    onStorageSizeChange = viewModel::setStorageSizeGb,
                    autostartOnBoot = autostartOnBoot,
                    onAutostartChange = viewModel::setAutostartOnBoot,
                )

                // ── NETWORK ───────────────────────────────────────────
                PodroidSectionLabel(stringResource(R.string.network))
                PodroidListRow(
                    label = stringResource(R.string.phone_ip),
                    value = viewModel.phoneIp,
                    mono = true,
                )
                PodroidListRow(
                    label = stringResource(R.string.ssh),
                    onClick = { if (vmNotRunning) viewModel.setSshEnabled(!ui.sshEnabled) },
                    rightSlot = {
                        PodroidSwitch(
                            checked = ui.sshEnabled,
                            onCheckedChange = { viewModel.setSshEnabled(it) },
                            enabled = vmNotRunning,
                        )
                    },
                )
                PortForwardSection(
                    rules = portForwardRules,
                    sshEnabled = ui.sshEnabled,
                    onAdd = { showAddDialog = true },
                    onRemove = { viewModel.removePortForward(it) },
                    onClean = { viewModel.clearPortForwards() },
                )

                // ── STORAGE / SHARING ─────────────────────────────────
                PodroidSectionLabel(stringResource(R.string.storage))
                DownloadsSharingRow(
                    enabled = ui.storageAccessEnabled,
                    vmNotRunning = vmNotRunning,
                    onToggle = { viewModel.setStorageAccessEnabled(it) },
                )
                if (ui.storageAccessEnabled) {
                    PodroidListRow(
                        label = stringResource(R.string.share_all_storage),
                        onClick = { if (vmNotRunning) viewModel.setShareAllStorage(!ui.shareAllStorage) },
                        divider = false,
                        rightSlot = {
                            PodroidSwitch(
                                checked = ui.shareAllStorage,
                                onCheckedChange = { viewModel.setShareAllStorage(it) },
                                enabled = vmNotRunning,
                            )
                        },
                    )
                    Text(
                        text = stringResource(R.string.share_all_storage_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                PodroidListRow(
                    label = stringResource(R.string.container_backup_title),
                    value = stringResource(R.string.container_backup_settings_subtitle),
                    trailing = "›",
                    onClick = onNavigateToContainerBackup,
                )
                UsbPassthroughRow(
                    enabled = usbPassthrough,
                    vmNotRunning = vmNotRunning,
                    available = isUsbPassthroughAvailable,
                    activeBackendId = activeBackendId,
                    onToggle = { viewModel.setUsbPassthroughEnabled(it) },
                )
                Spacer(Modifier.height(PodroidTokens.Spacing.MD))
                PodroidDestructiveButton(
                    text = stringResource(R.string.reset_vm),
                    onClick = { showResetDialog = true },
                )

                // ── ADVANCED ──────────────────────────────────────────
                PodroidSectionLabel(stringResource(R.string.advanced))
                Spacer(Modifier.height(PodroidTokens.Spacing.SM))
                PodroidGhostButton(
                    text = if (advancedExpanded) stringResource(R.string.hide_advanced) else stringResource(R.string.show_advanced),
                    onClick = { advancedExpanded = !advancedExpanded },
                )
                if (advancedExpanded) {
                    PodroidSectionLabel(stringResource(R.string.backend))
                    Spacer(Modifier.height(PodroidTokens.Spacing.SM))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(horizontal = PodroidTokens.Spacing.MD),
                    ) {
                        EngineSelection.entries.forEach { sel ->
                            FilterChip(
                                selected = ui.engineSelection == sel,
                                onClick = { viewModel.setEngineSelection(sel) },
                                enabled = vmNotRunning,
                                label = {
                                    Text(
                                        when (sel) {
                                            EngineSelection.AUTO -> stringResource(R.string.auto)
                                            EngineSelection.AVF  -> stringResource(R.string.avf_kvm)
                                            EngineSelection.QEMU -> stringResource(R.string.qemu_tcg)
                                            EngineSelection.UML  -> stringResource(R.string.backend_uml_experimental)
                                        },
                                        fontFamily = FontFamily.Monospace,
                                    )
                                },
                                shape = RoundedCornerShape(PodroidTokens.Radius.Chip),
                                colors = PodroidChipColors(),
                            )
                        }
                    }
                    // Annotate, don't disable: the user may grant AVF permissions
                    // later, so the chip stays selectable while explaining why the
                    // VM is actually running on QEMU right now.
                    if (ui.engineSelection == EngineSelection.AVF) {
                        backendFallback?.let { reasonResId ->
                            Spacer(Modifier.height(PodroidTokens.Spacing.XS))
                            Text(
                                text = stringResource(
                                    R.string.backend_avf_unavailable,
                                    stringResource(reasonResId),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(horizontal = PodroidTokens.Spacing.MD),
                            )
                        }
                    } else if (ui.engineSelection == EngineSelection.UML) {
                        // UML failed its probe, or was demoted after misbehaving: say why
                        // the VM is running elsewhere and offer a retry.
                        backendFallback?.let { reasonResId ->
                            Spacer(Modifier.height(PodroidTokens.Spacing.XS))
                            Text(
                                text = stringResource(reasonResId),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(horizontal = PodroidTokens.Spacing.MD),
                            )
                        }
                        if (umlRetryOffered(umlInfo.status)) {
                            umlInfo.reason?.let { reason ->
                                Text(
                                    text = stringResource(R.string.uml_reason_detail, reason),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = PodroidTokens.Spacing.MD),
                                )
                            }
                            Spacer(Modifier.height(PodroidTokens.Spacing.XS))
                            PodroidGhostButton(
                                text = stringResource(R.string.uml_try_again),
                                onClick = viewModel::retryUml,
                            )
                        }
                        if (avfUsable) {
                            Spacer(Modifier.height(PodroidTokens.Spacing.XS))
                            Text(
                                text = stringResource(R.string.backend_uml_avf_better_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = PodroidTokens.Spacing.MD),
                            )
                        }
                    } else if (ui.engineSelection == EngineSelection.AUTO) {
                        // Not an error: Auto did its job and kept the VM on QEMU
                        // because this device's AVF build has networking off
                        // (#43) or because AVF is known to freeze this chipset.
                        // Plain secondary text, not the AVF-forced error
                        // styling above.
                        backendFallback?.takeIf {
                            it == R.string.backend_fallback_reason_network ||
                                it == R.string.backend_fallback_reason_host_hang
                        }?.let { reasonResId ->
                            Spacer(Modifier.height(PodroidTokens.Spacing.XS))
                            Text(
                                text = stringResource(reasonResId),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = PodroidTokens.Spacing.MD),
                            )
                        }
                    }
                    Spacer(Modifier.height(PodroidTokens.Spacing.MD))
                    AdvancedFieldsBlock(
                        qemuExtraArgs = ui.qemuExtraArgs,
                        kernelExtraCmdline = ui.kernelExtraCmdline,
                        onQemuChange = viewModel::setQemuExtraArgs,
                        onKernelChange = viewModel::setKernelExtraCmdline,
                        onQemuReset = viewModel::resetQemuExtraArgs,
                        onKernelReset = viewModel::resetKernelExtraCmdline,
                        enabled = vmNotRunning,
                        umlActive = activeBackendId == "uml",
                    )
                }

                // ── ABOUT ─────────────────────────────────────────────
                // Use lifecycle-aware collection to match the rest of the screen.
                val avfVerbose by viewModel.avfVerboseLogging.collectAsStateWithLifecycle()
                AboutSection(
                    avfVerboseLogging = avfVerbose,
                    onAvfVerboseLoggingChange = viewModel::setAvfVerboseLogging,
                    avfRunning = avfRunning,
                    onRunAvfDiagnostic = runAvfDiagnostic,
                    onExportLogs = { viewModel.exportConsoleLogs() },
                    umlInfo = umlInfo.takeIf { ui.engineSelection == EngineSelection.UML },
                )

                Spacer(Modifier.height(PodroidTokens.Spacing.XL2))
            }
        }
    }

    if (showAddDialog) {
        AddPortForwardDialog(
            onDismiss = { showAddDialog = false },
            tableFull = portForwardRules.size >= MAX_PORT_FORWARD_RULES,
            onAdd = { hostPort, guestPort, protocol ->
                // Only close the dialog when the rule was actually added.
                // addPortForward returns false if the (hostPort, protocol) pair
                // already exists; in that case the dialog stays open with an error.
                val added = viewModel.addPortForward(hostPort, guestPort, protocol)
                if (added) showAddDialog = false
                added
            },
        )
    }

    avfReportText?.let { report ->
        AvfDiagnosticDialog(
            report = report,
            onDismiss = { avfReportText = null },
        )
    }

    if (showResetDialog) {
        ResetVmDialog(
            onConfirm = {
                viewModel.resetVm()
                showResetDialog = false
            },
            onDismiss = { showResetDialog = false },
        )
    }

    if (showLanguageDialog) {
        LanguagePickerDialog(
            selectedLanguage = ui.language,
            onSelect = { code ->
                avfScope.launch {
                    viewModel.setLanguage(code)
                    showLanguageDialog = false
                    onLanguageChanged()
                }
            },
            onDismiss = { showLanguageDialog = false },
        )
    }
}

@Composable
private fun AppearanceSection(
    darkTheme: Boolean,
    onDarkThemeChange: (Boolean) -> Unit,
    dynamicColorEnabled: Boolean,
    onDynamicColorChange: (Boolean) -> Unit,
) {
    PodroidSectionLabel(stringResource(R.string.appearance))
    PodroidListRow(
        label = stringResource(R.string.dark_theme),
        onClick = { onDarkThemeChange(!darkTheme) },
        rightSlot = {
            PodroidSwitch(
                checked = darkTheme,
                onCheckedChange = onDarkThemeChange,
            )
        },
    )
    PodroidListRow(
        label = stringResource(R.string.dynamic_color),
        onClick = { onDynamicColorChange(!dynamicColorEnabled) },
        rightSlot = {
            PodroidSwitch(
                checked = dynamicColorEnabled,
                onCheckedChange = onDynamicColorChange,
            )
        },
    )
}

@Composable
private fun LanguageSection(
    language: String,
    systemDefaultLanguage: String,
    onClick: () -> Unit,
) {
    PodroidSectionLabel(stringResource(R.string.language_label))
    PodroidListRow(
        label = stringResource(R.string.language_label),
        value = languageDisplayName(language, systemDefaultLanguage),
        onClick = onClick,
    )
}

@Composable
private fun VmResourcesSection(
    vmNotRunning: Boolean,
    loadBalanceEnabled: Boolean,
    onLoadBalanceChange: (Boolean) -> Unit,
    vmRamMb: Int,
    onVmRamChange: (Int) -> Unit,
    vmCpus: Int,
    onVmCpusChange: (Int) -> Unit,
    avfCpuCap: Int,
    bandwidthMbps: Int,
    onBandwidthChange: (Int) -> Unit,
    storageSizeGb: Int,
    onStorageSizeChange: (Int) -> Unit,
    autostartOnBoot: Boolean,
    onAutostartChange: (Boolean) -> Unit,
) {
    PodroidSectionLabel(stringResource(R.string.vm_resources))
    if (!vmNotRunning) {
        Text(
            text = stringResource(R.string.stop_vm_to_change),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = PodroidTokens.Spacing.SM),
        )
    }
    PodroidListRow(
        label = stringResource(R.string.load_balance),
        onClick = { if (vmNotRunning) onLoadBalanceChange(!loadBalanceEnabled) },
        rightSlot = {
            PodroidSwitch(
                checked = loadBalanceEnabled,
                onCheckedChange = onLoadBalanceChange,
                enabled = vmNotRunning,
            )
        },
    )
    VmRamChips(
        currentMb = vmRamMb,
        onChange = onVmRamChange,
        enabled = vmNotRunning && !loadBalanceEnabled,
    )
    VmCpuChips(
        currentCpus = vmCpus,
        onChange = onVmCpusChange,
        enabled = vmNotRunning && !loadBalanceEnabled,
        capNote = if (avfCpuCap > AvfCpuPolicy.NO_CAP && avfCpuCap < vmCpus) {
            stringResource(R.string.settings_avf_cpu_cap_note, avfCpuCap)
        } else null,
    )
    VmBandwidthChips(
        currentMbps = bandwidthMbps,
        onChange = onBandwidthChange,
        enabled = vmNotRunning && !loadBalanceEnabled,
    )
    VmStorageChips(
        currentGb = storageSizeGb,
        onChange = onStorageSizeChange,
        minGb = storageSizeGb,
        enabled = vmNotRunning && !loadBalanceEnabled,
    )
    PodroidListRow(
        label = stringResource(R.string.autostart_on_boot),
        onClick = { onAutostartChange(!autostartOnBoot) },
        rightSlot = {
            PodroidSwitch(
                checked = autostartOnBoot,
                onCheckedChange = onAutostartChange,
            )
        },
    )
    Text(
        text = stringResource(R.string.autostart_on_boot_desc),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(
            start = PodroidTokens.Spacing.MD,
            end = PodroidTokens.Spacing.MD,
            bottom = PodroidTokens.Spacing.SM,
        ),
    )
}

@Composable
private fun AboutSection(
    avfVerboseLogging: Boolean,
    onAvfVerboseLoggingChange: (Boolean) -> Unit,
    avfRunning: Boolean,
    onRunAvfDiagnostic: () -> Unit,
    onExportLogs: () -> Unit,
    umlInfo: UmlInfo?,
) {
    PodroidSectionLabel(stringResource(R.string.about))
    PodroidListRow(label = stringResource(R.string.version_label), value = "v${BuildConfig.VERSION_NAME}", mono = true)
    PodroidListRow(label = stringResource(R.string.qemu_label), value = "v${BuildConfig.QEMU_VERSION}", mono = true)
    PodroidListRow(label = stringResource(R.string.architecture), value = "AArch64", mono = true)
    PodroidListRow(label = stringResource(R.string.linux_distro), value = "Alpine 3.25", mono = true)
    Spacer(Modifier.height(PodroidTokens.Spacing.MD))
    val uriHandler = LocalUriHandler.current
    PodroidGhostButton(
        text = stringResource(R.string.documentation),
        onClick = { uriHandler.openUri("https://extv.github.io/Podroid/guide/") },
    )
    Spacer(Modifier.height(PodroidTokens.Spacing.SM))
    PodroidGhostButton(
        text = stringResource(R.string.export_diagnostic_log),
        onClick = onExportLogs,
    )
    if (umlInfo != null) {
        val status = umlInfo.status.name.lowercase()
        Text(
            text = umlInfo.reason?.let { stringResource(R.string.uml_diag_status_reason, status, it) }
                ?: stringResource(R.string.uml_diag_status, status),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = PodroidTokens.Spacing.MD),
        )
    }
    Spacer(Modifier.height(PodroidTokens.Spacing.SM))
    PodroidListRow(
        label = stringResource(R.string.verbose_avf_logging),
        onClick = { onAvfVerboseLoggingChange(!avfVerboseLogging) },
        rightSlot = {
            PodroidSwitch(
                checked = avfVerboseLogging,
                onCheckedChange = onAvfVerboseLoggingChange,
            )
        },
    )
    PodroidGhostButton(
        text = if (avfRunning) stringResource(R.string.running_avf_diagnostic) else stringResource(R.string.avf_diagnostic),
        onClick = onRunAvfDiagnostic,
    )
}

@Composable
private fun AvfDiagnosticDialog(
    report: String,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.avf_diagnostic)) },
        text = {
            androidx.compose.material3.Card(
                colors = androidx.compose.material3.CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                androidx.compose.foundation.layout.Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(PodroidTokens.Spacing.SM),
                ) {
                    Text(
                        text = report,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 10.sp,
                            lineHeight = 14.sp,
                        ),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}

@Composable
private fun ResetVmDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.reset_vm_description)) },
        text = {
            Text(stringResource(R.string.reset_vm_text))
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.reset_everything), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun LanguagePickerDialog(
    selectedLanguage: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.language_label)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    "auto" to stringResource(R.string.system_default),
                    "zh" to stringResource(R.string.language_zh),
                    "en" to stringResource(R.string.language_en),
                    "pt" to stringResource(R.string.language_pt),
                ).forEach { (code, label) ->
                    FilterChip(
                        selected = selectedLanguage == code,
                        onClick = { onSelect(code) },
                        label = { Text(label) },
                        shape = RoundedCornerShape(PodroidTokens.Radius.Chip),
                        colors = PodroidChipColors(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun PortForwardSection(
    rules: List<PortForwardRule>,
    sshEnabled: Boolean,
    onAdd: () -> Unit,
    onRemove: (PortForwardRule) -> Unit,
    onClean: () -> Unit,
) {
    var showCleanConfirm by remember { mutableStateOf(false) }

    PodroidListRow(
        label = stringResource(R.string.port_forwards_count, rules.size),
        rightSlot = {
            Row(horizontalArrangement = Arrangement.spacedBy(PodroidTokens.Spacing.SM)) {
                if (rules.isNotEmpty()) {
                    PodroidInlineAction(
                        label = stringResource(R.string.port_forwards_clean),
                        onClick = { showCleanConfirm = true },
                    )
                }
                PodroidInlineAction(label = stringResource(R.string.add_btn), onClick = onAdd)
            }
        },
    )

    // The forwards Podroid sets up itself. They never appear in the rule list
    // because they are not user rules, which left people reading netstat in the
    // guest and guessing what had claimed a port, or trying to add a rule on one
    // and getting a refusal with no visible reason.
    ReservedForwardRow(
        hostPort = PodroidService.SSH_HOST_PORT,
        guestPort = 22,
        purpose = stringResource(
            if (sshEnabled) R.string.port_forward_purpose_ssh else R.string.port_forward_purpose_ssh_off
        ),
        dimmed = !sshEnabled,
    )
    ReservedForwardRow(
        hostPort = X11Constants.VNC_PORT,
        guestPort = X11Constants.VNC_PORT,
        purpose = stringResource(R.string.port_forward_purpose_vnc),
        dimmed = false,
    )
    ReservedForwardRow(
        hostPort = X11Constants.AUDIO_PORT,
        guestPort = X11Constants.AUDIO_PORT,
        purpose = stringResource(R.string.port_forward_purpose_audio),
        dimmed = false,
    )
    LazyColumn(
        modifier = Modifier.heightIn(max = 360.dp),
    ) {
        items(rules, key = { "${it.protocol}:${it.hostPort}" }) { rule ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = PodroidTokens.Spacing.SM),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "${rule.hostPort} → ${rule.guestPort} (${rule.protocol})",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = PodroidTokens.mono(),
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { onRemove(rule) }) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = stringResource(R.string.remove),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
            HorizontalDivider(
                color = MaterialTheme.colorScheme.outline,
                thickness = 1.dp,
            )
        }
    }

    if (showCleanConfirm) {
        AlertDialog(
            onDismissRequest = { showCleanConfirm = false },
            title = { Text(stringResource(R.string.port_forwards_clean_confirm_title)) },
            text = { Text(stringResource(R.string.port_forwards_clean_confirm_body, rules.size)) },
            confirmButton = {
                TextButton(onClick = {
                    onClean()
                    showCleanConfirm = false
                }) {
                    Text(stringResource(R.string.port_forwards_clean_confirm_btn), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showCleanConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

/** One of Podroid's own forwards: shown for reference, with no delete action. */
@Composable
private fun ReservedForwardRow(
    hostPort: Int,
    guestPort: Int,
    purpose: String,
    dimmed: Boolean,
) {
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
        .copy(alpha = if (dimmed) 0.5f else 1f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = PodroidTokens.Spacing.SM),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "$hostPort → $guestPort (tcp)",
            style = MaterialTheme.typography.bodyMedium,
            color = tint,
            fontFamily = PodroidTokens.mono(),
        )
        Text(
            text = purpose,
            style = MaterialTheme.typography.bodySmall,
            color = tint,
        )
    }
    HorizontalDivider(
        color = MaterialTheme.colorScheme.outline,
        thickness = 1.dp,
    )
}

/**
 * Mirrors the setup wizard's storage-access toggle: turn it on and, if needed,
 * jump straight to the system MANAGE_EXTERNAL_STORAGE grant screen.
 *
 * Works on both backends: QEMU shares Downloads via in-process virtio-9p, AVF
 * via an in-process 9p2000.L server the guest mounts over vsock
 * (AvfDownloadsShare) — no SharedPath, no privileged system-app install needed.
 * Only gated on the VM being stopped, since the share is wired up at boot.
 */
@Composable
private fun DownloadsSharingRow(
    enabled: Boolean,
    vmNotRunning: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val canManageAllFiles = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    // Pre-Android-11: a denial turns the share back off (the VM would boot
    // without it otherwise), and a permanent denial sends the user to the app
    // details screen, the only place left to grant it.
    val writeStoragePermLauncher = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        if (!granted) {
            onToggle(false)
            val activity = context as? Activity
            if (activity != null &&
                !ActivityCompat.shouldShowRequestPermissionRationale(
                    activity, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            ) {
                AppPermissions.openAppDetailsSettings(context)
            }
        }
    }

    fun toggleDownloadsSharing(checked: Boolean) {
        onToggle(checked)
        if (checked) {
            if (canManageAllFiles && !Environment.isExternalStorageManager()) {
                AppPermissions.openAllFilesAccessSettings(context)
            } else if (!canManageAllFiles &&
                ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                writeStoragePermLauncher.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }

    PodroidListRow(
        label = stringResource(R.string.downloads_sharing),
        onClick = { if (vmNotRunning) toggleDownloadsSharing(!enabled) },
        rightSlot = {
            PodroidSwitch(
                checked = enabled,
                onCheckedChange = { checked -> toggleDownloadsSharing(checked) },
                enabled = vmNotRunning,
            )
        },
    )
}

/**
 * Mirrors [DownloadsSharingRow] for USB device passthrough. Permission is asked
 * per-device at attach time (no upfront system grant), so this is just an opt-in
 * switch. Adds a USB controller at launch, so it's only editable while the VM is
 * stopped. Disabled where the backend or the Android version cannot do it.
 */
@Composable
private fun UsbPassthroughRow(
    enabled: Boolean,
    vmNotRunning: Boolean,
    available: Boolean,
    activeBackendId: String,
    onToggle: (Boolean) -> Unit,
) {
    PodroidListRow(
        label = stringResource(R.string.usb_passthrough_settings_label),
        onClick = { if (vmNotRunning && available) onToggle(!(enabled && available)) },
        rightSlot = {
            PodroidSwitch(
                checked = enabled && available,
                onCheckedChange = onToggle,
                enabled = vmNotRunning && available,
            )
        },
    )
    Text(
        text = if (available) {
            stringResource(R.string.usb_passthrough_settings_description_available)
        } else if (activeBackendId == "uml") {
            stringResource(R.string.usb_not_available_on_uml)
        } else {
            stringResource(R.string.usb_passthrough_settings_description_unavailable, activeBackendId)
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(
            start = PodroidTokens.Spacing.MD,
            end = PodroidTokens.Spacing.MD,
            bottom = PodroidTokens.Spacing.SM,
        ),
    )
}

@Composable
private fun AdvancedFieldsBlock(
    qemuExtraArgs: String,
    kernelExtraCmdline: String,
    onQemuChange: (String) -> Unit,
    onKernelChange: (String) -> Unit,
    onQemuReset: () -> Unit,
    onKernelReset: () -> Unit,
    enabled: Boolean,
    umlActive: Boolean,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(PodroidTokens.Spacing.MD),
        modifier = Modifier.padding(
            top = PodroidTokens.Spacing.SM,
            bottom = PodroidTokens.Spacing.MD,
        ),
    ) {
        if (!enabled) {
            Text(
                text = stringResource(R.string.stop_vm_before_edit),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        AdvancedTextSetting(
            label = stringResource(if (umlActive) R.string.qemu_extra_args_qemu_only else R.string.extra_qemu_args),
            helper = stringResource(R.string.qemu_args_helper),
            value = qemuExtraArgs,
            enabled = enabled,
            onValueChange = onQemuChange,
            onReset = onQemuReset,
            minLines = 4,
        )
        AdvancedTextSetting(
            label = stringResource(R.string.extra_kernel_cmdline),
            helper = stringResource(R.string.kernel_cmdline_helper),
            value = kernelExtraCmdline,
            enabled = enabled,
            onValueChange = onKernelChange,
            onReset = onKernelReset,
            minLines = 2,
        )
    }
}

@Composable
private fun AddPortForwardDialog(
    onDismiss: () -> Unit,
    // The repository refuses rules past its ceiling. Checking here too keeps the
    // message truthful: without it a refusal would surface as "already forwarded".
    tableFull: Boolean,
    // Returns true if the rule was added, false if it was a duplicate.
    // The dialog shows an error and stays open on false.
    onAdd: (hostPort: Int, guestPort: Int, protocol: String) -> Boolean,
) {
    var hostPort by remember { mutableStateOf("") }
    var guestPort by remember { mutableStateOf("") }
    var protocol by remember { mutableStateOf("tcp") }
    var error by remember { mutableStateOf<String?>(null) }
    val invalidPortsMsg = stringResource(R.string.enter_valid_ports)
    val context = LocalContext.current

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.add_port_forward)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = hostPort,
                    onValueChange = { hostPort = it; error = null },
                    label = { Text(stringResource(R.string.android_port)) },
                    placeholder = { Text(stringResource(R.string.e_g_8080)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = guestPort,
                    onValueChange = { guestPort = it; error = null },
                    label = { Text(stringResource(R.string.vm_port)) },
                    placeholder = { Text(stringResource(R.string.e_g_80)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("tcp", "udp", "both").forEach { proto ->
                        FilterChip(
                            selected = protocol == proto,
                            onClick = { protocol = proto },
                            label = {
                                Text(
                                    proto.uppercase(),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            },
                            shape = RoundedCornerShape(PodroidTokens.Radius.Chip),
                            colors = PodroidChipColors(),
                        )
                    }
                }
                if (error != null) {
                    Text(
                        text = error!!,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val hp = hostPort.toIntOrNull()
                val gp = guestPort.toIntOrNull()
                if (hp == null || gp == null || hp !in 1..65535 || gp !in 1..65535) {
                    error = invalidPortsMsg
                    return@TextButton
                }
                if (hp in PortForwardRepository.RESERVED_HOST_PORTS) {
                    error = context.getString(R.string.port_reserved, hp)
                    return@TextButton
                }
                if (tableFull) {
                    error = context.getString(R.string.port_forward_table_full, MAX_PORT_FORWARD_RULES)
                    return@TextButton
                }
                val added = onAdd(hp, gp, protocol)
                if (!added) error = context.getString(R.string.port_already_forwarded, hp, protocol.uppercase())
            }) {
                Text(stringResource(R.string.add))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun AdvancedTextSetting(
    label: String,
    helper: String,
    value: String,
    enabled: Boolean,
    onValueChange: (String) -> Unit,
    onReset: () -> Unit,
    minLines: Int,
) {
    // Editing is local; we only persist when the field loses focus. Avoids
    // round-tripping every keystroke through DataStore on a multi-line config field.
    // Don't reset local edits on every external emit — only sync when the upstream
    // value actually drifts from what we have buffered (e.g. a Reset tap).
    val localState = remember { mutableStateOf(value) }
    var localValue by localState
    LaunchedEffect(value) {
        if (localValue != value) localValue = value
    }
    var hadFocus by remember { mutableStateOf(false) }

    // Commit a pending edit on dispose: persistence only happens on focus loss,
    // but pressing system back while the field is still focused disposes the
    // composable without a focus-change event, silently dropping the edit.
    // rememberUpdatedState so onDispose sees the latest buffered/upstream values.
    val currentUpstream by rememberUpdatedState(value)
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    DisposableEffect(Unit) {
        onDispose {
            if (hadFocus && localState.value != currentUpstream) {
                currentOnValueChange(localState.value)
            }
        }
    }
    var showResetConfirm by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = localValue,
            onValueChange = { localValue = it },
            label = { Text(label) },
            enabled = enabled,
            singleLine = false,
            minLines = minLines,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { state ->
                    if (state.isFocused) {
                        hadFocus = true
                    } else if (hadFocus && localValue != value) {
                        onValueChange(localValue)
                    }
                },
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = helper,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { showResetConfirm = true }, enabled = enabled) {
                Text(stringResource(R.string.reset))
            }
        }
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text(stringResource(R.string.reset_field_confirm_title, label)) },
            text = { Text(stringResource(R.string.reset_field_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    onReset()
                    showResetConfirm = false
                }) {
                    Text(stringResource(R.string.reset), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}
