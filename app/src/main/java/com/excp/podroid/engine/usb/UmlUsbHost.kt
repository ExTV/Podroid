/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 *
 * USB passthrough for the UML backend, over USB/IP.
 */
package com.excp.podroid.engine.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

/**
 * Hands devices to podroid-usbip helpers (podroid-usbip.c). The guest keeps one
 * connection parked, and the helper behind it connects to [socketFile] and
 * waits. Attaching sends it the usbfs descriptor; closing our end releases the
 * device, which the guest sees as an unplug.
 */
class UmlUsbHost(private val socketFile: File) : UsbHost {
    private val bound = LocalSocket()
    private val server: LocalServerSocket
    private val parked = Channel<LocalSocket>(Channel.UNLIMITED)
    @Volatile private var closed = false

    init {
        socketFile.delete()
        try {
            bound.bind(LocalSocketAddress(socketFile.path, LocalSocketAddress.Namespace.FILESYSTEM))
            server = LocalServerSocket(bound.fileDescriptor)
        } catch (e: IOException) {
            bound.close()
            throw e
        }
        thread(name = "podroid-usb-accept", isDaemon = true) { acceptLoop() }
    }

    private fun acceptLoop() {
        while (!closed) {
            val helper = try {
                server.accept()
            } catch (e: IOException) {
                if (!closed) Log.w(TAG, "accept failed, no more USB devices this session", e)
                break
            }
            if (parked.trySend(helper).isFailure) helper.close()
        }
    }

    override suspend fun attach(device: UsbDevice, connection: UsbDeviceConnection): Result<UsbHost.Attachment> =
        withContext(Dispatchers.IO) {
            // A helper whose guest side went away left a dead socket behind, so
            // keep going until a live one answers.
            withTimeoutOrNull(HELPER_WAIT_MS) {
                while (true) {
                    val helper = parked.receiveCatching().getOrNull()
                        ?: return@withTimeoutOrNull Result.failure(IOException("the VM has stopped"))
                    val reply = try {
                        handOver(helper, connection)
                    } catch (e: IOException) {
                        Log.d(TAG, "Skipping a dead helper: ${e.message}")
                        null
                    }
                    if (reply == REPLY_OK) {
                        return@withTimeoutOrNull Result.success(UsbHost.Attachment { helper.close() })
                    }
                    helper.close()
                    if (reply != null) {
                        return@withTimeoutOrNull Result.failure(IOException("USB helper: $reply"))
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                null
            } ?: Result.failure(IOException("the VM is not waiting for USB devices"))
        }

    /** The helper's one-line reply, or null when it is already gone. */
    private fun handOver(helper: LocalSocket, connection: UsbDeviceConnection): String? {
        helper.soTimeout = REPLY_TIMEOUT_MS
        ParcelFileDescriptor.fromFd(connection.fileDescriptor).use { pfd ->
            helper.setFileDescriptorsForSend(arrayOf(pfd.fileDescriptor))
            helper.outputStream.write(1)
            helper.setFileDescriptorsForSend(null)
        }
        return helper.inputStream.bufferedReader().readLine()
    }

    fun close() {
        closed = true
        // close() alone does not wake a thread blocked in accept().
        try {
            Os.shutdown(bound.fileDescriptor, OsConstants.SHUT_RDWR)
        } catch (e: ErrnoException) {
            Log.d(TAG, "shutdown of the USB socket: ${e.message}")
        }
        server.close()
        bound.close()
        parked.close()
        while (true) (parked.tryReceive().getOrNull() ?: break).close()
        socketFile.delete()
    }

    private companion object {
        const val TAG = "UmlUsbHost"
        const val REPLY_OK = "OK"
        const val HELPER_WAIT_MS = 10_000L
        const val REPLY_TIMEOUT_MS = 5_000
    }
}
