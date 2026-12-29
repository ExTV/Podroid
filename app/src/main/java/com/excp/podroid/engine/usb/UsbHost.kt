/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 *
 * How a backend hands an opened USB device to its guest.
 */
package com.excp.podroid.engine.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.os.ParcelFileDescriptor
import android.util.Log
import com.excp.podroid.engine.QmpClient
import com.excp.podroid.engine.avf.AvfReflect
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

interface UsbHost {
    /**
     * Hot-plugs [device] into the running guest. [connection] stays open until
     * the returned [Attachment] is detached; the caller closes it.
     */
    suspend fun attach(device: UsbDevice, connection: UsbDeviceConnection): Result<Attachment>

    fun interface Attachment {
        suspend fun detach()
    }
}

/** QEMU: the descriptor goes over QMP (`add-fd`), then `device_add usb-host`. */
class QmpUsbHost(private val qmp: QmpClient) : UsbHost {
    override suspend fun attach(device: UsbDevice, connection: UsbDeviceConnection): Result<UsbHost.Attachment> {
        // fromFd() dups the connection's fd into one we own. add-fd sends it over
        // SCM_RIGHTS, which installs an independent fd in QEMU's table, in a
        // process-wide fdset that outlives this monitor socket. So the local dup
        // can be closed as soon as addFd returns.
        val fdSetId = ParcelFileDescriptor.fromFd(connection.fileDescriptor).use { pfd ->
            qmp.addFd(pfd.fileDescriptor).getOrElse { return Result.failure(it) }
        }
        val qemuId = "podroid_usb_${device.deviceId}"
        val args = JSONObject()
            .put("driver", "usb-host")
            .put("id", qemuId)
            .put("hostdevice", "/dev/fdset/$fdSetId")
        qmp.deviceAdd(args).onFailure { e ->
            qmp.removeFd(fdSetId)
            return Result.failure(e)
        }
        return Result.success(
            UsbHost.Attachment {
                qmp.deviceDel(qemuId).onFailure { Log.w(TAG, "device_del failed for $qemuId", it) }
                qmp.removeFd(fdSetId).onFailure { Log.w(TAG, "remove-fd failed for fdset $fdSetId", it) }
            },
        )
    }

    private companion object { const val TAG = "QmpUsbHost" }
}

/** AVF: VirtualMachine.attachUsbDevice, on Android releases that have it. */
class AvfUsbHost(private val vm: () -> Any?) : UsbHost {
    override suspend fun attach(device: UsbDevice, connection: UsbDeviceConnection): Result<UsbHost.Attachment> {
        val target = vm() ?: return Result.failure(IllegalStateException("AVF VM is not running"))
        return try {
            AvfReflect.attachUsbDevice(target, connection)
            Result.success(
                UsbHost.Attachment {
                    // AVF detaches by vendor and product id, so a second identical
                    // device goes with it. An unplugged one is already gone.
                    runCatching { AvfReflect.detachUsbDevice(target, device) }
                        .onFailure { Log.w(TAG, "detach failed for ${device.deviceName}", it) }
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private companion object { const val TAG = "AvfUsbHost" }
}
