/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 */
package com.excp.podroid.util

/**
 * The one scheme allowlist for URLs the guest (or text it prints) can make
 * Android open through an implicit ACTION_VIEW: only http and https, so a
 * guest-chosen link can never fire another app's deep link (market:, tel:,
 * intent:, ...).
 */
object WebUrl {
    /**
     * True when [url]'s scheme is http or https, case-insensitively. The scheme
     * is everything before the first ':', the same split android.net.Uri.parse
     * makes, so this agrees with the Uri the intent is built from.
     */
    fun isHttpOrHttps(url: String): Boolean {
        val colon = url.indexOf(':')
        if (colon <= 0) return false
        val scheme = url.substring(0, colon).lowercase()
        return scheme == "http" || scheme == "https"
    }
}
