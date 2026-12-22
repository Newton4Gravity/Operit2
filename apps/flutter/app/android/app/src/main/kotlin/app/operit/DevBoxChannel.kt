package app.operit

import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/**
 * Dev Box methods on the existing operit/runtime channel.
 *
 * Kept as its own handler, routed by RuntimeMethodChannelRouter, so S1 does
 * not need to modify the large AndroidPlatformChannel. The surface is fixed:
 * start/stop/status/logs only, with no caller-supplied command.
 */
class DevBoxChannel(private val activity: MainActivity) {

    fun handle(call: MethodCall, result: MethodChannel.Result): Boolean {
        return try {
            when (call.method) {
                "devBoxStart" -> {
                    OperitCoreService.startDevBox(activity.applicationContext)
                    result.success(DevBoxSupervisor.get(activity).start())
                    true
                }
                "devBoxStop" -> {
                    // Stop only the supervised child; OperitCoreService and
                    // the core runtime keep running.
                    result.success(DevBoxSupervisor.get(activity).stop())
                    true
                }
                "devBoxStatus" -> {
                    result.success(DevBoxSupervisor.get(activity).status())
                    true
                }
                "devBoxLogs" -> {
                    val maxBytes = when (val raw = call.argument<Any>("maxBytes")) {
                        is Int -> raw
                        is Long -> raw.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                        else -> DEFAULT_LOG_BYTES
                    }
                    result.success(DevBoxSupervisor.get(activity).logs(maxBytes))
                    true
                }
                else -> false
            }
        } catch (error: Throwable) {
            result.error("DEVBOX_ERROR", error.message, null)
            true
        }
    }

    companion object {
        private const val DEFAULT_LOG_BYTES = 16 * 1024
    }
}
