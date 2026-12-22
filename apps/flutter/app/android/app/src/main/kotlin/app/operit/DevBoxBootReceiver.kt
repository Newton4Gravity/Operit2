package app.operit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Restarts the Dev Box supervisor after boot/unlock/package replacement.
 *
 * Intentionally not directBootAware: the Dev Box rootfs and supervisor state
 * live in credential-encrypted storage, so the earliest honest restart point
 * is BOOT_COMPLETED / USER_UNLOCKED, after the user first unlocks the phone.
 */
class DevBoxBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in SUPPORTED_ACTIONS) return
        if (!DevBoxSupervisor.get(context).isDesiredRunning()) return
        try {
            OperitCoreService.startDevBox(context)
        } catch (error: Exception) {
            // Includes ForegroundServiceStartNotAllowedException on API 31+:
            // log and leave desired-running persisted for the next app/service
            // start instead of crashing the receiver.
            Log.w(TAG, "Dev Box restart after $action was not allowed", error)
        }
    }

    companion object {
        private const val TAG = "DevBoxBootReceiver"
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
        )
    }
}
