/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 */
package com.excp.podroid.ui.screens.settings

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The diagnostic export filters logcat to SettingsViewModel.APP_LOG_TAGS, so a
 * tag missing from that list silently drops its lines from the export. This
 * scans the app sources for `const val TAG = "..."` and literal `Log.x("...")`
 * tags and fails when one is not in the allowlist.
 */
class AppLogTagsTest {

    private val sourceRoot: File =
        listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }

    private val constTagRe = Regex("""const val TAG\s*=\s*"([^"]+)"""")
    private val literalLogRe = Regex("""\bLog\.[a-z]+\(\s*"([^"]+)"""")

    @Test fun `every log tag in the app sources is in the export allowlist`() {
        val tags = sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                val text = file.readText()
                (constTagRe.findAll(text) + literalLogRe.findAll(text)).map { it.groupValues[1] }
            }
            .toSortedSet()
        assertTrue("found no log tags under $sourceRoot", tags.size > 10)
        val missing = tags - SettingsViewModel.APP_LOG_TAGS.toSet()
        assertTrue("tags missing from APP_LOG_TAGS: $missing", missing.isEmpty())
    }

    @Test fun `every vendored Termux log tag is in the export allowlist`() {
        val termuxTagRe = Regex("""String LOG_TAG\s*=\s*"([^"]+)"""")
        val tags = listOf("terminal-view", "terminal-emulator")
            .map { module -> listOf(File(module), File("../$module")).first { it.isDirectory } }
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "java" }.toList() }
            .flatMap { file -> termuxTagRe.findAll(file.readText()).map { it.groupValues[1] }.toList() }
            .toSortedSet()
        assertTrue("found no Termux log tags", tags.size >= 5)
        val missing = tags - SettingsViewModel.APP_LOG_TAGS.toSet()
        assertTrue("Termux tags missing from APP_LOG_TAGS: $missing", missing.isEmpty())
    }
}
