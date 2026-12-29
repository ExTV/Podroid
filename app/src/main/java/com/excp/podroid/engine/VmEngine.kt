/*
 * Podroid
 * Copyright (C) 2024-2026 Podroid contributors
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 */
package com.excp.podroid.engine

import com.excp.podroid.data.repository.PortForwardRule
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import kotlinx.coroutines.flow.StateFlow

/**
 * The seam between Podroid's UI/service layer and a concrete VM runtime
 * (QEMU/TCG, AVF/pKVM on Pixel 8+ with `adb pm grant`, or opt-in UML).
 * Implementations are process singletons; [EngineHolder] is the single binding,
 * picks the concrete engine off the main thread when it is built, and re-picks
 * when the backend selection changes; swapping requires the VM to be stopped.
 */
interface VmEngine {
    val state: StateFlow<VmState>
    val bootStage: StateFlow<String>
    val consoleText: StateFlow<String>

    /**
     * True from the moment a user-initiated stop begins tearing the VM down
     * until it reaches a terminal state. The underlying [state] stays
     * Running/Starting during teardown, so this is a separate signal the UI can
     * use to show a "shutting down" indicator. Additive: it changes no [state]
     * transitions.
     */
    val stopping: StateFlow<Boolean>

    val terminalSession: TerminalSession?

    /** Identifier for logs + the diagnostic dialog. Stable, lowercase. */
    val backendId: String

    /**
     * Wall-clock millis at which the VM reached Running, or null when not
     * running. Defaulted so engine implementations compile unchanged; they
     * override it to drive the uptime readout.
     */
    val runningSinceMs: Long? get() = null

    /** Resident set size of the emulator process (QEMU), in MB; null if unknown. */
    fun emulatorRssMb(): Long? = null

    /** Emulator process PID on the Android host; null when not tracked (e.g. AVF). */
    fun emulatorPid(): Int? = null

    /** QEMU-specific. Null on backends that don't use QMP (e.g. AVF). */
    val qmpClient: QmpClient?

    /** Hands USB devices to the running guest; null where this backend cannot. */
    val usbHost: com.excp.podroid.engine.usb.UsbHost? get() = null

    /**
     * Open a guest -> Android host-bridge connection for the current session, or
     * null if this backend/build can't (default). Called repeatedly by
     * HostRequestServer with retry, so a null here just means "not ready yet".
     */
    fun openHostTransport(): com.excp.podroid.engine.hostbridge.HostTransport? = null

    /**
     * Proxy delegate forwarded to the terminal session client. Set by the
     * terminal UI layer so the engine can relay events before the UI attaches.
     */
    var sessionClientDelegate: TerminalSessionClient?

    /**
     * Publishes a launch failure that happened before a concrete backend's
     * [start] method was entered. EngineHolder layers this into [state] so the
     * existing UI error handling can explain service-side preflight failures.
     * Concrete backends keep the default because these failures happen outside
     * them.
     */
    fun reportStartFailure(message: String) = Unit

    suspend fun start(portForwards: List<PortForwardRule>, config: VmConfig)
    fun stop()

    /** Create (or return the pre-started) terminal session wired to the bridge. */
    fun createTerminalSession(client: TerminalSessionClient): TerminalSession

    /**
     * Apply a port-forward rule live to a running VM. No-op when state is not
     * Running — caller is expected to include the rule in [start]'s argument
     * list for the cold-start path. EngineHolder routes DataStore-flow diffs
     * through these methods.
     */
    suspend fun addPortForward(rule: PortForwardRule)
    suspend fun removePortForward(rule: PortForwardRule)

    /**
     * Of the rules handed to [start], the ones this backend has actually applied
     * by the time the VM reaches Running. Everything else must be pushed in
     * afterwards through [addPortForward].
     *
     * EngineHolder seeds its reconciliation state from this, so an engine that
     * over-reports here loses the difference silently: those rules are recorded
     * as live and never applied. Defaults to all of them, which is true for AVF
     * (its forwarder takes the whole set at start). QEMU narrows it, because a
     * forward on its command line can stop the VM booting at all.
     */
    fun rulesAppliedAtLaunch(all: Collection<PortForwardRule>): Set<PortForwardRule> = all.toSet()

    /**
     * Backend-specific diagnostics for the export log: AVF stop/crash reason +
     * launch config, or QEMU exit code + stderr tail. Empty when there's nothing
     * backend-specific to add. Observational; never mutates VM state.
     */
    fun diagnosticsReport(): String = ""
}

/**
 * Engine-agnostic launch parameters. Strict superset of PodroidQemu.LaunchConfig
 * so existing call sites don't change.
 */
data class VmConfig(
    val ramMb: Int = 512,
    val cpus: Int = 1,
    val sshEnabled: Boolean = false,
    val androidIp: String = "unknown",
    val dnsServers: List<String> = emptyList(),
    val storageSizeGb: Int = 2,
    val storageAccessEnabled: Boolean = false,
    val shareAllStorage: Boolean = false,
    val qemuExtraArgs: String = "",
    val kernelExtraCmdline: String = "",
    val verboseLogging: Boolean = false,
    val x11Dpi: Int = 96,
    val usbPassthroughEnabled: Boolean = false,
    val bandwidthMbps: Int = 0,
)
