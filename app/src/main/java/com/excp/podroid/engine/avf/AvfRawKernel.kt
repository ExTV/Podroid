/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 *
 * The raw kernel image AVF boots, shared by AvfEngine and the AVF smoke test.
 */
package com.excp.podroid.engine.avf

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.zip.GZIPInputStream

internal object AvfRawKernel {
    /** A temp file this old belongs to a decompression that died with its process. */
    private const val STALE_TEMP_MS = 10 * 60 * 1000L

    /**
     * crosvm requires the raw ARM64 Image (magic `ARM\x64` at offset 0x38), not
     * the gzip-compressed `vmlinuz` that QEMU happily auto-decompresses. Gunzips
     * on demand to a sibling `.raw` file and returns that, or returns [source]
     * untouched when it is not gzip.
     *
     * The cached `.raw` is reused only when it is newer than [source] AND its
     * length matches the size recorded in the gzip trailer, so a truncated file
     * left by an older build is redone. Decompression goes to a per-call temp
     * file that is renamed over `.raw` only once complete: a process killed
     * mid-way never leaves a short `.raw`, and two concurrent callers (a boot and
     * the Settings smoke test) each publish a whole file.
     */
    fun ensure(source: File): File {
        val magic = ByteArray(2)
        val n = source.inputStream().use { it.read(magic) }
        if (n < 2 || magic[0] != 0x1f.toByte() || magic[1] != 0x8b.toByte()) return source

        val dir = source.parentFile
        val raw = File(dir, "${source.name}.raw")
        if (raw.exists() && raw.lastModified() >= source.lastModified() &&
            (raw.length() and 0xFFFFFFFFL) == gzipTrailerSize(source)
        ) {
            return raw
        }

        val tempPrefix = "${raw.name}."
        val now = System.currentTimeMillis()
        dir?.listFiles { f -> f.name.startsWith(tempPrefix) && f.name.endsWith(".tmp") }
            ?.filter { now - it.lastModified() > STALE_TEMP_MS }
            ?.forEach { it.delete() }

        val tmp = File.createTempFile(tempPrefix, ".tmp", dir)
        try {
            GZIPInputStream(source.inputStream().buffered()).use { gz ->
                tmp.outputStream().buffered().use { out -> gz.copyTo(out) }
            }
            tmp.setLastModified(System.currentTimeMillis())
            if (!tmp.renameTo(raw)) throw IOException("could not rename ${tmp.name} to ${raw.name}")
        } finally {
            // No-op after a successful rename; removes the partial file otherwise.
            tmp.delete()
        }
        return raw
    }

    /** ISIZE from the gzip trailer: the uncompressed length modulo 2^32. */
    private fun gzipTrailerSize(gz: File): Long = RandomAccessFile(gz, "r").use { f ->
        if (f.length() < 4) return@use -1L
        f.seek(f.length() - 4)
        val b = ByteArray(4)
        f.readFully(b)
        (b[0].toLong() and 0xFF) or
            ((b[1].toLong() and 0xFF) shl 8) or
            ((b[2].toLong() and 0xFF) shl 16) or
            ((b[3].toLong() and 0xFF) shl 24)
    }
}
