/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 *
 * Line-oriented control channel from the Android side to podroid-vsock-agent.
 * Single connection — the guest serializes commands so we never need request
 * IDs or response correlation. A failed write is queued and resent after the
 * reconnect; a send that is dropped returns false so the caller (engine) can
 * undo its side and surface the failure. A queued ADD that is dropped later
 * (the connect loop gave up, or the drain kept failing) is reported through
 * onAddsDropped, so the engine can unbind the host listener it belongs to.
 *
 * Wire format (LF-terminated ASCII):
 *   RESIZE <rows> <cols>
 *   ADD    <vport> <tcp|udp> <host> <gport>
 *   REMOVE <vport>
 *   PING                      → agent replies "PONG\n" (we ignore the reply)
 *   SYNC                      → agent runs sync(2), replies "SYNCED\n"
 */
package com.excp.podroid.engine.avf

import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.io.PrintWriter

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class VsockControlChannel(
    private val vm: Any,
    private val scope: CoroutineScope,
    /** Vsock ports of queued ADDs dropped after their send returned true. Called off the monitor. */
    private val onAddsDropped: (List<Int>) -> Unit = {},
) {
    companion object {
        const val CTL_PORT: Long = 9100L

        /** The vsock port of an `ADD <vport> ...` line, or null for any other command. */
        internal fun addVport(line: String): Int? =
            if (line.startsWith("ADD ")) line.split(' ').getOrNull(1)?.toIntOrNull() else null

        private const val TAG = "VsockControlChannel"
        private const val MAX_ATTEMPTS = 30
        // Cap the pre-connect queue. Without a cap, every RESIZE (a keyboard
        // slide fires ~25) appended forever once the connect gave up — an
        // unbounded leak that also replayed stale resizes if a connect
        // eventually succeeded. RESIZE is coalesced (only the latest matters),
        // so the cap mainly bounds ADD/REMOVE churn before first connect. It
        // must hold a full boot replay (every persisted rule plus the implicit
        // SSH/VNC/audio forwards), or the ADDs past the cap would be dropped.
        private const val MAX_PENDING = com.excp.podroid.data.repository.MAX_PORT_FORWARD_RULES + 64
    }

    private var pfd: ParcelFileDescriptor? = null
    private var writer: PrintWriter? = null
    // @Volatile: assigned in open()/reconnect() off one thread, cancelled in the
    // @Synchronized close() on another — without it a stale null could skip the cancel.
    @Volatile private var connectJob: Job? = null
    @Volatile private var closed = false
    /** Set once the retry loop exhausts; further sends are dropped, not queued. */
    private var gaveUp = false
    private var warnedUnavailable = false
    /** Consecutive drains cut short by a write error; reset by a complete drain. */
    private var drainFailures = 0

    /**
     * Commands written before the agent connection is established. Drained
     * in-order once open() succeeds. Without this, the first ADDs fired from
     * AvfEngine.detector.onReady silently drop because open()'s retry
     * coroutine hasn't run yet (same-tick scheduling race).
     */
    private val pending = mutableListOf<String>()

    /**
     * Open the connection. The guest agent may not be ready immediately after
     * VM Running fires (OpenRC sequencing), so we retry on a short backoff.
     * Commands enqueued via sendResize/addForward/removeForward before connect
     * succeeds are buffered and flushed in order on first success.
     */
    fun open() {
        connectJob = scope.launch(Dispatchers.IO) {
            var attempt = 0
            while (!closed && attempt < MAX_ATTEMPTS) {
                var dropped: List<String> = emptyList()
                val ok = runCatching {
                    val p = AvfReflect.connectVsock(vm, CTL_PORT)
                    val w = PrintWriter(ParcelFileDescriptor.AutoCloseOutputStream(p), /* autoFlush */ true)
                    synchronized(this@VsockControlChannel) {
                        if (closed) { runCatching { p.close() }; return@launch }
                        pfd = p
                        writer = w
                        // Drain anything queued before we got connected. writeLine
                        // checks checkError() after each println; a mid-drain dead
                        // connection tears down + re-arms (and stops the drain) so we
                        // don't spin writing into a broken pipe. Snapshot first so the
                        // re-arm path can't mutate `pending` while we iterate it.
                        val toDrain = pending.toList()
                        pending.clear()
                        val failedAt = toDrain.indexOfFirst { !writeLine(w, it) }
                        if (failedAt < 0) {
                            drainFailures = 0
                        } else if (++drainFailures <= MAX_ATTEMPTS) {
                            // Put the failed line and everything after it back, in
                            // order, so the re-armed connect's drain resends them
                            // (an ADD lost here would leave a host listener with no
                            // guest side). Bounded so a channel whose writes keep
                            // failing right after connect cannot loop forever, and
                            // by MAX_PENDING like every other enqueue.
                            val remainder = toDrain.subList(failedAt, toDrain.size)
                            val room = (MAX_PENDING - pending.size).coerceAtLeast(0)
                            pending.addAll(0, remainder.take(room))
                            dropped = remainder.drop(room)
                            if (dropped.isNotEmpty()) {
                                Log.w(TAG, "pending queue full ($MAX_PENDING); dropping ${dropped.size} " +
                                    "re-queued commands (first: ${dropped.first()})")
                            }
                        } else {
                            dropped = toDrain.subList(failedAt, toDrain.size)
                            Log.w(TAG, "control channel: drain kept failing; dropping " +
                                "${dropped.size} commands (first: ${dropped.first()})")
                        }
                    }
                    Log.d(TAG, "control channel connected after ${attempt + 1} attempts")
                    true
                }.getOrElse { false }
                reportDroppedAdds(dropped)
                if (ok) return@launch
                attempt += 1
                kotlinx.coroutines.delay(500)
            }
            // Connect never succeeded: stop queueing so later sends don't grow
            // `pending` without bound. Drop the buffer; it can never be drained.
            val dropped = synchronized(this@VsockControlChannel) {
                gaveUp = true
                pending.toList().also { pending.clear() }
            }
            Log.w(TAG, "control channel: gave up after $attempt attempts")
            reportDroppedAdds(dropped)
        }
    }

    /**
     * Tells the engine which queued ADDs will never reach the guest, so it can
     * close their host listeners. Must be called without holding the monitor:
     * the engine holds its own monitor while calling into this class. A closed
     * channel reports nothing, since the engine's cleanup already closed them.
     */
    private fun reportDroppedAdds(lines: List<String>) {
        if (closed) return
        val vports = lines.mapNotNull { addVport(it) }
        if (vports.isNotEmpty()) onAddsDropped(vports)
    }

    /**
     * Write one line and check for a silently-swallowed I/O error. PrintWriter
     * never throws on a dead socket — it only flips an internal flag exposed via
     * checkError(). Without this poll a dropped guest agent meant every
     * RESIZE/ADD/REMOVE was lost forever with no signal and no reconnect. On
     * error we tear down the writer/pfd and re-arm the connect loop so a later
     * command reconnects. Returns true if the write looks healthy.
     *
     * Caller must hold the instance monitor (both call sites are @Synchronized
     * or run inside `synchronized(this)`).
     */
    private fun writeLine(w: PrintWriter, line: String): Boolean {
        w.println(line)
        if (!w.checkError()) return true
        Log.w(TAG, "control channel write error on '$line'; tearing down + reconnecting")
        reconnect()
        return false
    }

    /**
     * Tear down a dead connection and re-arm the retry loop so the next command
     * reconnects. Idempotent against close(): a closed channel never reconnects.
     * The in-flight line that triggered this is not written here: its caller
     * re-queues it (sendOrQueue for RESIZE/ADD/REMOVE, the connect drain for
     * its own remainder) so the reconnect's drain resends it.
     * Caller must hold the instance monitor.
     */
    private fun reconnect() {
        if (closed) return
        runCatching { writer?.close() }
        runCatching { pfd?.close() }
        writer = null
        pfd = null
        // Clear gaveUp so the fresh open() actually retries instead of immediately
        // dropping; cancel any prior connect coroutine before launching a new one.
        gaveUp = false
        warnedUnavailable = false
        runCatching { connectJob?.cancel() }
        open()
    }

    /**
     * Returns true when [line] was written or queued for the connect drain (a
     * failed write is queued for the reconnect), false when it was dropped
     * (channel closed or given up, queue full).
     */
    @Synchronized private fun sendOrQueue(line: String): Boolean {
        val w = writer
        return when {
            w != null -> {
                val ok = writeLine(w, line)
                // writeLine re-armed the connect loop; queue the failed line so
                // the reconnect's drain sends it. RESIZE is coalesced to the last
                // wanted geometry; ADD/REMOVE keep their order, since a dropped ADD
                // would leave the engine's host listener with no guest side. A
                // channel whose writes keep failing is bounded by drainFailures.
                when {
                    ok -> true
                    line.startsWith("RESIZE ") -> {
                        pending.removeAll { it.startsWith("RESIZE ") }
                        pending.add(line)
                    }
                    pending.size >= MAX_PENDING -> {
                        Log.w(TAG, "pending queue full ($MAX_PENDING); dropping failed write: $line")
                        false
                    }
                    else -> pending.add(line)
                }
            }
            closed || gaveUp -> {
                // Channel will never connect (gave up) or is shutting down:
                // drop with a single warning instead of growing `pending`.
                if (gaveUp && !warnedUnavailable) {
                    warnedUnavailable = true
                    Log.w(TAG, "control channel unavailable; dropping commands (first: $line)")
                }
                false
            }
            // Coalesce RESIZE: only the most recent geometry matters, so replace
            // any queued RESIZE rather than appending a new one per slide event.
            line.startsWith("RESIZE ") -> {
                pending.removeAll { it.startsWith("RESIZE ") }
                pending.add(line)
                true
            }
            pending.size >= MAX_PENDING -> {
                Log.w(TAG, "pending queue full ($MAX_PENDING); dropping: $line")
                false
            }
            else -> pending.add(line)
        }
    }

    /** True if the RESIZE was written or queued; see [sendOrQueue]. */
    fun sendResize(rows: Int, cols: Int): Boolean    = sendOrQueue("RESIZE $rows $cols")
    fun addForward(vport: Int, proto: String, host: String, gport: Int) = sendOrQueue("ADD $vport $proto $host $gport")
    fun removeForward(vport: Int)                    = sendOrQueue("REMOVE $vport")

    /**
     * Deterministic guest flush before stop: tells the agent to sync(2) and waits
     * up to timeoutMs for the "SYNCED" ack. Best-effort - returns true only on a
     * SYNCED ack within the timeout; false if the channel is down, the write
     * fails, or no ack arrives in time. The caller then just proceeds to stop.
     *
     * The read runs in a separate `async` so withTimeoutOrNull can actually give
     * up on time: a blocking readLine() on this thread ignores cooperative
     * cancellation and would keep withTimeoutOrNull blocked past timeoutMs. On
     * timeout we close() the channel (idempotent, owns the pfd) so the still-
     * blocked read unblocks instead of leaking a parked IO thread.
     */
    suspend fun syncAndWait(timeoutMs: Long): Boolean {
        val pfdLocal: ParcelFileDescriptor
        synchronized(this) {
            val w = writer
            val p = pfd
            if (closed || w == null || p == null) return false
            if (!writeLine(w, "SYNC")) return false
            pfdLocal = p
        }
        // Read the ack OUTSIDE the monitor so a slow guest can't hold the lock.
        val ack = scope.async(Dispatchers.IO) {
            runCatching {
                val reader = java.io.BufferedReader(java.io.InputStreamReader(
                    java.io.FileInputStream(pfdLocal.fileDescriptor)))
                // Do NOT close `reader`: it wraps the same fd the writer/pfd own;
                // close() owns the pfd.
                var line = reader.readLine()
                while (line != null && line != "SYNCED") line = reader.readLine()
                line == "SYNCED"
            }.getOrDefault(false)
        }
        val result = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { ack.await() }
        if (result == null) {
            close()
            return false
        }
        return result
    }

    @Synchronized fun close() {
        if (closed) return
        closed = true
        runCatching { connectJob?.cancel() }
        runCatching { writer?.close() }
        runCatching { pfd?.close() }
        writer = null
        pfd = null
    }
}
