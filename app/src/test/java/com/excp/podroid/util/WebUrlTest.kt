/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 */
package com.excp.podroid.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebUrlTest {

    @Test
    fun `accepts http and https in any case`() {
        assertTrue(WebUrl.isHttpOrHttps("http://example.com"))
        assertTrue(WebUrl.isHttpOrHttps("https://example.com/path?q=1#x"))
        assertTrue(WebUrl.isHttpOrHttps("HTTPS://example.com"))
    }

    @Test
    fun `rejects other schemes`() {
        assertFalse(WebUrl.isHttpOrHttps("market://details?id=x"))
        assertFalse(WebUrl.isHttpOrHttps("tel:123"))
        assertFalse(WebUrl.isHttpOrHttps("intent://scan/#Intent;scheme=zxing;end"))
        assertFalse(WebUrl.isHttpOrHttps("file:///sdcard/x"))
        assertFalse(WebUrl.isHttpOrHttps("javascript:alert(1)"))
        assertFalse(WebUrl.isHttpOrHttps("httpx://example.com"))
    }

    @Test
    fun `rejects scheme-less and malformed input`() {
        assertFalse(WebUrl.isHttpOrHttps(""))
        assertFalse(WebUrl.isHttpOrHttps("example.com"))
        assertFalse(WebUrl.isHttpOrHttps(":http"))
        assertFalse(WebUrl.isHttpOrHttps(" https://example.com"))
        assertFalse(WebUrl.isHttpOrHttps("tel:http://example.com"))
    }
}
