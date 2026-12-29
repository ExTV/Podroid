package com.excp.podroid.engine.usb

import android.hardware.usb.UsbConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbPassthroughFilterTest {

    @Test
    fun `wifi adapter passes through`() {
        assertTrue(UsbPassthroughManager.isPassthroughCandidate(0, listOf(UsbConstants.USB_CLASS_VENDOR_SPEC)))
    }

    @Test
    fun `mass storage passes through`() {
        assertTrue(UsbPassthroughManager.isPassthroughCandidate(0, listOf(UsbConstants.USB_CLASS_MASS_STORAGE)))
    }

    @Test
    fun `keyboard stays with Android`() {
        assertFalse(UsbPassthroughManager.isPassthroughCandidate(0, listOf(UsbConstants.USB_CLASS_HID)))
    }

    @Test
    fun `composite device with any HID interface stays with Android`() {
        // A dock exposing keyboard + trackpad alongside audio: passing it through
        // would take the dock's input away from Android.
        assertFalse(
            UsbPassthroughManager.isPassthroughCandidate(
                0,
                listOf(UsbConstants.USB_CLASS_AUDIO, UsbConstants.USB_CLASS_HID, UsbConstants.USB_CLASS_AUDIO),
            )
        )
    }

    @Test
    fun `device-level HID class stays with Android`() {
        assertFalse(UsbPassthroughManager.isPassthroughCandidate(UsbConstants.USB_CLASS_HID, emptyList()))
    }

    @Test
    fun `development board with a serial port passes through despite its HID interface`() {
        // CircuitPython's default set: serial (CDC), storage, HID.
        val classes = listOf(
            UsbConstants.USB_CLASS_COMM, UsbConstants.USB_CLASS_CDC_DATA,
            UsbConstants.USB_CLASS_MASS_STORAGE, UsbConstants.USB_CLASS_HID,
        )
        assertTrue(UsbPassthroughManager.isPassthroughCandidate(0, classes, hasSerialPort = true))
        // The communications class alone may be a dock's network port.
        assertFalse(UsbPassthroughManager.isPassthroughCandidate(0, classes, hasSerialPort = false))
    }

    @Test
    fun `passthrough needs qemu or uml, or avf on an Android that supports it`() {
        for (api in listOf(true, false)) {
            assertTrue(UsbPassthroughManager.backendSupportsPassthrough("qemu", api))
            assertTrue(UsbPassthroughManager.backendSupportsPassthrough("uml", api))
            assertEquals(api, UsbPassthroughManager.backendSupportsPassthrough("avf", api))
        }
    }
}
