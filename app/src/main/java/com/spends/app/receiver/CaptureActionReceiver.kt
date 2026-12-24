package com.spends.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import com.spends.app.data.capture.SmsCaptureRepository
import com.spends.app.data.demo.DemoMode
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Handles the silent actions of a capture prompt notification (REVIEW_PROMPT mode):
 *  - [ACTION_ADD]    persists the parsed transaction (re-parses the carried SMS) without opening the app.
 *  - [ACTION_IGNORE] dismisses it and remembers the choice, so the same alert never comes back.
 *  - [ACTION_ALWAYS_IGNORE] also stops all later prompts for that shop.
 * (The "Edit" action launches MainActivity directly via a getActivity PendingIntent, so it isn't here.)
 */
class CaptureActionReceiver : BroadcastReceiver() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface CaptureActionEntryPoint {
        fun captureRepository(): SmsCaptureRepository
    }

    override fun onReceive(context: Context, intent: Intent) {
        val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, 0)
        NotificationManagerCompat.from(context).cancel(notifId)

        // A prompt posted BEFORE demo mode was switched on stays in the tray — switching doesn't clear the
        // shade. Tapping Add now would write a REAL transaction into the demo sandbox, where it is mixed in
        // with fabricated data and then destroyed by the next reset. The notification is already cancelled
        // above, so the alert can still be recovered by a scan once demo mode is off.
        if (DemoMode.isEnabled(context)) return

        val sender = intent.getStringExtra(EXTRA_SENDER)
        val body = intent.getStringExtra(EXTRA_BODY)
        val receivedAt = intent.getLongExtra(EXTRA_RECEIVED_AT, System.currentTimeMillis())
        if (body == null) return

        val capture = EntryPointAccessors
            .fromApplication(context.applicationContext, CaptureActionEntryPoint::class.java)
            .captureRepository()

        when (intent.action) {
            // This alert never returns, and after enough ignores of one shop Spends stops asking about that
            // shop and quietly queues its payments for review instead (#7).
            ACTION_IGNORE -> launchAsync { capture.recordIgnore(sender, body, receivedAt) }
            ACTION_ALWAYS_IGNORE -> launchAsync { capture.recordIgnore(sender, body, receivedAt, always = true) }
            ACTION_ADD -> launchAsync { capture.captureReturningId(sender, body, receivedAt) }
        }
    }

    private fun BroadcastReceiver.launchAsync(block: suspend () -> Unit) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                runCatching { block() }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_ADD = "com.spends.app.capture.ADD"
        const val ACTION_IGNORE = "com.spends.app.capture.IGNORE"
        const val ACTION_ALWAYS_IGNORE = "com.spends.app.capture.ALWAYS_IGNORE"
        const val EXTRA_SENDER = "sender"
        const val EXTRA_BODY = "body"
        const val EXTRA_RECEIVED_AT = "received_at"
        const val EXTRA_NOTIF_ID = "notif_id"

        /** Watched-app package for a notification-listener capture (Phase 4); null for SMS. */
        const val EXTRA_SOURCE_APP = "source_app"
    }
}
