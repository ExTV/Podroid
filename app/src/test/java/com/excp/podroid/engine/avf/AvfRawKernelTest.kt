package com.excp.podroid.engine.avf

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.GZIPOutputStream

class AvfRawKernelTest {
    @get:Rule val tmp = TemporaryFolder()

    private val image = ByteArray(200_000) { (it * 31).toByte() }

    private fun gzipped(name: String = "vmlinuz-virt"): File {
        val f = tmp.newFile(name)
        GZIPOutputStream(f.outputStream()).use { it.write(image) }
        f.setLastModified(System.currentTimeMillis() - 60_000)
        return f
    }

    @Test
    fun `decompresses to the sibling raw file and leaves no temp behind`() {
        val src = gzipped()
        val raw = AvfRawKernel.ensure(src)
        assertEquals(File(tmp.root, "vmlinuz-virt.raw"), raw)
        assertArrayEquals(image, raw.readBytes())
        assertEquals(listOf("vmlinuz-virt", "vmlinuz-virt.raw"), tmp.root.list()!!.sorted())
    }

    @Test
    fun `a truncated raw with a fresh mtime is redone, not reused`() {
        val src = gzipped()
        val raw = File(tmp.root, "vmlinuz-virt.raw")
        raw.writeBytes(image.copyOf(1000)) // what a kill mid-decompress used to leave
        raw.setLastModified(System.currentTimeMillis())
        AvfRawKernel.ensure(src)
        assertArrayEquals(image, raw.readBytes())
    }

    @Test
    fun `a complete fresh raw is reused as is`() {
        val src = gzipped()
        val raw = AvfRawKernel.ensure(src)
        val stamp = raw.lastModified()
        assertEquals(raw, AvfRawKernel.ensure(src))
        assertEquals(stamp, raw.lastModified())
    }

    @Test
    fun `a stale temp from a dead decompression is swept`() {
        val src = gzipped()
        val stale = File(tmp.root, "vmlinuz-virt.raw.123.tmp")
        stale.writeBytes(ByteArray(10))
        stale.setLastModified(System.currentTimeMillis() - 3_600_000)
        AvfRawKernel.ensure(src)
        assertFalse(stale.exists())
    }

    @Test
    fun `a non-gzip kernel is returned untouched`() {
        val src = tmp.newFile("Image")
        src.writeBytes(image)
        assertEquals(src, AvfRawKernel.ensure(src))
        assertFalse(File(tmp.root, "Image.raw").exists())
    }
}
