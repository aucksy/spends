package com.spends.app.ui.capture

import android.Manifest
import android.provider.Settings
import android.net.Uri
import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Telephony
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.NotificationsNone
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.spends.app.core.CrashLog
import com.spends.app.data.capture.LastAlertLog
import com.spends.app.data.capture.SmsSeen
import com.spends.app.data.capture.NotificationCaptureApps
import com.spends.app.service.NotificationListenerControl

@Composable
fun CaptureSection(
    onOpenReview: () -> Unit,
    onOpenSilencedAlerts: () -> Unit,
    viewModel: CaptureViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showScan by remember { mutableStateOf(false) }
    var showDelete by remember { mutableStateOf(false) }
    var showSmsBlocked by remember { mutableStateOf(false) }
    var showAccessExplainer by remember { mutableStateOf(false) }
    // Survives the trip out to Android's notification-access screen (our activity may be recreated).
    var awaitingAccess by rememberSaveable { mutableStateOf(false) }
    var resumeTick by remember { mutableIntStateOf(0) } // bumps on every resume: re-reads the last-alert lines

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* if denied, live prompts just won't show */ }

    fun requestNotifIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val granted = result[Manifest.permission.READ_SMS] == true && result[Manifest.permission.RECEIVE_SMS] == true
        if (granted) {
            viewModel.enableWithGrant()
            requestNotifIfNeeded()
        } else {
            viewModel.permissionDenied()
            // After two refusals Android stops showing its own question, so the switch looked dead.
            showSmsBlocked = true
        }
    }

    fun hasSmsPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
            Icon(Icons.Filled.Sms, contentDescription = null)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("Detect from bank SMS", style = MaterialTheme.typography.bodyLarge)
                Text(
                    "Never added automatically — you review and confirm each one. New texts ask you; " +
                        "use \"Scan past SMS\" for older ones. Parsed locally, nothing is uploaded.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.working) {
                CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
            } else {
                Switch(
                    checked = state.enabled,
                    onCheckedChange = { turnOn ->
                        if (turnOn) {
                            if (hasSmsPermission()) {
                                viewModel.enableWithGrant(); requestNotifIfNeeded()
                            } else {
                                permissionLauncher.launch(arrayOf(Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS))
                            }
                        } else {
                            viewModel.disable()
                        }
                    },
                )
            }
        }

        if (state.enabled) {
            // What happened to the last bank text, and when Android last handed Spends ANY text. Re-read on
            // every return to this screen: the receiver and the catch-up sweep write them in the background.
            val lastSms = remember(resumeTick) { LastAlertLog.read(context, LastAlertLog.SMS_KEY) }
            val lastDelivered = remember(resumeTick) { SmsSeen.lastDeliveredAt(context) }
            if (lastSms != null) {
                Text(
                    LastAlertLog.describe(lastSms, label = "Last bank SMS"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (lastDelivered > 0L) {
                Text(
                    LastAlertLog.deliveredLine(lastDelivered),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider(Modifier.padding(vertical = 6.dp))

            Row(
                modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenReview).padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Review queue", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        if (state.pendingCount > 0) "${state.pendingCount} waiting for you to confirm" else "Nothing waiting",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            OutlinedButton(onClick = { showScan = true }, enabled = !state.working, modifier = Modifier.fillMaxWidth()) {
                Text("Scan past SMS")
            }

            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Hide bulk-scanned in timeline", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Keeps transactions from a past-SMS scan out of the timeline list (still counted in totals). " +
                            "Live notification adds always stay.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = state.hideCaptured, onCheckedChange = viewModel::setHideCaptured)
            }

            // A proper (outlined) button, greyed only when there's genuinely nothing to delete — neither a
            // review-queue item NOR an already-added scanned transaction (#7). Gating on the queue alone
            // would hide the "delete added" path once the queue drains.
            OutlinedButton(
                onClick = { showDelete = true },
                enabled = !state.working && (state.pendingCount > 0 || state.capturedCount > 0),
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Icon(Icons.Filled.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Delete scanned SMS data")
            }
        }

        // ---- Notification capture (Phase 4): the RCS-gap closer ----
        HorizontalDivider(Modifier.padding(vertical = 10.dp))

        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
            Icon(Icons.Filled.NotificationsNone, contentDescription = null)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("Detect from app notifications", style = MaterialTheme.typography.bodyLarge)
                Text(
                    "Catches bank alerts that arrive as chat messages (RCS) instead of SMS — read from " +
                        "the apps you tick below. Same rule: nothing is added until you confirm it. " +
                        "Parsed locally, nothing is uploaded.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = state.notificationEnabled,
                onCheckedChange = { turnOn ->
                    if (turnOn) {
                        if (hasNotificationAccess(context)) {
                            viewModel.enableNotificationCapture()
                            requestListenerRebind(context)
                            requestNotifIfNeeded()
                        } else {
                            showAccessExplainer = true
                        }
                    } else {
                        viewModel.disableNotificationCapture()
                    }
                },
            )
        }

        if (state.notificationEnabled) {
            Text(
                "Apps to watch",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
            )
            val candidates = remember {
                val sms = runCatching { Telephony.Sms.getDefaultSmsPackage(context) }.getOrNull()
                val label = sms?.let { p ->
                    runCatching {
                        val pm = context.packageManager
                        pm.getApplicationLabel(pm.getApplicationInfo(p, 0)).toString()
                    }.getOrNull()
                }
                NotificationCaptureApps.candidatesFor(sms, label)
            }
            candidates.forEach { app ->
                val installed = remember(app.packageName) { isAppInstalled(context, app.packageName) }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(app.displayName, style = MaterialTheme.typography.bodyLarge)
                        if (!installed) {
                            Text(
                                "Not installed on this phone",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            // Re-read on every return to this screen: the listener writes it in the background.
                            val last = remember(app.packageName, resumeTick) { LastAlertLog.read(context, app.packageName) }
                            if (last != null) {
                                Text(
                                    LastAlertLog.describe(last),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Checkbox(
                        checked = app.packageName in state.notificationApps,
                        enabled = installed,
                        onCheckedChange = { on -> viewModel.toggleNotificationApp(app.packageName, on) },
                    )
                }
            }
            Text(
                "Unlike SMS, Android keeps no notification history — detection works from the moment " +
                    "it's on (plus whatever was still in your notification shade).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
            )
        }

        // ---- Silenced alerts (#7 follow-up): the undo for learn-from-ignore ----
        // Always shown, never hidden behind "there is something to see". The defect this row exists to
        // close is precisely that the suppression was INVISIBLE: a row that appears only once something
        // is silenced cannot be found by anyone wondering whether something is silenced.
        HorizontalDivider(Modifier.padding(vertical = 10.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpenSilencedAlerts)
                .padding(vertical = 12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Silenced alerts", style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (state.silencedCount > 0) {
                        "${state.silencedCount} alert${if (state.silencedCount == 1) "" else "s"} " +
                            "Spends has stopped asking about — tap to switch them back on"
                    } else {
                        "Nothing silenced. Ignore a shop twice, or tap \"Always ignore\", and Spends stops " +
                            "asking about it. You can undo that here."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        HorizontalDivider(Modifier.padding(vertical = 10.dp))
        // ---- Last crash ----
        // Only appears when there is something to report, and the owner can dismiss it for good.
        var lastCrash by remember { mutableStateOf(CrashLog.read(context)) }
        lastCrash?.let { crash ->
            Spacer(Modifier.height(12.dp))
            Text("Spends closed unexpectedly", style = MaterialTheme.typography.bodyLarge)
            Text(
                "It left a technical note behind. To help us fix it, tap \"Copy crash report\" and email it to simpleapps108@gmail.com. " +
                    "It holds no transactions, no amounts and no message text, only the names of the " +
                    "code that failed, your Android version and your phone model.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                crash.lineSequence().take(7).joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = { clipboard.setText(AnnotatedString(crash)) },
                    modifier = Modifier.weight(1f),
                ) { Text("Copy crash report") }
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = {
                    CrashLog.clear(context)
                    lastCrash = null
                }) { Text("Dismiss") }
            }
            Spacer(Modifier.height(12.dp))
            HorizontalDivider()
        }

        state.message?.let { msg ->
            Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(bottom = 4.dp))
        }
    }

    if (showSmsBlocked) {
        AlertDialog(
            onDismissRequest = { showSmsBlocked = false },
            title = { Text("Spends can't read your bank SMS yet") },
            text = {
                Text(
                    "To turn this on, open settings, tap Permissions, then SMS, and choose Allow. " +
                        "You can also keep adding entries by hand.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showSmsBlocked = false
                    runCatching {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                        )
                    }
                }) { Text("Open settings") }
            },
            dismissButton = { TextButton(onClick = { showSmsBlocked = false }) { Text("Not now") } },
        )
    }

    if (showAccessExplainer) {
        AlertDialog(
            onDismissRequest = { showAccessExplainer = false },
            title = { Text("Allow notification access") },
            text = {
                Text(
                    "To see bank alerts inside Google Messages or Truecaller, Android asks you to grant " +
                        "Spends \"Notification access\" once. On the next screen, find Spends and switch " +
                        "it on, then come back — everything is read on your phone only, and nothing is " +
                        "ever added without your confirmation.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showAccessExplainer = false
                    awaitingAccess = true
                    openNotificationAccessSettings(context)
                }) { Text("Open settings") }
            },
            dismissButton = { TextButton(onClick = { showAccessExplainer = false }) { Text("Cancel") } },
        )
    }

    // Coming back from the access screen: if the grant happened, flip the switch on for real.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
            if (event == Lifecycle.Event.ON_RESUME && awaitingAccess) {
                if (hasNotificationAccess(context)) {
                    awaitingAccess = false
                    viewModel.enableNotificationCapture()
                    requestListenerRebind(context)
                    requestNotifIfNeeded()
                } else {
                    awaitingAccess = false
                    viewModel.notificationAccessMissing()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (showScan) {
        AlertDialog(
            onDismissRequest = { showScan = false },
            title = { Text("Scan past SMS") },
            text = {
                Column {
                    Text(
                        "Everything found is queued in the review list — nothing is added automatically, " +
                            "and you'll need to confirm each one. Choose how far back to look:",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    ScanOption("This month") { viewModel.scanLastMonths(1); showScan = false }
                    ScanOption("Last 3 months") { viewModel.scanLastMonths(3); showScan = false }
                    ScanOption("Last 6 months") { viewModel.scanLastMonths(6); showScan = false }
                    ScanOption("Last 12 months") { viewModel.scanLastMonths(12); showScan = false }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showScan = false }) { Text("Cancel") } },
        )
    }

    if (showDelete) {
        AlertDialog(
            onDismissRequest = { showDelete = false },
            title = { Text("Delete scanned SMS data") },
            text = {
                Column {
                    Text(
                        "Choose what to clear. Live notification adds and your manual entries are always kept. " +
                            "This can't be undone.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    DeleteOption(
                        title = "Clear review queue only",
                        subtitle = if (state.pendingCount > 0) {
                            "${state.pendingCount} waiting — removes them from review without adding"
                        } else {
                            "Nothing waiting to review"
                        },
                        enabled = state.pendingCount > 0,
                    ) { showDelete = false; viewModel.clearReviewQueue() }
                    DeleteOption(
                        title = "Clear queue + delete added",
                        subtitle = if (state.capturedCount > 0) {
                            "Also deletes ${state.capturedCount} scan-added transaction${if (state.capturedCount == 1) "" else "s"} from the timeline"
                        } else {
                            "Also deletes transactions already added to the timeline from past-SMS scans"
                        },
                        enabled = state.pendingCount > 0 || state.capturedCount > 0,
                    ) { showDelete = false; viewModel.clearQueueAndDeleteAdded() }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showDelete = false }) { Text("Cancel") } },
        )
    }
}

// The access check, the settings deep-link and the rebind nudge all live in NotificationListenerControl
// (permanent home) — this screen used to carry its own copies, which would have drifted.
private fun hasNotificationAccess(context: Context): Boolean =
    NotificationListenerControl.hasAccess(context)

private fun isAppInstalled(context: Context, packageName: String): Boolean =
    runCatching { context.packageManager.getApplicationInfo(packageName, 0) }.isSuccess

private fun openNotificationAccessSettings(context: Context) =
    NotificationListenerControl.openAccessSettings(context)

private fun requestListenerRebind(context: Context) {
    NotificationListenerControl.requestRebind(context)
}

@Composable
private fun DeleteOption(title: String, subtitle: String, enabled: Boolean = true, onClick: () -> Unit) {
    val titleColor = if (enabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    Row(
        modifier = Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = titleColor)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = titleColor)
    }
}

@Composable
private fun ScanOption(label: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
