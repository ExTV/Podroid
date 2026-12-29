/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 */
package com.excp.podroid.ui.screens.terminal

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException

/**
 * Home of the user's imported terminal fonts and themes: private app storage.
 *
 * They used to live in getExternalFilesDir, which is on the internal storage the
 * VM can be given write access to (SharedStorage), and a guest must not be able
 * to replace files this app parses. [root] moves them once. PodroidApplication
 * calls it before any VM can start, so nothing a guest wrote is ever imported.
 */
internal object TerminalAppearanceFiles {
    private const val TAG = "TerminalAppearance"
    private const val DIR = "terminal-appearance"
    private val SUBDIRS = listOf("fonts", "colors")

    /**
     * True once nothing is read from the old location any more. Until then all
     * internal storage must not be shared with a guest: [migrate] may still
     * serve, and later import, files from there.
     */
    fun isMoved(context: Context): Boolean = File(context.filesDir, DIR).isDirectory

    @Synchronized
    fun root(context: Context): File =
        migrate(context.getExternalFilesDir(null), File(context.filesDir, DIR)) { msg, e -> Log.w(TAG, msg, e) }

    /**
     * Returns [target] with "fonts" and "colors" in it, first copying them from
     * [legacy] if [target] does not exist yet. The copy is built next to [target]
     * and renamed, so an existing [target] always means the move is complete and
     * [legacy] is never read again. If the copy fails, returns [legacy] so the
     * imports stay usable, and the next call tries again; [isMoved] keeps guests
     * away from [legacy] meanwhile.
     */
    fun migrate(legacy: File?, target: File, onError: (String, Throwable) -> Unit): File {
        if (target.isDirectory) return target
        val tmp = File(target.path + ".tmp")
        return try {
            if (tmp.exists() && !tmp.deleteRecursively()) throw IOException("cannot clear $tmp")
            for (sub in SUBDIRS) {
                val to = File(tmp, sub)
                if (!to.mkdirs()) throw IOException("cannot create $to")
                val from = legacy?.let { File(it, sub) } ?: continue
                if (!from.isDirectory) continue
                val files = from.listFiles() ?: throw IOException("cannot list $from")
                files.filter { it.isFile }.forEach { it.copyTo(File(to, it.name)) }
            }
            if (!tmp.renameTo(target)) throw IOException("cannot rename $tmp")
            for (sub in SUBDIRS) legacy?.let { File(it, sub).deleteRecursively() }
            target
        } catch (e: IOException) {
            onError("moving imported fonts and themes failed, will retry", e)
            tmp.deleteRecursively()
            legacy ?: target
        }
    }
}
