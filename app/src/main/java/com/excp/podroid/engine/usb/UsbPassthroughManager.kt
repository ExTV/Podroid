/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 *
 * USB device passthrough into the guest.
 *
 * An unprivileged Android app cannot open the /dev/bus/usb device nodes, so no
 * backend can either. This manager goes through the only channel Android
 * offers: UsbManager hands back an already-open device (UsbDeviceConnection),
 * and the active engine's [UsbHost] passes it on: over QMP on QEMU, through
 * VirtualMachine.attachUsbDevice on AVF, over USB/IP on UML.
 *
 * Everything happens at runtime while the VM is up — there is no manifest
 * <receiver> with a device_filter.xml. The BroadcastReceiver is registered in
 * code only for the duration the VM is Running, so a device can only ever be
 * handed over via a live broadcast while the app itself is running.
 */
package com.excp.podroid.engine.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.excp.podroid.engine.VmEngine
import com.excp.podroid.engine.VmState
import com.excp.podroid.engine.avf.AvfReflect
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

class UsbPassthroughManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val engine: VmEngine,
) {

    /** A device currently handed over to the guest. */
    private data class Entry(
        val connection: UsbDeviceConnection,
        val attachment: UsbHost.Attachment,
    )

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, e -> Log.e(TAG, "USB passthrough coroutine failed", e) }
    )
    private val mutex = Mutex()

    /** Keyed by UsbDevice.deviceName (the stable /dev/bus/usb/... path). */
    private val active = ConcurrentHashMap<String, Entry>()

    @Volatile private var started = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val device = intent.usbDevice() ?: return
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted) {
                        scope.launch { attach(device) }
                    } else {
                        Log.i(TAG, "USB permission denied for ${device.deviceName}")
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> requestAndAttach(device)
                UsbManager.ACTION_USB_DEVICE_DETACHED -> scope.launch { detach(device.deviceName) }
            }
        }
    }

    /**
     * Begin watching for USB devices and pass through anything already plugged
     * in. Called once the VM reaches the Running state. Idempotent.
     */
    fun start() {
        if (started) return
        // Don't arm the receiver or pop a permission dialog that would lead
        // nowhere; Settings explains where the setting is unavailable.
        if (engine.usbHost == null) {
            Log.i(TAG, "USB passthrough not armed: not available on the ${engine.backendId} backend here")
            return
        }
        started = true
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        Log.d(TAG, "USB passthrough armed — scanning ${usbManager.deviceList.size} connected device(s)")
        for (device in usbManager.deviceList.values) requestAndAttach(device)
    }

    /**
     * Stop watching and release every device. Called when the VM leaves the
     * Running state. The VM is being torn down anyway, so the guest
     * side needs no detach — just unwind the Android-side handles.
     */
    fun stop() {
        if (!started) return
        started = false
        runCatching { context.unregisterReceiver(receiver) }
        // Cancel in-flight attach/detach BEFORE snapshotting `active`. An attach
        // parked on a round-trip to the VM unwinds at its suspension point; combined with
        // the `started` re-check in attach(), this stops a near-complete attach from
        // resurrecting an entry after we clear the map (which would leak its fd and
        // block re-passthrough of that device). Keep the scope itself alive: a later
        // start() (VM stop, then restart within one process) must be able to launch
        // again; scope.cancel() would leave a dead Job that silently no-ops.
        scope.coroutineContext.cancelChildren()
        val entries = active.values.toList()
        active.clear()
        for (e in entries) runCatching { e.connection.close() }
        Log.d(TAG, "USB passthrough disarmed — released ${entries.size} device(s)")
    }

    private fun requestAndAttach(device: UsbDevice) {
        if (active.containsKey(device.deviceName)) return
        val interfaces = (0 until device.interfaceCount).map { device.getInterface(it) }
        val hasSerialPort = interfaces.any {
            it.interfaceClass == UsbConstants.USB_CLASS_COMM && it.interfaceSubclass == CDC_SUBCLASS_ACM
        }
        if (!isPassthroughCandidate(device.deviceClass, interfaces.map { it.interfaceClass }, hasSerialPort)) {
            Log.i(TAG, "Keeping input device ${device.deviceName} with Android (HID interface)")
            return
        }
        if (usbManager.hasPermission(device)) {
            scope.launch { attach(device) }
        } else {
            // No manifest device filter — we ask for consent explicitly. The
            // result comes back through `receiver` as ACTION_USB_PERMISSION.
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                flags = flags or PendingIntent.FLAG_MUTABLE
            }
            val pending = PendingIntent.getBroadcast(
                context,
                0,
                Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
                flags,
            )
            usbManager.requestPermission(device, pending)
        }
    }

    private suspend fun attach(device: UsbDevice) {
        mutex.withLock {
            if (!started || engine.state.value !is VmState.Running) return
            if (active.containsKey(device.deviceName)) return

            val host = engine.usbHost ?: return
            val connection = usbManager.openDevice(device)
            if (connection == null) {
                Log.w(TAG, "openDevice() failed for ${device.deviceName}")
                return
            }
            // Every exit that does not hand the connection to `active` closes it
            // in finally, including a cancellation from stop() mid round-trip.
            var kept = false
            try {
                val attachment = host.attach(device, connection).getOrElse { e ->
                    Log.w(TAG, "attaching ${device.deviceName} failed", e)
                    return
                }
                // stop() ran while this attach was finishing. The VM is being torn
                // down, so the guest side needs no detach; just don't resurrect an
                // entry stop() already cleared.
                if (!started) return
                active[device.deviceName] = Entry(connection, attachment)
                kept = true
                Log.i(TAG, "Passed USB device ${device.deviceName} -> guest")
            } finally {
                if (!kept) runCatching { connection.close() }
            }
        }
    }

    private suspend fun detach(deviceName: String) {
        mutex.withLock {
            val entry = active.remove(deviceName) ?: return
            entry.attachment.detach()
            runCatching { entry.connection.close() }
            Log.i(TAG, "Released USB device $deviceName from guest")
        }
    }

    @Suppress("DEPRECATION")
    private fun Intent.usbDevice(): UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    companion object {
        private const val TAG = "UsbPassthrough"
        /** CDC Abstract Control Model: a USB serial port. */
        private const val CDC_SUBCLASS_ACM = 2
        private const val ACTION_USB_PERMISSION = "com.excp.podroid.action.USB_PERMISSION"

        /**
         * QEMU and UML always can, AVF where Android has the API ([avfUsbApi]).
         */
        fun backendSupportsPassthrough(
            backendId: String,
            avfUsbApi: Boolean = AvfReflect.usbApiPresent(),
        ): Boolean = backendId == "qemu" || backendId == "uml" || (backendId == "avf" && avfUsbApi)

        /**
         * Whether a device may be handed to the guest. Passthrough takes the whole
         * device, so anything exposing a HID interface (keyboard, mouse,
         * trackpad, touchscreen, often bundled in a dock alongside other
         * functions) is kept with Android: passing it through would leave the
         * phone with no input.
         *
         * A USB serial port ([hasSerialPort]) lifts that: development boards and
         * debug probes often add a HID interface to it (CircuitPython does by
         * default). Android still asks before each one is handed over.
         */
        fun isPassthroughCandidate(
            deviceClass: Int,
            interfaceClasses: List<Int>,
            hasSerialPort: Boolean = false,
        ): Boolean = hasSerialPort ||
            (deviceClass != UsbConstants.USB_CLASS_HID &&
                interfaceClasses.none { it == UsbConstants.USB_CLASS_HID })
    }
}
