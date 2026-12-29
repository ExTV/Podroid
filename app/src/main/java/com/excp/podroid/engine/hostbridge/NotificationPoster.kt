/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 *
 * Seam between the host-bridge dispatcher and Android's NotificationManager,
 * so the dispatcher can be unit-tested with a fake.
 */
package com.excp.podroid.engine.hostbridge

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.excp.podroid.MainActivity
import com.excp.podroid.R
import com.excp.podroid.data.repository.LanguageManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

interface NotificationPoster {
    /** True when the app may post notifications (Android 13+ runtime grant). */
    fun notificationsPermitted(): Boolean

    /**
     * Post (or, when [id] is non-null and matches an earlier call, replace) a
     * notification. Returns the guest-facing id used: passing it back as [id]
     * replaces this notification, auto-assigned ids included.
     * @param priority one of HostProtocol.PRIO_* ; callers pass a validated value.
     */
    fun post(title: String?, body: String, priority: String, id: Int?): Int
}

@Singleton
class AndroidNotificationPoster @Inject constructor(
    @ApplicationContext private val context: Context,
) : NotificationPoster {

    companion object {
        private const val CHANNEL_ID = "podroid_guest"
        // Guest notification ids live well above PodroidService.NOTIFICATION_ID (1001)
        // so a guest --id can never replace the foreground-service notification.
        private const val ID_BASE = 0x7000_0000
        private const val ID_SPAN = 0x0000_FFFF
        // Guest ids: 0..ID_SPAN for explicit --id values, AUTO_BASE.. for
        // auto-assigned ones; the Android id is always ID_BASE + guest id.
        private const val AUTO_BASE = ID_SPAN + 1
        private const val GUEST_ID_MASK = AUTO_BASE + ID_SPAN

        /** Guest id for an explicit [id], or for the [autoSeq]-th auto-assigned one when [id] is null. */
        internal fun guestId(id: Int?, autoSeq: Int): Int =
            if (id != null) id and GUEST_ID_MASK else AUTO_BASE + (autoSeq and ID_SPAN)

        /** The Android notification id for a [guestId]. */
        internal fun androidId(guestId: Int): Int = ID_BASE + guestId
    }

    private val autoId = AtomicInteger(0)

    init {
        ensureChannel()
    }

    /**
     * (Re)creates the channel with names in the app's chosen language; the
     * application context ignores it. Creating an existing channel only updates
     * its name and description, so a later language change is picked up on the
     * next post.
     */
    private fun ensureChannel() {
        val localized = LanguageManager.wrapContextForLocale(context, LanguageManager.getSavedLanguage(context))
        val channel = NotificationChannel(
            CHANNEL_ID, localized.getString(R.string.guest_notification_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply { description = localized.getString(R.string.guest_notification_channel_description) }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun notificationsPermitted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    override fun post(title: String?, body: String, priority: String, id: Int?): Int {
        ensureChannel()
        val guestId = guestId(id, if (id == null) autoId.incrementAndGet() else 0)
        val notifId = androidId(guestId)
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val prio = when (priority) {
            HostProtocol.PRIO_HIGH -> NotificationCompat.PRIORITY_HIGH
            HostProtocol.PRIO_LOW -> NotificationCompat.PRIORITY_LOW
            else -> NotificationCompat.PRIORITY_DEFAULT
        }
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(title ?: "Podroid")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(R.drawable.ic_vm_notification)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setPriority(prio)
            .build()
        NotificationManagerCompat.from(context).notify(notifId, n)
        return guestId
    }
}
