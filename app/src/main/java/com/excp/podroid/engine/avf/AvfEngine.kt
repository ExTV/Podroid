/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 *
 * AvfEngine — VmEngine implementation backed by Android Virtualization Framework.
 *
 * Uses AvfReflect for all android.system.virtualmachine.* calls so the APK
 * compiles against the public SDK. On devices without pKVM the start() call
 * lands in the catch branch and transitions to VmState.Error.
 *
 * Terminal wiring: ConsoleFanout bridges AVF console streams to a filesystem
 * unix socket; libpodroid-bridge connects to that socket and splices PTY ↔
 * socket, same as the QEMU path. There is no ctrl socket: the bridge reports
 * resizes through the session's onResize hook, and the engine sends them to
 * the guest over VsockControlChannel, which also carries port-forward ADD and
 * REMOVE commands for the vsock forwarders.
 */
package com.excp.podroid.engine.avf

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.excp.podroid.data.repository.PortForwardRule
import com.excp.podroid.data.repository.SettingsRepository
import com.excp.podroid.engine.BootStageDetector
import com.excp.podroid.engine.ProxySessionClient
import com.excp.podroid.engine.QmpClient
import com.excp.podroid.engine.TerminalBridge
import com.excp.podroid.engine.VmConfig
import com.excp.podroid.engine.VmEngine
import com.excp.podroid.engine.VmState
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

// AVF requires API 34 (UpsideDownCake). EngineHolder only resolves the
// Provider<AvfEngine> when getCapabilities() reports AVF support, which implies
// API 34+, but lint can't see that runtime gate - declaring the class here lets
// the in-class calls to the @RequiresApi(34) avf/* helpers type-check cleanly.
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
@Singleton
class AvfEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsRepository: SettingsRepository,
) : VmEngine {

    companion object {
        private const val TAG = "AvfEngine"
        // Use "podroid" as the VM name. The smoke-test in AvfDiagnostics used
        // "podroid-avf-smoke" — a different name — so there is no config
        // conflict between the two paths.
        private const val VM_NAME = "podroid"
        // Safety net for a guest that never emits "Ready!" (a console quirk, a
        // lost marker, no onStopped/onDied) so it doesn't strand the engine in
        // Starting forever — EngineHolder.trySwap waits on a terminal state, so
        // a stuck Starting blocks backend switch. Sized to match QemuEngine's
        // BOOT_READY_SAFETY_MS: a first boot does dropbear host-key generation
        // (~56s worst case) which AVF performs too. A premature forced-Running
        // is worse on AVF than QEMU — the console.log privacy gate (onVmBytes)
        // closes on leaving Starting, so the tail of a genuinely slow boot
        // (including a late panic) would be lost.
        private const val BOOT_TIMEOUT_MS = 120_000L
        // Upper bound on the best-effort guest flush before stop. Bounded so a
        // hung guest can never block the stop path; the caller proceeds to kill
        // the VM if no SYNCED ack arrives.
        private const val SYNC_TIMEOUT_MS = 8_000L
        // VirtualMachineCallback.STOP_REASON_REBOOT — a guest-requested reboot,
        // which during early boot is the MATCH_HOST topology crash (issue #29).
        private const val STOP_REASON_REBOOT = 5
    }

    private val _state = MutableStateFlow<VmState>(VmState.Idle)
    override val state: StateFlow<VmState> = _state.asStateFlow()

    private val _bootStage = MutableStateFlow("")
    override val bootStage: StateFlow<String> = _bootStage.asStateFlow()

    private val _consoleText = MutableStateFlow("")
    override val consoleText: StateFlow<String> = _consoleText.asStateFlow()

    private val _stopping = MutableStateFlow(false)
    override val stopping: StateFlow<Boolean> = _stopping.asStateFlow()

    // @Volatile: written on the main thread (spawnBridge/createTerminalSession)
    // and on background threads (cleanup via onVmTerminal or the IO stop path),
    // read from both — mirrors the other lifecycle fields below.
    @Volatile
    override var terminalSession: TerminalSession? = null
        private set

    // Wall-clock millis of the most recent →Running transition (both the
    // detector onReady path and the boot-timeout fallback set it), null until
    // running and after cleanup(). Drives the Home uptime readout. @Volatile:
    // set on the detector/timeout thread, read by the UI ticker on another.
    @Volatile private var _runningSinceMs: Long? = null
    override val runningSinceMs: Long? get() = _runningSinceMs

    override val backendId: String = "avf"

    /** AVF has no QMP socket; port forwards ride vsock forwarders and VsockControlChannel instead. */
    override val qmpClient: QmpClient? = null

    override val usbHost: com.excp.podroid.engine.usb.UsbHost?
        get() = if (AvfReflect.usbApiPresent()) com.excp.podroid.engine.usb.AvfUsbHost { vmHandle } else null

    private val proxySessionClient = ProxySessionClient(TAG)

    override var sessionClientDelegate: TerminalSessionClient?
        get() = proxySessionClient.delegate
        set(value) { proxySessionClient.delegate = value }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Serializes the check-and-claim in start(). Two near-simultaneous
    // ACTION_STARTs can both pass PodroidService's main-thread alreadyActive
    // check before either coroutine flips _state to Starting; without this lock
    // both would run launchAttempt against the same VM_NAME (mirrors
    // QemuEngine.startMutex).
    private val startMutex = Mutex()
    // @Volatile: written on the start()/cleanup() thread, read from stop() and
    // addPortForward() on other threads. Every other shared lifecycle field here
    // (control, stopRequested, vmGeneration) is already @Volatile for the same
    // cross-thread visibility reason; vmHandle was the lone unsynchronized gap.
    @Volatile private var vmHandle: Any? = null
    /**
     * Monotonic per-start token. Captured in each VM's callback closures so a
     * late callback from a PREVIOUS VM (callbacks run on ForkJoinPool, so a fast
     * Stop → Start can leave the old VM's events in flight) can't clobber the new
     * VM's state. QemuEngine funnels all state through one exit thread for the
     * same reason; AVF has no single exit thread, so a generation token guards it.
     */
    @Volatile private var vmGeneration: Long = 0
    /**
     * Set by stop() before signalling the framework so a subsequent
     * onError/onStopped/onDied is treated as the expected consequence of a
     * user-initiated stop and never downgrades a clean Stopped to Error.
     */
    @Volatile private var stopRequested = false
    /**
     * Whether this VM lifetime got past the pre-run() stop guard. Set and read
     * under the engine monitor so stop() can tell a never-run VM (left to the
     * launch guard, which ends it Stopped) from one the framework must stop.
     */
    @Volatile private var runInvoked = false
    /** Runs cleanup() exactly once per VM lifetime (every terminal path routes through it). */
    private val cleanedUp = AtomicBoolean(true)
    /** Guards the StringBuilder mutated on the fanout pump thread vs cleared in start(). */
    private val consoleLock = Any()
    private var bootTimeoutJob: kotlinx.coroutines.Job? = null
    private var consoleStream: java.io.InputStream? = null
    private var consoleStreamInput: java.io.OutputStream? = null
    private var fanout: ConsoleFanout? = null
    // Console capture — matches QemuEngine's pattern. Without this AVF kernel
    // panics are invisible (issue #29): the boot bytes only went to the bridge
    // socket + boot detector, never to console.log or the consoleText flow
    // surfaced by the diagnostic exporter.
    private val consoleBuilder = StringBuilder()
    private val maxConsoleSize = 64 * 1024
    private var logOut: java.io.FileOutputStream? = null
    @Volatile private var control: VsockControlChannel? = null
    /** Live AVF Downloads share (9p over vsock); started in bringUpControlChannel(), torn down in cleanup(). */
    @Volatile private var downloadsShare: AvfDownloadsShare? = null
    /**
     * Initial rules captured from start()'s portForwards arg — includes the
     * auto-injected SSH/X11/audio rules that PodroidService adds in-memory
     * (not in DataStore), which EngineHolder's diff loop never sees. Replayed
     * via addPortForward() in the onReady callback. The putIfAbsent dedup in
     * addPortForward handles the race with EngineHolder's parallel dispatch
     * of DataStore rules — whichever path wins owns the forwarder.
     */
    private val initialRules = mutableListOf<com.excp.podroid.data.repository.PortForwardRule>()
    /** vsock port → forwarder. Written via addPortForward/removePortForward only. */
    private val forwarders = java.util.concurrent.ConcurrentHashMap<Int, Forwarder>()
    /**
     * Forwards whose host listener is bound but whose guest ADD was skipped
     * because `control` was still null (the Running-edge race between the
     * detector's onReady and bringUpControlChannel assigning `control`).
     * Flushed by bringUpControlChannel once the channel comes up; the
     * forwarders dedup in addPortForward would otherwise block any later retry.
     */
    private val pendingGuestAdds = java.util.concurrent.ConcurrentHashMap<Int, com.excp.podroid.data.repository.PortForwardRule>()
    @Volatile private var lastSentRows = -1
    @Volatile private var lastSentCols = -1
    /** Latest resize requested while `control` was still null; flushed once bringUpControlChannel() connects. */
    @Volatile private var pendingResize: Pair<Int, Int>? = null

    // Adaptive multi-vCPU fallback (issue #29). The launch args are remembered so
    // an early-boot reset can re-launch with fewer cores WITHOUT going through a
    // terminal state (which would tear the foreground service down). attemptedCpus
    // is the effective count the current boot was started with, read by the
    // onStopped funnel to decide the next rung. See AvfCpuPolicy.
    @Volatile private var lastConfig: VmConfig? = null
    private val lastPortForwards = mutableListOf<com.excp.podroid.data.repository.PortForwardRule>()
    @Volatile private var attemptedCpus = 1
    // True when buildConfig chose the explicit-cpuCount topology (Android 16+
    // raw AIDL, the #29 fix proper) — launchAttempt must then arm the createVm
    // hook; the cmdline carries no nr_cpus on that path.
    @Volatile private var useExplicitCpuCount = false

    /** Backend-specific diagnostics for the export log (observational only). */
    @Volatile private var lastLifecycleEvent: String = "(no lifecycle callback yet)"
    @Volatile private var launchConfigSummary: String = "(VM not started this session)"
    private var resizeDebounceJob: kotlinx.coroutines.Job? = null

    val terminalSockPath: String get() = "${context.filesDir.absolutePath}/avf-terminal.sock"

    // Per-run detector (re-created each launchAttempt, not reset-and-reused).
    // A fresh instance means a prior run's still-draining ConsoleFanout pump
    // feeds the OLD detector (already ready=true, ignored) instead of flipping
    // the NEW boot to Running on a late "Ready!" — the one state-transition
    // path the generation token didn't otherwise cover.
    @Volatile private var detector = newDetector()

    private fun newDetector() = BootStageDetector(_bootStage, _state) {
        // Detector already flipped _state to Running; stamp the uptime origin.
        _runningSinceMs = System.currentTimeMillis()
        Log.i(TAG, "boot Ready! detected — bridge connects via ConsoleFanout")
        // Wipe the boot log from the emulator so the user sees a clean login
        // prompt. AVF only exposes one captured console stream, so unlike
        // QEMU (separate serial.sock for boot) every kernel byte ends up in
        // the PTY scrollback by the time Open Terminal is tapped. ESC c =
        // RIS (full terminal reset); ESC [2J + ESC [H clears + homes the
        // cursor in case the emulator silently ignores RIS.
        val reset = byteArrayOf(0x1b, 'c'.code.toByte(),
            0x1b, '['.code.toByte(), '2'.code.toByte(), 'J'.code.toByte(),
            0x1b, '['.code.toByte(), 'H'.code.toByte())
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching { terminalSession?.emulator?.append(reset, reset.size) }
        }
        bringUpControlChannel()
    }

    /**
     * Bring up the vsock control channel and replay the initial port-forward
     * rules. EngineHolder's diff loop fires on state → Running and dispatches
     * DataStore rules; we replay the initialRules here too because PodroidService
     * auto-injects SSH/X11/audio rules in-memory (never in DataStore) and
     * EngineHolder never sees them. addPortForward's putIfAbsent dedups the
     * parallel path. Idempotent (guarded on a null `control`) so the detector's
     * onReady and the boot-timeout fallback can't both open a second channel.
     */
    @Synchronized
    private fun bringUpControlChannel() {
        if (control != null) return
        val vm = vmHandle ?: return
        val generation = vmGeneration
        val ctl = VsockControlChannel(vm, scope) { vports -> onGuestAddsDropped(generation, vports) }
        // Assign `control` BEFORE replaying initialRules so each replayed
        // addPortForward sees a non-null channel and its ADD lands (the channel
        // buffers commands internally until the guest agent connects). A
        // DataStore rule that raced in ahead of this still has its host listener
        // bound; addPortForward logs a one-time warning for that narrow window.
        control = ctl
        ctl.open()
        // A resize requested while the channel was still down (e.g. during boot)
        // was remembered instead of dropped; send it now that `ctl` is up. This
        // whole function runs @Synchronized on `this`, the same monitor
        // sendResizeDebounced's check-and-store uses, so a resize landing exactly
        // at the Running edge either lands here (write-before-read) or takes the
        // direct-send path once `control` is visibly non-null (read-before-write).
        val resize = pendingResize
        if (resize != null) {
            pendingResize = null
            if (ctl.sendResize(resize.first, resize.second)) {
                lastSentRows = resize.first
                lastSentCols = resize.second
            }
        }
        val shareConfig = lastConfig
        if (shareConfig?.storageAccessEnabled == true) {
            // Assign `downloadsShare` BEFORE calling start() (mirrors `control =
            // ctl; ctl.open()` above): start() only launches a non-blocking
            // connect+serve coroutine now, but a racing cleanup() must always
            // see a non-null share to stop, even in the instant before that
            // coroutine's connect attempt completes. The real outcome
            // ("added"/"unavailable") is logged from inside the coroutine.
            val share = AvfDownloadsShare(vm, scope, com.excp.podroid.engine.SharedStorage.hostDir(shareConfig))
            downloadsShare = share
            Log.i(TAG, "downloadsShare=starting")
            share.start()
        }
        scope.launch {
            // addPortForward now rethrows on failure (for EngineHolder's retry).
            // Guard each replay so one failing rule doesn't abort the rest;
            // EngineHolder's diff still retries genuinely-failed DataStore rules.
            for (rule in initialRules) {
                try {
                    addPortForward(rule)
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Throwable) {
                    Log.w(TAG, "initial forward replay failed for $rule (continuing)", e)
                }
            }
            // A forward can already be bound host-side here without ever
            // reaching the guest: EngineHolder's parallel diff dispatch (or the
            // replay above via the forwarders dedup) may have run addPortForward
            // while `control` was still null, which skips the guest ADD and
            // records it in pendingGuestAdds. Flush those now that `ctl` is up.
            // Snapshot-and-drain under the same monitor addPortForward holds
            // while deciding that same control-null path, so a call still in
            // flight there can't land in pendingGuestAdds after this snapshot
            // is taken and be missed (see the comment in addPortForward).
            synchronized(this) {
                if (pendingGuestAdds.isNotEmpty()) {
                    val toFlush = pendingGuestAdds.entries.toList()
                    for ((vport, rule) in toFlush) {
                        pendingGuestAdds.remove(vport)
                        if (!forwarders.containsKey(vport)) continue
                        if (!ctl.addForward(vport, rule.protocol, "127.0.0.1", rule.guestPort)) {
                            // Dropped (channel closed or queue full): unbind the host
                            // listener rather than leave it with no guest side.
                            Log.w(TAG, "guest ADD for ${rule.hostPort}/${rule.protocol} (vsock:$vport) dropped; " +
                                "host listener removed")
                            forwarders.remove(vport)?.let { fw -> runCatching { fw.close() } }
                        }
                    }
                }
            }
        }
    }

    override suspend fun start(portForwards: List<PortForwardRule>, config: VmConfig) {
        startMutex.withLock {
            if (_state.value is VmState.Running || _state.value is VmState.Starting) return
            // Remember the launch args so the adaptive multi-vCPU fallback (issue
            // #29) can re-launch with fewer cores after an early-boot reset WITHOUT
            // routing through a terminal state (Error/Stopped tears the foreground
            // service down — see PodroidService.observeStateForShutdown). Claim
            // Starting under the lock so a re-entrant start() is rejected.
            lastConfig = config
            synchronized(lastPortForwards) { lastPortForwards.clear(); lastPortForwards.addAll(portForwards) }
            _stopping.value = false
            // Cleared once per user start, not per attempt: a Stop that lands
            // after this point (before or between attempts) must stay recorded
            // so launchAttempt and the adaptive relaunch honour it.
            stopRequested = false
            _state.value = VmState.Starting
        }
        launchAttempt(portForwards, config, bootMsg = "Initializing AVF...")
    }

    /**
     * One VM boot attempt. Split out of start() so the adaptive vCPU fallback
     * (relaunchWithFewerCpus) can re-enter it after an early-boot reset while the
     * state stays Starting. Assumes _state is already Starting. With
     * [preserveConsole] (an adaptive relaunch) console.log is appended to, not
     * truncated, so the failed attempt's early-boot reset capture survives.
     */
    private suspend fun launchAttempt(
        portForwards: List<PortForwardRule>,
        config: VmConfig,
        bootMsg: String,
        preserveConsole: Boolean = false,
    ) {
        // New VM lifetime: bump the generation so any in-flight callback from a
        // prior VM is ignored and arm cleanup() to run once on this run's first
        // terminal transition. stopRequested is NOT cleared here (start() does),
        // so a Stop that already landed is honoured below instead of forgotten.
        val generation = ++vmGeneration
        runInvoked = false
        cleanedUp.set(false)
        if (stopRequested) {
            Log.i(TAG, "AVF launch skipped: stop requested before the attempt began")
            // Ends a still-Starting state as Stopped; cleanup() then re-arms the
            // once-per-lifetime guard even if stop() already made the state terminal.
            onVmTerminal(generation, VmState.Stopped)
            cleanup()
            return
        }
        // Reset console capture from any prior run before we start emitting.
        // Guarded against the prior run's fanout pump still appending (a fast
        // Stop → Start can leave the old vm→bridge pump alive a moment).
        synchronized(consoleLock) { consoleBuilder.clear() }
        _consoleText.value = ""
        initialRules.clear()
        initialRules.addAll(portForwards)
        _bootStage.value = bootMsg
        // Fresh detector per run so a Stop → Start cycle's second boot can fire
        // onReady again AND a prior run's late console bytes can't drive this
        // boot's state (see the field comment).
        detector = newDetector()

        try {
            val mgr = AvfReflect.manager(context)
            val vmConfigObj = buildConfig(mgr, config)

            // AOSP canonical pattern: get-or-create, then attempt to update the
            // config on the existing VM. If AVF rejects the new config as
            // incompatible (e.g. vmOutputCaptured changed from a stale record),
            // delete the old VM and create a fresh one.
            val vm: Any = run {
                val existing = AvfReflect.getOrCreate(mgr, VM_NAME, vmConfigObj)
                runCatching { AvfReflect.setConfig(existing, vmConfigObj) }.fold(
                    onSuccess = { existing },
                    onFailure = {
                        Log.w(TAG, "stale VM config detected (${it.message}); deleting + recreating")
                        AvfReflect.delete(mgr, VM_NAME)
                        AvfReflect.create(mgr, VM_NAME, vmConfigObj)
                    },
                )
            }
            vmHandle = vm

            // Explicit-cpuCount topology (issue #29): arm the createVm rewrite
            // before run(). A failed install poisons the hook process-wide, so
            // the immediate relaunch rebuilds the cmdline on the nr_cpus
            // fallback path — this cannot recurse a second time.
            if (useExplicitCpuCount && !AvfReflect.installExplicitCpuCount(vm, attemptedCpus)) {
                Log.w(TAG, "explicit vCPU hook unavailable at install time; " +
                    "relaunching on the nr_cpus fallback path")
                cleanup()
                launchAttempt(portForwards, config, bootMsg, preserveConsole)
                return
            }

            val cb = AvfReflect.newVmCallback(
                onError = { code, msg ->
                    Log.e(TAG, "VM onError ${AvfReasonCodes.errorCode(code)} msg=$msg")
                    lastLifecycleEvent = "onError(${AvfReasonCodes.errorCode(code)}) msg=${msg ?: "no message"}"
                    // Funnel respects terminal states (won't clobber a user Stop)
                    // and the generation token (ignores a prior VM's late error).
                    onVmTerminal(generation, VmState.Error(
                        "AVF onError(${AvfReasonCodes.errorCode(code)}): ${msg ?: "no message"}"
                    ))
                },
                onStopped = { reason ->
                    Log.i(TAG, "VM onStopped ${AvfReasonCodes.stopReason(reason)}")
                    lastLifecycleEvent = "onStopped(${AvfReasonCodes.stopReason(reason)})"
                    // Adaptive multi-vCPU fallback (issue #29): an early-boot reset
                    // (STOP_REASON_REBOOT while still Starting) with more than one
                    // core attempted is the MATCH_HOST heterogeneous-topology crash
                    // on Tensor G3/G4. Step the core count down and relaunch rather
                    // than surfacing an error; only a reset at 1 core (or a clean
                    // stop) falls through to the normal terminal handling.
                    if (!maybeRelaunchWithFewerCpus(generation, reason)) {
                        // A stop while still Starting means the VM exited during boot;
                        // otherwise it's a clean stop. The funnel maps a user-stop to
                        // Stopped regardless and ignores stale/terminal transitions.
                        val target = if (_state.value is VmState.Starting && !stopRequested) {
                            VmState.Error("VM exited during boot (${AvfReasonCodes.stopReason(reason)})")
                        } else {
                            VmState.Stopped
                        }
                        onVmTerminal(generation, target)
                    }
                },
                onDied = { reason ->
                    // onDied fires on backend-level death (virtmgr/crosvm), often
                    // with no preceding onStopped. Previously it only logged, so a
                    // death while Starting stranded the engine in Starting forever
                    // (UI stuck, EngineHolder.trySwap never released). Drive a
                    // terminal transition + cleanup through the same funnel.
                    Log.w(TAG, "VM onDied ${AvfReasonCodes.stopReason(reason)}")
                    lastLifecycleEvent = "onDied(${AvfReasonCodes.stopReason(reason)})"
                    val target = if (stopRequested) {
                        VmState.Stopped
                    } else {
                        VmState.Error("VM died (${AvfReasonCodes.stopReason(reason)})")
                    }
                    onVmTerminal(generation, target)
                },
            )
            AvfReflect.setCallback(vm, java.util.concurrent.ForkJoinPool.commonPool(), cb)

            val inStream = AvfReflect.consoleOutput(vm)
            val outStream = AvfReflect.consoleInput(vm)
            consoleStream = inStream
            consoleStreamInput = outStream

            // Open console.log fresh (mirrors QemuEngine's monitorBootSerial).
            // The diagnostic exporter cats this path; on AVF it was previously
            // always empty, masking kernel panics like issue #29's reason=5
            // reboot on Pixel 8a. Tee inside ConsoleFanout's vm→bridge pump.
            // An adaptive relaunch appends behind a marker instead, keeping the
            // reset capture of the attempt that failed (the reason the earlycon
            // and ignore_loglevel cmdline flags exist). Boot detection is fed
            // from the live stream by the fresh detector, never from this file.
            val logFile = File(context.filesDir, "console.log")
            if (!preserveConsole) runCatching { logFile.delete() }
            val log = runCatching { java.io.FileOutputStream(logFile, preserveConsole) }
                .onFailure { Log.w(TAG, "console.log open failed (continuing without capture)", it) }
                .getOrNull()
            if (preserveConsole && log != null) {
                runCatching {
                    log.write("\n--- podroid: relaunching with $attemptedCpus vCPU(s) ---\n".toByteArray())
                }.onFailure { Log.w(TAG, "console.log relaunch marker write failed", it) }
            }
            logOut = log

            // Fan out: VM ↔ filesystem socket. The bridge subprocess connects to
            // that socket and splices PTY ↔ socket. BootStageDetector tees the
            // VM output to drive boot-stage + state transitions; onVmBytes tees
            // the boot-phase bytes (Starting only — see the privacy note there)
            // to console.log + the consoleText flow.
            val fo = ConsoleFanout(
                consoleOutput = inStream,
                consoleInput = outStream,
                socketPath = terminalSockPath,
                detector = detector,
                scope = scope,
                onVmBytes = { buf, n ->
                    // PRIVACY: on AVF the console rides hvc0 — the SAME device as the
                    // interactive getty/shell — so persist to console.log ONLY while
                    // booting. Once the VM is Running, hvc0 carries everything the user
                    // types and sees (login, shell I/O, file contents); writing that to
                    // console.log would leak the whole session into the exportable
                    // diagnostic log. Boot output (incl. boot-time kernel panics like
                    // issue #29) is still captured; a later death's reason still lands
                    // via the onStopped/onDied callbacks.
                    if (_state.value is VmState.Starting) {
                        runCatching {
                            log?.write(buf, 0, n)
                            log?.flush()
                        }
                        // UTF-8 decode best-effort (split multi-byte sequences may
                        // surface as U+FFFD here — acceptable for the diagnostic
                        // tail; the raw bytes hit disk faithfully above).
                        // Guard the StringBuilder: this runs on the fanout pump thread
                        // while start() may clear it on another (fast Stop → Start).
                        val snapshot = synchronized(consoleLock) {
                            consoleBuilder.append(String(buf, 0, n, Charsets.UTF_8))
                            if (consoleBuilder.length > maxConsoleSize) {
                                consoleBuilder.delete(0, consoleBuilder.length - maxConsoleSize)
                            }
                            consoleBuilder.toString()
                        }
                        _consoleText.value = snapshot
                    }
                },
            )
            fanout = fo
            fo.start()

            // Final stop-vs-start interleave guard: a user Stop landing during
            // config build / VM create set stopRequested. Don't run() a VM the
            // user already asked to stop: finish through the terminal funnel so
            // the state ends Stopped and cleanup() runs. cleanup() alone never
            // touches _state, and a Stop that landed after vmHandle was set took
            // the live-VM path (no onVmTerminal), so it would strand in Starting.
            // Checked and claimed under the engine monitor: stop() reads runInvoked
            // under the same monitor, so either this guard sees its stopRequested
            // or stop() sees runInvoked and asks the framework to stop the VM.
            val aborted = synchronized(this) {
                if (stopRequested || cleanedUp.get()) {
                    true
                } else {
                    runInvoked = true
                    false
                }
            }
            if (aborted) {
                Log.i(TAG, "AVF launch aborted before run() — stop requested mid-start")
                onVmTerminal(generation, VmState.Stopped)
                return
            }

            AvfReflect.run(vm)
            val status = runCatching { AvfReflect.getStatus(vm) }.getOrDefault(-1)
            Log.i(TAG, "vm.run() returned — VM booting (status=$status)")
            spawnBridge(generation)

            // Boot-timeout fallback (mirrors QemuEngine): the engine leaves
            // Starting only via the detector's "Ready!" or a VM callback. If a
            // console quirk or a lost marker keeps both from firing, promote a
            // still-Starting VM of THIS generation to Running and bring up the
            // control channel (idempotent) so EngineHolder.trySwap can release
            // and the bridge is wired. The generation/cleanedUp guard prevents
            // promoting a VM that already stopped in the delay window.
            bootTimeoutJob = scope.launch {
                kotlinx.coroutines.delay(BOOT_TIMEOUT_MS)
                // Re-check the guard AND flip state under the same monitor that
                // onVmTerminal/cleanup hold (@Synchronized -> this). Otherwise a
                // terminal callback running cleanup() during the delay window
                // (which nulls vmHandle and sets cleanedUp) could be overwritten
                // back to Running here, orphaning the engine with null handles.
                // bringUpControlChannel() runs outside the lock — it only reads
                // vmHandle and bails if null.
                val promoted = synchronized(this@AvfEngine) {
                    if (generation == vmGeneration && !cleanedUp.get() &&
                        _state.value is VmState.Starting) {
                        Log.w(TAG, "AVF boot timeout — forcing Running state")
                        _bootStage.value = "Ready"
                        _runningSinceMs = System.currentTimeMillis()
                        _state.value = VmState.Running
                        true
                    } else {
                        false
                    }
                }
                if (promoted) bringUpControlChannel()
            }
        } catch (e: CancellationException) {
            // The start coroutine runs in PodroidService.serviceScope, cancelled
            // on every stop/teardown; buildConfig has real suspension points (the
            // DataStore cpu-cap read). A cancel landing mid-start is NOT an engine
            // error — letting it fall into the generic catch below would set a
            // sticky Error that poisons the next start (QemuEngine guards the same
            // way). Clean up and let the cancellation propagate.
            Log.i(TAG, "AVF start cancelled (teardown) — not an error")
            cleanup()
            throw e
        } catch (e: Throwable) {
            val cause = e.cause ?: e
            Log.e(TAG, "AVF start failed", cause)
            _state.value = VmState.Error("AVF rejected: ${cause.javaClass.simpleName}: ${cause.message}")
            cleanup()
        }
    }

    /**
     * Adaptive multi-vCPU fallback for the Tensor G3/G4 MATCH_HOST early-boot
     * reset (issue #29). Returns true if it consumed the stop event by scheduling
     * a relaunch with fewer cores; false to let normal terminal handling proceed.
     *
     * Fires only on a STOP_REASON_REBOOT for the live generation, while still
     * Starting, not user-initiated, with more than one core attempted. The next
     * lower count (AvfCpuPolicy.nextRungDown) is persisted so later launches skip
     * straight to a value that boots; the relaunch keeps _state in Starting so the
     * foreground service stays up (a terminal state would tear it down). The
     * ladder is finite and monotonic (e.g. 8 -> 2 -> 1), so this can't loop.
     */
    private fun maybeRelaunchWithFewerCpus(generation: Long, reason: Int): Boolean {
        if (reason != STOP_REASON_REBOOT) return false
        if (generation != vmGeneration) return false
        if (stopRequested || _state.value !is VmState.Starting) return false
        val next = AvfCpuPolicy.nextRungDown(attemptedCpus) ?: return false
        val config = lastConfig ?: return false
        val forwards = synchronized(lastPortForwards) { lastPortForwards.toList() }
        val mode = if (useExplicitCpuCount) "explicit-count" else "MATCH_HOST+nr_cpus"
        Log.w(TAG, "AVF early-boot reset at $attemptedCpus vCPU(s) ($mode topology, #29); " +
            "capping to $next and relaunching")
        scope.launch {
            runCatching { settingsRepository.setAvfCpuCap(next) }
                .onFailure { Log.w(TAG, "persisting AVF cpu cap failed (continuing)", it) }
            // Free the dead VM's resources without a terminal transition: cleanup()
            // never touches _state, and launchAttempt re-arms cleanedUp.
            cleanup()
            // A user Stop landing between the callback-thread check above and here
            // must win: cleanup() ran, so honour the stop instead of relaunching.
            if (stopRequested) {
                Log.i(TAG, "AVF relaunch aborted — stop requested during cleanup")
                onVmTerminal(vmGeneration, VmState.Stopped)
                return@launch
            }
            val plural = if (next == 1) "" else "s"
            launchAttempt(forwards, config, bootMsg = "Retrying with $next core$plural...", preserveConsole = true)
        }
        return true
    }

    /**
     * Spawn libpodroid-bridge.so unconditionally at VM start, NOT on demand.
     * The fanout's accept() loops until the bridge connects; without an early
     * bridge spawn, the VM's console output is never drained and BootStageDetector
     * never sees "Ready!". This matches QemuEngine's autoStartBridge pattern but
     * with inverse timing (QEMU spawns AFTER ready; AVF spawns BEFORE ready).
     * The post is tied to [generation]: if this VM already died and cleanup()
     * ran before it executes, a session installed now would belong to a dead VM
     * and make the next start's spawnBridge skip spawning.
     */
    private fun spawnBridge(generation: Long) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (generation != vmGeneration || cleanedUp.get()) {
                Log.d(TAG, "bridge spawn skipped: VM generation $generation already torn down")
                return@post
            }
            if (terminalSession != null) return@post
            val bridgeExe = TerminalBridge.executable(context)
            if (!bridgeExe.exists()) {
                Log.e(TAG, "bridge missing at ${bridgeExe.absolutePath}")
                return@post
            }
            val sess = TerminalBridge.newSession(
                context, terminalSockPath, ctrlSock = null, client = proxySessionClient,
                onResize = { rows, cols -> sendResizeDebounced(rows, cols) },
                skipKick = true,
            )
            terminalSession = sess
            Log.d(TAG, "AVF bridge auto-spawned (resize-notifying)")
        }
    }

    override fun stop() {
        // Mark the stop as user-initiated FIRST so any in-flight launchAttempt
        // (which checks stopRequested before AvfReflect.run) and any resulting
        // onStopped/onDied/onError is mapped to Stopped, never downgraded to
        // Error. Set on the null-handle path too: a stop landing in the window
        // between _state=Starting and vmHandle=vm must not let launchAttempt
        // proceed to run() a VM the user already asked to stop.
        stopRequested = true
        val vm = vmHandle
        if (vm == null) {
            // Nothing running (or already torn down, or start hasn't reached
            // vmHandle assignment). Make sure state is terminal so
            // EngineHolder.trySwap can release, then run the idempotent cleanup.
            onVmTerminal(vmGeneration, VmState.Stopped)
            return
        }
        // A live VM will tear down asynchronously (sync flush + framework stop +
        // terminal callback). Signal "shutting down" now; cleared in cleanup() on
        // the →Stopped transition, or below if the framework rejects the stop.
        _stopping.value = true
        val generation = vmGeneration
        scope.launch {
            // Best-effort guest flush so unwritten ext4 data hits storage before
            // we kill the VM. Bounded so a hung guest can't block the stop.
            runCatching { control?.syncAndWait(SYNC_TIMEOUT_MS) }
            if (generation != vmGeneration || cleanedUp.get()) return@launch
            // A VM that never reached run() is not running, so the framework would
            // reject stop() and this path would end in Error. stopRequested is
            // already set, so the launch guard before run() ends it Stopped.
            if (!synchronized(this@AvfEngine) { runInvoked }) {
                Log.i(TAG, "AVF stop: VM not yet run; launch guard finishes it as Stopped")
                return@launch
            }
            // Surface (don't swallow) a framework stop() failure: if rejected the
            // VM is still alive, and we must NOT null the handle.
            val requested = runCatching { AvfReflect.stop(vm) }
                .onFailure { Log.w(TAG, "AVF stop() request failed; VM may still be running", it) }
                .isSuccess
            if (!requested) {
                // The framework rejected stop(): the VM may still be live. Surface
                // an Error (not Stopped, which would claim the VM is gone) and
                // still run cleanup(): onVmTerminal ignores every later callback
                // once the state is Error, so skipping it would leak the bound
                // forwarders, control channel, fanout and session, and the next
                // start's bringUpControlChannel would see the stale control and
                // never bring its own up. A VM the framework refused to stop dies
                // with the app process at the latest. Under the same monitor as
                // onVmTerminal so a racing terminal callback cannot interleave.
                synchronized(this@AvfEngine) {
                    if (generation == vmGeneration && !cleanedUp.get()) {
                        _state.value = VmState.Error("AVF stop request rejected; VM may still be running")
                        cleanup()
                    }
                }
                return@launch
            }
            // Drive the final Stopped + cleanup from onStopped/onDied. If no
            // terminal callback arrives, a bounded watchdog forces the transition
            // so we never strand in Running.
            kotlinx.coroutines.delay(5_000L)
            if (generation == vmGeneration && !cleanedUp.get()) {
                Log.w(TAG, "AVF stop: no terminal callback within timeout — forcing Stopped")
                onVmTerminal(generation, VmState.Stopped)
            }
        }
    }

    override fun openHostTransport(): com.excp.podroid.engine.hostbridge.HostTransport? {
        val vm = vmHandle ?: return null
        return com.excp.podroid.engine.hostbridge.AvfHostTransport.open(vm)
    }

    override suspend fun addPortForward(rule: com.excp.podroid.data.repository.PortForwardRule) {
        if (_state.value !is VmState.Running) return
        val vm = vmHandle ?: return
        // TCP keeps vport == hostPort except on the agent's own control and
        // host-bridge ports; UDP is offset so a TCP and a UDP rule on the same
        // host port don't collide on the vsock port space. See AvfVport.
        val vport = AvfVport.forRule(rule)
        // Implicit VNC/audio forwards bind loopback so an authless X session +
        // raw PCM aren't exposed to the LAN; user rules stay 0.0.0.0.
        val bindAddr = if (rule.loopbackOnly) "127.0.0.1" else "0.0.0.0"
        // The forwarder this call created, so a failure path closes exactly it
        // (a start() that threw midway may still hold a bound socket or jobs).
        var created: Forwarder? = null
        try {
            val fw: Forwarder = if (rule.protocol == "udp") {
                VsockUdpForwarder(hostPort = rule.hostPort, guestVsockPort = vport, vm = vm, scope = scope, bindAddress = bindAddr)
            } else {
                VsockPortForwarder(hostPort = rule.hostPort, guestVsockPort = vport, vm = vm, scope = scope, bindAddress = bindAddr)
            }
            created = fw
            // putIfAbsent races safely with a concurrent addPortForward for the
            // same vport — only one forwarder wins; the loser is closed here. fw
            // hasn't been started yet, so close() is a cheap no-op, but it keeps
            // this correct if start() ever moves above putIfAbsent.
            val existing = forwarders.putIfAbsent(vport, fw)
            if (existing != null) {
                Log.d(TAG, "addPortForward($rule) — forwarder already exists for vsock:$vport")
                runCatching { fw.close() }
                return
            }
            // Re-check Running, start(), and decide the control-channel path as
            // one atomic step under the same monitor onVmTerminal holds
            // (@Synchronized -> this). Besides the cleanup() race described
            // below, this also closes the Running-edge race with
            // bringUpControlChannel's pendingGuestAdds flush: that flush takes
            // its snapshot under the same monitor, so this block either runs
            // before the flush (its pendingGuestAdds write is then included in
            // the snapshot) or after it (by which point `control` is already
            // assigned, so it takes the direct-send path instead of buffering).
            // Without this, a call still inside fw.start() when the flush's
            // snapshot is taken could buffer into pendingGuestAdds after the
            // flush already ran, stranding it until the engine restarts.
            synchronized(this) {
                if (_state.value !is VmState.Running) {
                    forwarders.remove(vport)
                    return
                }
                fw.start()
                val ctl = control
                if (ctl != null) {
                    if (!ctl.addForward(vport, rule.protocol, "127.0.0.1", rule.guestPort)) {
                        // The guest ADD was dropped (channel closed, given up, or
                        // queue full): never leave a bound host listener with no
                        // guest side. Unbind it and fail, so EngineHolder does not
                        // record the rule as applied.
                        runCatching { fw.close() }
                        throw IllegalStateException("guest ADD for vsock:$vport dropped by the control channel")
                    }
                } else {
                    Log.w(TAG, "addPortForward(${rule.hostPort}/${rule.protocol}): control channel not up yet; " +
                        "guest ADD skipped (host listener is bound)")
                    pendingGuestAdds[vport] = rule
                }
            }
            Log.i(TAG, "live forward up: ${rule.hostPort}/${rule.protocol} → vsock:$vport → 127.0.0.1:${rule.guestPort}")
        } catch (c: CancellationException) {
            created?.let { dropFailedForwarder(vport, it) }
            throw c
        } catch (e: Throwable) {
            created?.let { dropFailedForwarder(vport, it) }
            Log.w(TAG, "addPortForward($rule) failed", e)
            // Rethrow so EngineHolder's diff records this rule as not-applied and
            // retries on the next diff, instead of permanently treating a
            // transient failure as live. The initialRules replay loop guards each
            // call so one failure there doesn't abort the rest.
            throw e
        }
    }

    /**
     * The control channel dropped queued ADDs that had already been accepted
     * (its connect gave up, or its drain kept failing): those guest listeners
     * will never exist, so unbind the host listeners rather than leave the
     * rules bound with no guest side. Ignored for a torn-down VM lifetime.
     */
    private fun onGuestAddsDropped(generation: Long, vports: List<Int>) {
        if (generation != vmGeneration || cleanedUp.get()) return
        for (vport in vports) {
            pendingGuestAdds.remove(vport)
            val fw = forwarders.remove(vport) ?: continue
            Log.w(TAG, "guest ADD for vsock:$vport dropped by the control channel; host listener removed")
            runCatching { fw.close() }
                .onFailure { Log.w(TAG, "closing the forwarder for vsock:$vport failed", it) }
        }
    }

    /** Unmaps [fw] if it is still the forwarder for [vport] and closes it; close() is idempotent. */
    private fun dropFailedForwarder(vport: Int, fw: Forwarder) {
        forwarders.remove(vport, fw)
        runCatching { fw.close() }
            .onFailure { Log.w(TAG, "closing the failed forwarder for vsock:$vport failed", it) }
    }

    override suspend fun removePortForward(rule: com.excp.podroid.data.repository.PortForwardRule) {
        val vport = AvfVport.forRule(rule)
        val fw = forwarders.remove(vport) ?: return
        pendingGuestAdds.remove(vport)
        runCatching { fw.close() }
        runCatching { control?.removeForward(vport) }
        Log.i(TAG, "live forward down: 0.0.0.0:${rule.hostPort}/${rule.protocol}")
    }

    /**
     * Coalesce SIGWINCH bursts (keyboard slide produces ~25 layout events) into
     * one RESIZE message. 80 ms matches the bridge's RESIZE_DEBOUNCE_MS constant
     * so the AVF behavior tracks the QEMU bridge's user-visible cadence.
     */
    private fun sendResizeDebounced(rows: Int, cols: Int) {
        // Cancel any pending debounce BEFORE the duplicate check: a request for
        // A while a different B is still pending must always replace it, even
        // if A happens to equal the last value actually SENT (lastSentRows/Cols
        // only update once a debounce fires); otherwise the stale B job goes on
        // to fire and A is lost.
        resizeDebounceJob?.cancel()
        if (rows == lastSentRows && cols == lastSentCols) return
        resizeDebounceJob = scope.launch {
            kotlinx.coroutines.delay(80)
            // The null-check-and-store must be atomic with bringUpControlChannel's
            // read/flush of pendingResize (it runs @Synchronized on the engine
            // instance, which is the monitor taken here); otherwise a resize
            // landing exactly at the Running edge could write pendingResize just
            // after bringUpControlChannel already flushed it, stranding it until
            // the next restart. Only the check-and-store happens under the lock;
            // the actual send happens outside it.
            val ctl = synchronized(this@AvfEngine) {
                val current = control
                if (current == null) {
                    // Control channel not up yet (e.g. resize during boot): remember
                    // the latest geometry so bringUpControlChannel() flushes it once
                    // the channel connects, instead of silently dropping it.
                    pendingResize = rows to cols
                }
                current
            } ?: return@launch
            // sendResize queues if the connect retry hasn't completed yet —
            // no need to gate on isOpen.
            // Record the geometry only when the channel took it, so a dropped
            // RESIZE is retried by the next resize call instead of deduped away.
            if (ctl.sendResize(rows, cols)) {
                lastSentRows = rows
                lastSentCols = cols
            }
        }
    }

    override fun createTerminalSession(client: TerminalSessionClient): TerminalSession {
        sessionClientDelegate = client

        // Reuse the boot-time session ONLY if it's still alive. A finished
        // session (bridge died while the VM kept running) must not be handed
        // back, re-entering the terminal screen would otherwise show the dead
        // "[Process completed]" buffer forever. Drop it and fall through to
        // spawn a fresh bridge against the still-running VM.
        val cached = terminalSession
        if (cached != null && cached.isRunning) {
            Log.d(TAG, "Returning auto-spawned AVF terminal session")
            return cached
        }
        if (cached != null) {
            Log.d(TAG, "Cached terminal session is dead, recreating against the running VM")
            terminalSession = null
        } else {
            // start() hasn't reached spawnBridge yet, spawn synchronously as fallback.
            Log.w(TAG, "createTerminalSession called before bridge auto-spawn; spawning now")
        }

        val bridgeExe = TerminalBridge.executable(context)
        if (!bridgeExe.exists()) {
            throw IllegalStateException("podroid-bridge not found at ${bridgeExe.absolutePath}")
        }
        val sess = TerminalBridge.newSession(
            context, terminalSockPath, ctrlSock = null, client = proxySessionClient,
            onResize = { rows, cols -> sendResizeDebounced(rows, cols) },
            // Before Running, getty does not exist yet and would read the kick as an empty login.
            skipKick = _state.value !is VmState.Running,
        )
        terminalSession = sess
        return sess
    }

    /**
     * Single synchronized funnel for the VM lifecycle callbacks (onError /
     * onStopped / onDied), which fire on ForkJoinPool threads and can interleave.
     * Drops events from a stale generation, never overwrites a terminal state
     * (Stopped/Error/Idle), suppresses an Error downgrade of a user-initiated
     * Stopped, and runs cleanup() once on the first terminal transition. A
     * successful start/run never calls this (only the detector flips to Running).
     */
    @Synchronized
    private fun onVmTerminal(generation: Long, newState: VmState) {
        if (generation != vmGeneration) {
            Log.d(TAG, "ignoring stale VM callback (gen $generation != current $vmGeneration)")
            return
        }
        val current = _state.value
        if (current is VmState.Stopped || current is VmState.Idle || current is VmState.Error) {
            // Already terminal; don't let a trailing onError clobber a clean stop.
            return
        }
        // A user-initiated stop already decided the outcome is Stopped; a late
        // framework Error/exit for that same teardown must not downgrade it.
        _state.value = if (stopRequested) VmState.Stopped else newState
        cleanup()
    }

    private fun cleanup() {
        if (cleanedUp.getAndSet(true)) return
        _stopping.value = false
        _runningSinceMs = null
        bootTimeoutJob?.cancel()
        bootTimeoutJob = null
        // Tear down forwarders + control before draining the fanout so the
        // VM doesn't see late vsock connect attempts after onStopped.
        forwarders.values.forEach { runCatching { it.close() } }
        forwarders.clear()
        pendingGuestAdds.clear()
        AvfForwarderDispatcher.shutdown()
        lastSentRows = -1
        lastSentCols = -1
        pendingResize = null
        resizeDebounceJob?.cancel()
        resizeDebounceJob = null
        runCatching { control?.close() }
        control = null
        downloadsShare?.stop()
        downloadsShare = null
        // Close fanout next — drains its coroutines AND closes the console
        // streams (it is their single owner). We hold the same references only
        // to hand them to the fanout; closing them here too would double-close
        // the ParcelFileDescriptor-backed streams from another thread (FD-reuse
        // hazard). Only if the fanout was never constructed (an early start()
        // failure between obtaining the streams and building the fanout) do we
        // close them directly so they don't leak.
        val fo = fanout
        if (fo != null) {
            runCatching { fo.close() }
        } else {
            runCatching { consoleStreamInput?.close() }
            runCatching { consoleStream?.close() }
        }
        fanout = null
        consoleStreamInput = null
        consoleStream = null
        // Flush + close console.log; the tail stays on disk for the next
        // diagnostic export. consoleText flow keeps its last value (UI reads
        // it cached); start() clears both on the next run.
        runCatching {
            logOut?.flush()
            logOut?.close()
        }
        logOut = null
        // Tear down the old terminal session so the next start()'s spawnBridge
        // doesn't short-circuit on the stale reference and leave the fanout's
        // accept() blocked forever (visible as "stuck at Initializing AVF...").
        runCatching { terminalSession?.finishIfRunning() }
        terminalSession = null
        vmHandle = null
    }

    /**
     * Creates (or resizes) the persistent storage disk. Mirrors QemuEngine's
     * helper exactly so a VM can boot under either backend with the same
     * disk identity. The file is sparse — the actual disk allocation grows
     * as the guest writes blocks. Alpine's init formats it ext4 on first
     * boot via the standard initramfs path.
     */
    private fun ensureStorageImage(storageSizeGb: Int): File {
        val storageFile = File(context.filesDir, "storage.img")
        val desiredBytes = storageSizeGb.toLong() * 1024L * 1024L * 1024L
        if (storageFile.exists()) {
            val current = storageFile.length()
            when {
                current == desiredBytes -> return storageFile
                // NEVER delete: storage.img is the persistent ext4 overlay. Grow
                // in place when larger (guest resize2fs claims it on next boot);
                // keep as-is if smaller (shrinking would corrupt the filesystem).
                // Deleting on mismatch could wipe all guest data. See QemuEngine.
                desiredBytes > current -> {
                    runCatching {
                        java.io.RandomAccessFile(storageFile, "rw").use { it.setLength(desiredBytes) }
                    }.onSuccess {
                        Log.i(TAG, "storage.img grown ${current / (1024 * 1024)}MB → ${storageSizeGb}GB (guest resize2fs on next boot)")
                    }.onFailure { Log.e(TAG, "Failed to grow storage.img", it) }
                    return storageFile
                }
                else -> {
                    Log.w(TAG, "storage.img (${current / (1024 * 1024)}MB) larger than requested ${storageSizeGb}GB; keeping existing image (shrink would corrupt the filesystem)")
                    return storageFile
                }
            }
        }
        try {
            java.io.RandomAccessFile(storageFile, "rw").use { it.setLength(desiredBytes) }
            Log.d(TAG, "Created storage.img (${storageSizeGb}GB)")
        } catch (e: Exception) {
            // Don't swallow + boot a 0-byte image into an opaque early-boot stop.
            // Rethrow so start()'s catch surfaces a clear storage error.
            Log.e(TAG, "Failed to create storage.img", e)
            runCatching { storageFile.delete() }
            throw java.io.IOException("Couldn't create the ${storageSizeGb} GB VM disk image: ${e.message}", e)
        }
        return storageFile
    }

    override fun diagnosticsReport(): String = buildString {
        appendLine("backend launch config: $launchConfigSummary")
        appendLine("last VM lifecycle callback: $lastLifecycleEvent")
    }

    private suspend fun buildConfig(mgr: Any, config: VmConfig): Any {
        // Resolve the effective vCPU count: the user's request, clamped by any
        // per-device cap discovered by a prior early-boot reset (issue #29).
        // attemptedCpus feeds the onStopped fallback ladder.
        val cpuCap = runCatching { settingsRepository.getAvfCpuCapSnapshot() }
            .onFailure { if (it is CancellationException) throw it }
            .onFailure { Log.w(TAG, "reading AVF cpu cap failed; using no cap", it) }
            .getOrDefault(AvfCpuPolicy.NO_CAP)
        val effectiveCpus = AvfCpuPolicy.effectiveCpus(config.cpus, cpuCap)
        attemptedCpus = effectiveCpus
        // Multi-core topology mode (issue #29). Preferred: an exact homogeneous
        // vCPU count via the Android 16+ raw AIDL (no heterogeneous host
        // topology cloned into the guest — the confirmed reset trigger on
        // Tensor G3/G4). Fallback: MATCH_HOST bounded by nr_cpus on the kernel
        // cmdline. At 1 core the builder's ONE_CPU already means a clean
        // single-vCPU topology, so neither mechanism is needed.
        useExplicitCpuCount = effectiveCpus > 1 && AvfReflect.supportsExplicitCpuCount()
        // Clear any explicit-count arming left on the process-shared binder proxy
        // from a prior launch. launchAttempt re-arms via installExplicitCpuCount
        // when useExplicitCpuCount is true; on every other path (ONE_CPU, the
        // nr_cpus fallback tier, the ladder's 1-core rescue) a stale count must
        // NOT rewrite this launch's topology back up (issue #29).
        if (!useExplicitCpuCount) AvfReflect.disarmExplicitCpuCount()

        val kernelSrc = File(context.filesDir, "vmlinuz-virt").also {
            require(it.exists()) { "kernel missing at ${it.absolutePath}" }
        }
        val kernel = AvfRawKernel.ensure(kernelSrc)
        val initrd = File(context.filesDir, "initrd.img").also {
            require(it.exists()) { "initrd missing at ${it.absolutePath}" }
        }
        val storage = ensureStorageImage(config.storageSizeGb)
        val squashfs = File(context.filesDir, "alpine-rootfs.squashfs").also {
            require(it.exists()) { "rootfs missing at ${it.absolutePath}" }
        }

        val cb = AvfReflect.newCustomBuilder()
        AvfReflect.setName(cb, VM_NAME)
        AvfReflect.setKernelPath(cb, kernel.absolutePath)
        AvfReflect.setInitrdPath(cb, initrd.absolutePath)
        // Console wiring: hvc0 (virtio-console), NOT ttyS0 (PL011 UART).
        // crosvm's PL011 is rate-limited to ~14 KB/s — fine for boot logs,
        // catastrophic for TUI redraws (a btop frame is 8–16 KB, so each
        // refresh takes ~700 ms–1 s on ttyS0). virtio-console runs at host
        // memory speed. setConsoleInputDevice(hvc0) tells AVF to wire its
        // captured input/output streams to hvc0; `console=hvc0` in the
        // kernel cmdline routes kernel logs the same way; the guest's
        // /etc/inittab spawns the getty on the device named by the
        // `podroid.tty=` marker.
        //
        // `podroid.backend=avf` is a stable backend identifier — used by
        // guest OpenRC scripts (podroid-network, podroid-vsock) to pick
        // AVF-specific behaviour without coupling to the tty choice.
        //
        // `podroid.epoch=...` seeds the wall clock — AVF/crosvm doesn't
        // wire an RTC the way QEMU TCG does, so without this the guest
        // boots at 1970-01-01 and TLS fails on every cert.
        val epoch = System.currentTimeMillis() / 1000
        // earlycon captures kernel output BEFORE hvc0 is up. crosvm folds the
        // 8250 serial into the same stream getConsoleOutput() reads, so a guest
        // that reboots in early boot (e.g. the Tensor G3 MATCH_HOST crash, #29)
        // finally leaves a panic instead of an empty console.log. keep_bootcon
        // keeps it printing after the real console registers.
        val earlycon = "earlycon keep_bootcon"
        // ignore_loglevel makes earlycon print the full early boot (incl. an
        // early-boot panic like the #29 MATCH_HOST reset) into console.log. The
        // default extra cmdline is `loglevel=1 quiet`, which suppresses it, so
        // gate this behind the verbose-logging toggle — on for reporters who need
        // a capture, off for everyone else.
        val verboseFlags = if (config.verboseLogging) " ignore_loglevel" else ""
        // Fallback tier only (devices without the explicit-count AIDL): bound
        // the cores the GUEST KERNEL brings up under MATCH_HOST. The full
        // heterogeneous topology is still emitted; nr_cpus just limits how many
        // vCPUs the kernel onlines (#29). On the explicit-count path the guest
        // gets a clean N-vCPU topology and must online all of them. See
        // AvfCpuPolicy.
        val nrCpusFlag =
            if (effectiveCpus > 1 && !useExplicitCpuCount) " nr_cpus=$effectiveCpus" else ""
        // arm64.nompam: some hypervisors (Pixel 8 Pro on Android 17, #108)
        // advertise MPAM in ID_AA64PFR0 but trap MPAMIDR_EL1, so the guest
        // takes an undefined-instruction oops in init_cpu_features() at 0.000s.
        // The guest never uses MPAM resource control, so hiding it costs nothing.
        val resolvedCmdline = ("console=hvc0 $earlycon root=/dev/ram0 mitigations=off arm64.nompam " +
            "elevator=mq-deadline podroid.tty=hvc0 podroid.backend=avf podroid.epoch=$epoch " +
            "podroid.x11.dpi=${config.x11Dpi}$verboseFlags$nrCpusFlag " +
            (if (config.bandwidthMbps > 0) "podroid.bandwidth=${config.bandwidthMbps} " else "") +
            (com.excp.podroid.engine.SharedStorage.cmdlineFlag(config)?.let { "$it " } ?: "") +
            config.kernelExtraCmdline).trim()
        AvfReflect.addParams(cb, resolvedCmdline)
        if (config.verboseLogging) {
            Log.i(TAG, "verbose: resolved cmdline = $resolvedCmdline")
            Log.i(TAG, "verbose: ramMb=${config.ramMb} cpus=$effectiveCpus (requested ${config.cpus}) " +
                "storageAccess=${config.storageAccessEnabled}")
        }
        AvfReflect.addDisk(cb, storage.absolutePath, writable = true)
        AvfReflect.addDisk(cb, squashfs.absolutePath, writable = false)
        // The actual share is a post-boot AvfDownloadsShare connecting over vsock
        // (see bringUpControlChannel()); the real outcome ("added"/"unavailable")
        // isn't known until then, so this summary just reflects the setting here.
        val shareSummary = if (config.storageAccessEnabled) "pending" else "off"
        AvfReflect.setNetworkSupported(cb, true)
        // Declaring a (headless, display-less) GPU forces virtmgr onto the full
        // `crosvm` instead of `crosvm_minimal`, which on Pixel's APEX lacks the
        // `net` feature and aborts a networked VM at `--net`. See setGpuConfig.
        when (AvfReflect.setGpuConfig(cb)) {
            AvfReflect.GpuConfigOutcome.ATTACHED ->
                Log.i(TAG, "avf: headless GPU attached (forces net-capable crosvm)")
            AvfReflect.GpuConfigOutcome.UNSUPPORTED ->
                Log.i(TAG, "avf: GpuConfig API absent on this AVF revision; full crosvm already in use (benign)")
            AvfReflect.GpuConfigOutcome.FAILED ->
                Log.w(TAG, "avf: headless GPU declaration FAILED (API present, call threw); " +
                    "virtmgr may pick crosvm_minimal, guest networking may not come up")
        }
        // Without this virtmgr passes --no-usb and attachUsbDevice has no controller.
        if (config.usbPassthroughEnabled && AvfReflect.usbApiPresent()) {
            runCatching { AvfReflect.enableUsbController(cb) }
                .onFailure { Log.w(TAG, "avf: USB controller could not be enabled; passthrough will not work", it) }
        }
        val customCfg = AvfReflect.build(cb)

        val vb = AvfReflect.newVmConfigBuilder(context)
        val protectedStr = when (val choice = AvfReflect.applyProtectedVm(mgr, vb)) {
            is AvfCapabilities.ProtectedVmChoice.Unsupported ->
                throw UnsupportedOperationException(choice.reason)
            is AvfCapabilities.ProtectedVmChoice.NonProtected -> {
                Log.i(TAG, "protectedVm=false (device supports non-protected VMs)")
                "false (non-protected supported)"
            }
            is AvfCapabilities.ProtectedVmChoice.Unknown -> {
                Log.w(TAG, "getCapabilities() unavailable; attempted protectedVm=false")
                "false (capabilities unknown)"
            }
        }
        AvfReflect.setMemoryBytes(vb, config.ramMb.toLong() * 1024 * 1024)
        AvfReflect.setNumCpus(vb, effectiveCpus)
        AvfReflect.setDebugLevel(vb, AvfReflect.DEBUG_LEVEL_FULL)
        AvfReflect.setConsoleInputDevice(vb, "hvc0")         // virtio-console (line-rate), NOT PL011
        AvfReflect.setConnectVmConsole(vb, false)            // false: avoid inheriting Activity FDs (SurfaceFlinger sync fences → SELinux denial)
        AvfReflect.setVmOutputCaptured(vb, true)
        AvfReflect.setVmConsoleInputSupported(vb, true)
        AvfReflect.setCustomImageConfig(vb, customCfg)
        val capStr = if (cpuCap > AvfCpuPolicy.NO_CAP) ", cpuCap=$cpuCap" else ""
        val cpuMode = when {
            effectiveCpus <= 1 -> "one-cpu"
            useExplicitCpuCount -> "explicit-count"
            else -> "match-host+nr_cpus"
        }
        launchConfigSummary = "vCPUs=$effectiveCpus ($cpuMode, requested ${config.cpus}$capStr), " +
            "memory=${config.ramMb}MB, console=hvc0, " +
            "protectedVm=$protectedStr, downloadsShare=$shareSummary, verboseLogging=${config.verboseLogging}"
        return AvfReflect.build(vb)
    }
}
