package app.operit

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * S1 Pixel Dev Box supervisor.
 *
 * Supervises one fixed dummy heartbeat child so the foreground-service,
 * boot-restart, status, and log plumbing can be proven on-device before the
 * PRoot/musegadget daemon exists. No command is accepted from intents, the
 * platform channel, or preferences: the child command is a compile-time
 * constant in this file.
 */
class DevBoxSupervisor private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "devbox-supervisor").apply { isDaemon = true }
        }
    private val logFile: File = File(appContext.filesDir, LOG_FILE_NAME)

    private var process: Process? = null
    private var generation: Long = 0L
    private var restartFuture: ScheduledFuture<*>? = null
    private var consecutiveFailures: Int = 0
    private var startedAtMillis: Long = prefs.getLong(KEY_STARTED_AT, 0L)
    private var lastExitCode: Int? = null
    private var lastError: String? = prefs.getString(KEY_LAST_ERROR, null)

    fun isDesiredRunning(): Boolean = prefs.getBoolean(KEY_DESIRED_RUNNING, false)

    /** Marks Dev Box enabled/desired and starts the child if it is not running. */
    fun start(): Map<String, Any?> {
        synchronized(lock) {
            prefs.edit()
                .putBoolean(KEY_ENABLED, true)
                .putBoolean(KEY_DESIRED_RUNNING, true)
                .apply()
            cancelPendingRestartLocked()
            startChildLocked()
        }
        return status()
    }

    /** Starts the child only when a previous explicit start persisted desire. */
    fun ensureRunningIfDesired(): Map<String, Any?> {
        synchronized(lock) {
            if (isDesiredRunning()) {
                startChildLocked()
            }
        }
        return status()
    }

    /**
     * Clears desired-running and terminates the child. This deliberately does
     * not stop OperitCoreService; the core runtime owns that lifecycle.
     */
    fun stop(): Map<String, Any?> {
        val child: Process?
        synchronized(lock) {
            prefs.edit()
                .putBoolean(KEY_ENABLED, false)
                .putBoolean(KEY_DESIRED_RUNNING, false)
                .apply()
            generation++
            cancelPendingRestartLocked()
            child = process
            process = null
        }
        terminate(child)
        appendLog("devbox supervisor stopped by user")
        return status()
    }

    /**
     * Terminates the child because the hosting service is being destroyed,
     * while preserving desired-running so a later service/boot start resumes.
     */
    fun stopChildForServiceDestroy() {
        val child: Process?
        synchronized(lock) {
            generation++
            cancelPendingRestartLocked()
            child = process
            process = null
        }
        terminate(child)
    }

    fun status(): Map<String, Any?> {
        synchronized(lock) {
            return mapOf(
                "enabled" to prefs.getBoolean(KEY_ENABLED, false),
                "desiredRunning" to isDesiredRunning(),
                "running" to (process != null),
                "restartCount" to prefs.getInt(KEY_RESTART_COUNT, 0),
                "lastExitCode" to lastExitCode,
                "lastError" to lastError,
                "startedAtMillis" to startedAtMillis,
                "logPath" to logFile.absolutePath,
            )
        }
    }

    fun logs(maxBytes: Int): String {
        val limit = maxBytes.coerceIn(1024, MAX_LOG_READ_BYTES)
        synchronized(lock) {
            if (!logFile.isFile) return ""
            val bytes = logFile.readBytes()
            val start = maxOf(0, bytes.size - limit)
            return String(bytes, start, bytes.size - start, Charsets.UTF_8)
        }
    }

    private fun startChildLocked() {
        if (process != null) return
        val myGeneration = ++generation
        try {
            val child = ProcessBuilder(CHILD_COMMAND)
                .redirectErrorStream(true)
                .directory(appContext.filesDir)
                .start()
            process = child
            startedAtMillis = System.currentTimeMillis()
            lastError = null
            prefs.edit()
                .putLong(KEY_STARTED_AT, startedAtMillis)
                .remove(KEY_LAST_ERROR)
                .apply()
            appendLogLocked("devbox child started generation=$myGeneration")
            drainOutput(child)
            watchExit(child, myGeneration)
        } catch (error: Throwable) {
            process = null
            recordErrorLocked("child start failed: ${error.message}")
            scheduleRestartLocked(myGeneration)
        }
    }

    private fun drainOutput(child: Process) {
        Thread({
            try {
                child.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line -> appendLog(line) }
                }
            } catch (error: Throwable) {
                Log.w(TAG, "Dev Box child output drain ended", error)
            }
        }, "devbox-child-output").apply { isDaemon = true }.start()
    }

    private fun watchExit(child: Process, myGeneration: Long) {
        Thread({
            val exitCode = try {
                child.waitFor()
            } catch (error: Throwable) {
                Log.w(TAG, "Dev Box child wait failed", error)
                -1
            }
            synchronized(lock) {
                if (generation != myGeneration) return@synchronized
                if (process === child) process = null
                lastExitCode = exitCode
                val uptimeMillis = System.currentTimeMillis() - startedAtMillis
                if (uptimeMillis >= STABLE_UPTIME_MILLIS) consecutiveFailures = 0
                appendLogLocked("devbox child exited code=$exitCode uptimeMs=$uptimeMillis")
                if (isDesiredRunning()) {
                    val restarts = prefs.getInt(KEY_RESTART_COUNT, 0) + 1
                    prefs.edit().putInt(KEY_RESTART_COUNT, restarts).apply()
                    scheduleRestartLocked(myGeneration)
                }
            }
        }, "devbox-child-watcher").apply { isDaemon = true }.start()
    }

    private fun scheduleRestartLocked(myGeneration: Long) {
        if (!isDesiredRunning() || restartFuture != null) return
        consecutiveFailures++
        val exponent = minOf(consecutiveFailures - 1, MAX_BACKOFF_EXPONENT)
        val delaySeconds = minOf(1L shl exponent, MAX_BACKOFF_SECONDS)
        appendLogLocked("devbox restart scheduled in ${delaySeconds}s")
        restartFuture = executor.schedule({
            synchronized(lock) {
                restartFuture = null
                if (generation == myGeneration && isDesiredRunning()) {
                    startChildLocked()
                }
            }
        }, delaySeconds, TimeUnit.SECONDS)
    }

    private fun cancelPendingRestartLocked() {
        restartFuture?.cancel(false)
        restartFuture = null
    }

    private fun terminate(child: Process?) {
        if (child == null) return
        try {
            child.destroy()
        } catch (error: Throwable) {
            Log.w(TAG, "Dev Box child destroy failed", error)
        }
        executor.schedule({
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    child.destroyForcibly()
                } else {
                    child.destroy()
                }
            } catch (error: Throwable) {
                Log.w(TAG, "Dev Box child force-destroy failed", error)
            }
        }, TERMINATE_GRACE_SECONDS, TimeUnit.SECONDS)
    }

    private fun recordErrorLocked(message: String) {
        lastError = message
        prefs.edit().putString(KEY_LAST_ERROR, message).apply()
        appendLogLocked(message)
        Log.w(TAG, message)
    }

    private fun appendLog(line: String) {
        synchronized(lock) { appendLogLocked(line) }
    }

    private fun appendLogLocked(line: String) {
        try {
            logFile.parentFile?.mkdirs()
            logFile.appendText("${System.currentTimeMillis()} $line\n", Charsets.UTF_8)
            if (logFile.length() > MAX_LOG_FILE_BYTES) {
                val bytes = logFile.readBytes()
                val keep = bytes.copyOfRange(bytes.size - TRIMMED_LOG_BYTES, bytes.size)
                logFile.writeBytes(keep)
            }
        } catch (error: Throwable) {
            Log.w(TAG, "Dev Box log append failed", error)
        }
    }

    companion object {
        private const val TAG = "DevBoxSupervisor"
        private const val PREFS_NAME = "pixel_devbox"
        private const val LOG_FILE_NAME = "devbox-supervisor.log"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_DESIRED_RUNNING = "desiredRunning"
        private const val KEY_RESTART_COUNT = "restartCount"
        private const val KEY_LAST_ERROR = "lastError"
        private const val KEY_STARTED_AT = "startedAtMillis"
        private const val MAX_LOG_FILE_BYTES = 256 * 1024
        private const val TRIMMED_LOG_BYTES = 128 * 1024
        private const val MAX_LOG_READ_BYTES = 128 * 1024
        private const val MAX_BACKOFF_SECONDS = 60L
        private const val MAX_BACKOFF_EXPONENT = 6
        private const val STABLE_UPTIME_MILLIS = 30_000L
        private const val TERMINATE_GRACE_SECONDS = 3L

        // S1 dummy child only. Later slices replace this fixed command with
        // the supervised PRoot daemon launch; never accept it from callers.
        private val CHILD_COMMAND = listOf(
            "/system/bin/sh",
            "-c",
            "while true; do echo devbox-heartbeat; sleep 5; done",
        )

        @Volatile
        private var instance: DevBoxSupervisor? = null

        fun get(context: Context): DevBoxSupervisor {
            return instance ?: synchronized(this) {
                instance ?: DevBoxSupervisor(context).also { instance = it }
            }
        }
    }
}
