package org.yapyap

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import org.yapyap.gui.session.runGuarded

/** Whether the system leaves this app out of its battery optimization. */
fun batteryExempt(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

/**
 * Asks for the exemption from battery optimization; shows the system's list where a phone has no such request, and fails
 * where it has neither. The request is fine outside Google Play, where this app is not distributed.
 */
@SuppressLint("BatteryLife")
fun askBatteryExemption(context: Context): Result<Unit> {
    val app = Uri.parse("package:${context.packageName}")
    return runGuarded { context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app)) }
        .recoverCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
}
