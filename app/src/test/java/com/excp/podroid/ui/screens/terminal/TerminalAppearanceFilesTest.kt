/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 */
package com.excp.podroid.ui.screens.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TerminalAppearanceFilesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val errors = mutableListOf<String>()
    private fun migrate(legacy: File?, target: File) =
        TerminalAppearanceFiles.migrate(legacy, target) { msg, _ -> errors += msg }

    private fun put(root: File, path: String, text: String) =
        File(root, path).apply { parentFile!!.mkdirs(); writeText(text) }

    @Test
    fun `existing imports move over with their names and content`() {
        val legacy = tmp.newFolder("ext")
        put(legacy, "fonts/My-Font.ttf", "font")
        put(legacy, "colors/dracula.properties", "background=#000")
        val target = File(tmp.root, "new")

        assertEquals(target, migrate(legacy, target))
        assertEquals("font", File(target, "fonts/My-Font.ttf").readText())
        assertEquals("background=#000", File(target, "colors/dracula.properties").readText())
        assertFalse(File(legacy, "fonts").exists())
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `files that appear in the old place later are never picked up`() {
        val legacy = tmp.newFolder("ext")
        val target = File(tmp.root, "new")
        migrate(legacy, target)
        put(legacy, "fonts/planted.ttf", "evil")

        assertEquals(target, migrate(legacy, target))
        assertFalse(File(target, "fonts/planted.ttf").exists())
    }

    @Test
    fun `an interrupted move starts over`() {
        val legacy = tmp.newFolder("ext")
        put(legacy, "fonts/a.ttf", "whole")
        val target = File(tmp.root, "new")
        put(File(target.path + ".tmp"), "fonts/a.ttf", "wh")

        migrate(legacy, target)
        assertEquals("whole", File(target, "fonts/a.ttf").readText())
    }

    @Test
    fun `a fresh install or missing external storage gets empty folders`() {
        val target = File(tmp.root, "new")
        assertEquals(target, migrate(null, target))
        assertTrue(File(target, "fonts").isDirectory && File(target, "colors").isDirectory)
    }

    @Test
    fun `a failed move keeps the imports where they were`() {
        val legacy = tmp.newFolder("ext")
        put(legacy, "fonts/a.ttf", "whole")
        // The parent is a file, so nothing can be created there.
        val target = File(tmp.newFile("blocked"), "new")

        assertEquals(legacy, migrate(legacy, target))
        assertEquals("whole", File(legacy, "fonts/a.ttf").readText())
        assertEquals(1, errors.size)
    }
}
