/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 */
package com.excp.podroid.engine

import android.os.Environment
import java.io.File

/**
 * What the storage share exposes to the guest, for every backend. There is one
 * share per VM: the Downloads folder at /mnt/downloads, or, with
 * [VmConfig.shareAllStorage], all internal storage at /mnt/sdcard. In the second
 * case the guest bind-mounts its Download folder at /mnt/downloads too, so
 * backups and user scripts keep their path.
 */
object SharedStorage {
    /** Tells the guest the share is all internal storage. */
    const val ALL_STORAGE_FLAG = "podroid.share=storage"

    fun hostDir(config: VmConfig): File =
        if (config.shareAllStorage) Environment.getExternalStorageDirectory()
        else Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

    /** The guest cmdline token for [config], or null when the default (Downloads or nothing) applies. */
    fun cmdlineFlag(config: VmConfig): String? =
        ALL_STORAGE_FLAG.takeIf { config.storageAccessEnabled && config.shareAllStorage }
}
