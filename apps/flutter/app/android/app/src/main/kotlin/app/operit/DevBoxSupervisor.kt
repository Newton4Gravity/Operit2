package app.operit

import android.content.Context
import android.content.SharedPreferences
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * S2 Pixel Dev Box supervisor.
 *
 * Supervises the musegadget daemon inside the downloaded Ubuntu PRoot
 * rootfs. The PRoot launch mirrors the Rust builder
 * (hosts/android/src/runtime_common.rs::buildAndroidProotCommandWithRootfs)
 * exactly — same argv order, binds, and env — because the launch spec is
 * plain data and a daemon needs pipes, not the PTY/JNI path. No command is
 * accepted from intents, the platform channel, or preferences: the guest
 * command is a fixed bootstrap script written by this file, which installs
 * musegadget on first run and then execs `musegadget run --run-as root`.
 *
 * Pairing state (identity.json / pairing.json / sdk_token) lives in
 * app-private storage under filesDir/devbox-state, which is visible inside
 * the guest at the same absolute path via the internal-root bind. State is
 * imported through the settings panel (pair-elsewhere); contents are never
 * logged.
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
    private val stateDir: File = File(appContext.filesDir, STATE_DIR_NAME)

    private var process: Process? = null
    private var spawnPending: Boolean = false
    private var generation: Long = 0L
    private var restartFuture: ScheduledFuture<*>? = null
    private var consecutiveFailures: Int = 0
    private var startedAtMillis: Long = prefs.getLong(KEY_STARTED_AT, 0L)
    private var lastExitCode: Int? = null
    private var lastError: String? = prefs.getString(KEY_LAST_ERROR, null)
    private var rootfsPath: String? = prefs.getString(KEY_ROOTFS_PATH, null)
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var restartDeferredForBootstrap: Boolean = false

    fun isDesiredRunning(): Boolean = prefs.getBoolean(KEY_DESIRED_RUNNING, false)

    /** Marks Dev Box enabled/desired and starts the child if it is not running. */
    fun start(): Map<String, Any?> {
        synchronized(lock) {
            prefs.edit()
                .putBoolean(KEY_ENABLED, true)
                .putBoolean(KEY_DESIRED_RUNNING, true)
                .apply()
            cancelPendingRestartLocked()
            acquireWifiLockLocked()
            acquireWakeLockLocked()
            requestSpawnLocked()
        }
        return status()
    }

    /** Starts the child only when a previous explicit start persisted desire. */
    fun ensureRunningIfDesired(): Map<String, Any?> {
        synchronized(lock) {
            if (isDesiredRunning()) {
                acquireWifiLockLocked()
                acquireWakeLockLocked()
                requestSpawnLocked()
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
            releaseWifiLockLocked()
            releaseWakeLockLocked()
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

    /**
     * Imports pairing state files by exact name. Contents are validated only
     * for shape, written mode 0600, and never logged. Restarts the child if
     * it is running so a new identity takes effect cleanly.
     */
    fun importState(files: Map<String, ByteArray>): Map<String, Any?> {
        // Durable step log (names/sizes only, never contents) so a failed
        // import is diagnosable from the panel log tail: no entry at all
        // means the process died before/at the picker result.
        appendLog(
            "devbox import started: " +
                files.entries.sortedBy { it.key }
                    .joinToString(", ") { "${it.key} (${it.value.size}B)" },
        )
        try {
            return importStateChecked(files)
        } catch (error: IllegalArgumentException) {
            appendLog("devbox import rejected: ${error.message}")
            throw error
        }
    }

    private fun importStateChecked(files: Map<String, ByteArray>): Map<String, Any?> {
        // Two complete routes: all three files together, or the two JSON
        // files when an SDK token was already pasted locally (retained
        // as-is). Any other subset is partial state and rejected.
        val retainedToken = File(stateDir, "sdk_token")
        val twoJsonWithLocalToken = files.keys == JSON_STATE_FILE_NAMES &&
            retainedToken.isFile && retainedToken.length() > 0 &&
            SDK_TOKEN_REGEX.matches(
                retainedToken.readText(Charsets.UTF_8).trim(),
            )
        require(files.keys == STATE_FILE_NAMES || twoJsonWithLocalToken) {
            val missing = (STATE_FILE_NAMES - files.keys).sorted()
                .joinToString(", ")
            "pairing state import needs all three files together (or " +
                "identity.json + pairing.json after pasting the SDK token); " +
                "missing: $missing"
        }
        for ((name, bytes) in files) {
            require(name in STATE_FILE_NAMES) { "unexpected state file: $name" }
            require(bytes.isNotEmpty() && bytes.size <= MAX_STATE_FILE_BYTES) {
                "state file $name has invalid size"
            }
            val text = String(bytes, Charsets.UTF_8)
            when (name) {
                "identity.json" -> require(text.contains("\"mac\"")) {
                    "identity.json does not look like a musegadget identity"
                }
                "pairing.json" -> require(
                    text.contains("\"access_token\"") && text.contains("\"node_id\""),
                ) { "pairing.json does not look like a musegadget pairing" }
                "sdk_token" -> require(SDK_TOKEN_REGEX.matches(text.trim())) {
                    "sdk_token does not look like an SDK token"
                }
            }
        }
        synchronized(lock) {
            stateDir.mkdirs()
            chmodQuietly(stateDir, MODE_0700)
            for ((name, bytes) in files) {
                writeStateFileLocked(name, bytes)
            }
            val retained = if (twoJsonWithLocalToken) {
                " (retained locally pasted sdk_token)"
            } else {
                ""
            }
            appendLogLocked(
                "devbox state imported: " +
                    "${files.keys.sorted().joinToString(", ")}$retained",
            )
            restartChildIfRunningLocked()
        }
        return status()
    }

    /** Stores an SDK token pasted locally in the app. Never logged. */
    fun setSdkToken(token: String): Map<String, Any?> {
        val trimmed = token.trim()
        require(SDK_TOKEN_REGEX.matches(trimmed)) {
            "that does not look like an SDK token (expected mgst_...)"
        }
        synchronized(lock) {
            stateDir.mkdirs()
            chmodQuietly(stateDir, MODE_0700)
            writeStateFileLocked("sdk_token", (trimmed + "\n").toByteArray(Charsets.UTF_8))
            appendLogLocked("devbox sdk_token updated")
            restartChildIfRunningLocked()
        }
        return status()
    }

    /** Deletes all pairing state. The daemon restarts unpaired if running. */
    fun clearState(): Map<String, Any?> {
        synchronized(lock) {
            for (name in STATE_FILE_NAMES) {
                File(stateDir, name).delete()
            }
            appendLogLocked("devbox state cleared")
            restartChildIfRunningLocked()
        }
        return status()
    }

    fun status(): Map<String, Any?> {
        synchronized(lock) {
            val pairing = File(stateDir, "pairing.json")
            val nodeId = if (pairing.isFile) {
                NODE_ID_REGEX.find(pairing.readText(Charsets.UTF_8))?.groupValues?.get(1)
            } else {
                null
            }
            return mapOf(
                "enabled" to prefs.getBoolean(KEY_ENABLED, false),
                "desiredRunning" to isDesiredRunning(),
                "running" to (process != null || spawnPending),
                "restartCount" to prefs.getInt(KEY_RESTART_COUNT, 0),
                "lastExitCode" to lastExitCode,
                "lastError" to lastError,
                "startedAtMillis" to startedAtMillis,
                "logPath" to logFile.absolutePath,
                "paired" to (pairing.isFile && pairing.length() > 0),
                "nodeId" to nodeId,
                "hasIdentity" to File(stateDir, "identity.json").isFile,
                "hasPairing" to File(stateDir, "pairing.json").isFile,
                "bootstrapInProgress" to isBootstrapInProgressLocked(),
                "hasSdkToken" to File(stateDir, "sdk_token").isFile,
                "rootfsPath" to rootfsPath,
                "batteryOptimizationIgnored" to isBatteryOptimizationIgnored(),
                "stateDir" to stateDir.absolutePath,
            )
        }
    }

    /**
     * Appends a caller outcome to the supervisor log the status panel
     * tails, for paths (e.g. durable folder import after activity
     * recreation) whose result has no live UI caller to report to.
     * Callers must never pass state file contents or tokens.
     */
    fun logNote(line: String) {
        appendLog(line)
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

    /** Queues a spawn on the supervisor executor; preflight does file IO. */
    private fun requestSpawnLocked() {
        if (process != null || spawnPending) return
        spawnPending = true
        val myGeneration = ++generation
        executor.execute {
            synchronized(lock) {
                spawnPending = false
                if (generation == myGeneration && isDesiredRunning() && process == null) {
                    spawnLocked(myGeneration)
                }
            }
        }
    }

    private fun spawnLocked(myGeneration: Long) {
        try {
            val child = launchDaemonLocked()
            process = child
            startedAtMillis = System.currentTimeMillis()
            lastError = null
            prefs.edit()
                .putLong(KEY_STARTED_AT, startedAtMillis)
                .remove(KEY_LAST_ERROR)
                .apply()
            appendLogLocked("devbox child started generation=$myGeneration rootfs=$rootfsPath")
            if (!File(stateDir, "pairing.json").isFile) {
                appendLogLocked(
                    "devbox not paired yet: import identity.json + pairing.json " +
                        "+ sdk_token in Workspace settings (daemon will keep polling)",
                )
            }
            drainOutput(child)
            watchExit(child, myGeneration)
        } catch (error: PreflightException) {
            process = null
            releaseWifiLockLocked()
            releaseWakeLockLocked()
            recordErrorLocked(error.message ?: "devbox preflight failed")
            appendLogLocked("devbox not retrying until next start: ${error.message}")
        } catch (error: Throwable) {
            process = null
            recordErrorLocked("child start failed: ${error.message}")
            scheduleRestartLocked(myGeneration)
        }
    }

    /**
     * Builds and starts the PRoot daemon process, mirroring the Rust
     * buildAndroidProotCommandWithRootfs argv/env for a /root guest cwd.
     */
    private fun launchDaemonLocked(): Process {
        val rootfs = resolveUbuntuRootfsLocked()
        val paths = ensureRuntimePathsLocked()
        val internalRoot = appContext.filesDir
        val runtimeRoot = File(internalRoot, "runtime")
        val workspaceRoot = File(internalRoot, "workspaces")
        // Android points the app process TMPDIR at cacheDir, which may not
        // exist until something creates it; guest mktemp (ca-certificates
        // postinst) then fails and cascades through python3-venv.
        val cacheRoot = appContext.cacheDir
        cacheRoot.mkdirs()
        runtimeRoot.mkdirs()
        workspaceRoot.mkdirs()
        stateDir.mkdirs()
        chmodQuietly(stateDir, MODE_0700)

        // Placeholder dirs inside the target rootfs for same-path binds,
        // mirroring ensureRootfsAbsolutePath in the Rust builder.
        for (absolute in listOf(
            internalRoot.absolutePath,
            cacheRoot.absolutePath,
            runtimeRoot.absolutePath,
            workspaceRoot.absolutePath,
            "/data/local/tmp",
            "/root",
        )) {
            File(rootfs, absolute.trimStart('/')).mkdirs()
        }
        File(rootfs, "dev/pts").mkdirs()
        repairMountPlaceholder(File(rootfs, "storage"))
        repairMountPlaceholder(File(rootfs, "sdcard"))
        paths.tmpDir.mkdirs()

        val bootstrap = writeBootstrapScriptLocked()

        val argv = mutableListOf(
            paths.proot.absolutePath,
            "-0",
            "--link2symlink",
            "-r", rootfs.absolutePath,
            "-b", "/proc",
            "-b", "/dev",
            "-b", "/sys",
            "-b", "/dev/pts",
            "-b", "/sdcard",
            "-b", "/storage",
            "-b", "/data/local/tmp:/data/local/tmp",
            "-b", "${internalRoot.absolutePath}:${internalRoot.absolutePath}",
            "-b", "${cacheRoot.absolutePath}:${cacheRoot.absolutePath}",
            "-b", "${runtimeRoot.absolutePath}:${runtimeRoot.absolutePath}",
            "-b", "${workspaceRoot.absolutePath}:${workspaceRoot.absolutePath}",
            "-w", "/root",
            "/bin/bash", "--noprofile", "--norc", bootstrap.absolutePath,
        )
        val builder = ProcessBuilder(argv)
            .redirectErrorStream(true)
            .redirectInput(File("/dev/null"))
            .directory(paths.runtimeDir)
        val env = builder.environment()
        env["PROOT_TMP_DIR"] = paths.tmpDir.absolutePath
        // Do not inherit the app TMPDIR (cacheDir): point guest mktemp at
        // the runtime tmp dir, which exists and is bound via filesDir.
        env["TMPDIR"] = paths.tmpDir.absolutePath
        env["PROOT_LOADER"] = paths.loader.absolutePath
        env.remove("PROOT_NO_SECCOMP")
        env["LD_LIBRARY_PATH"] = ""
        env["HOME"] = "/root"
        env["LANG"] = "C.UTF-8"
        env["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        env["PYTHONUNBUFFERED"] = "1"
        env["MUSEGADGET_STATE_DIR"] = stateDir.absolutePath
        env["MUSEGADGET_GADGET_NODE_ID"] = "1"
        env["MUSEGADGET_SOCKET"] = File(stateDir, "musegadget.sock").absolutePath
        return builder.start()
    }

    /**
     * Finds the downloaded Ubuntu rootfs: persisted choice first, else scan
     * distributions/rootfs_<32hex> and identify Ubuntu via etc/os-release.
     * Directory names carry no distro identity.
     */
    private fun resolveUbuntuRootfsLocked(): File {
        rootfsPath?.let { saved ->
            val dir = File(saved)
            if (isUbuntuRootfs(dir)) return dir.canonicalFile
        }
        val distributions = File(appContext.filesDir, "android-runtime/distributions")
        val candidates = distributions.listFiles()
            ?.filter { candidate: File ->
                candidate.isDirectory &&
                    ROOTFS_DIR_REGEX.matches(candidate.name)
            }
            ?.sortedBy { candidate: File -> candidate.name }
            .orEmpty()
        val ubuntu = candidates.firstOrNull { isUbuntuRootfs(it) }
            ?: throw PreflightException(
                "no Ubuntu rootfs found under ${distributions.absolutePath}; " +
                    "download Ubuntu 24.04 in Workspace settings first",
            )
        val canonical = ubuntu.canonicalFile
        rootfsPath = canonical.absolutePath
        prefs.edit().putString(KEY_ROOTFS_PATH, rootfsPath).apply()
        return canonical
    }

    private fun isUbuntuRootfs(dir: File): Boolean {
        if (!File(dir, "bin/bash").isFile) return false
        val osRelease = File(dir, "etc/os-release")
        if (!osRelease.isFile) return false
        return try {
            osRelease.readLines(Charsets.UTF_8).any { line ->
                val trimmed = line.trim()
                trimmed == "ID=ubuntu" || trimmed == "ID=\"ubuntu\""
            }
        } catch (error: Throwable) {
            false
        }
    }

    /**
     * Returns runtime paths without clobbering the core runtime's env:
     * derive arithmetically when proot/loader links already exist (the
     * normal case after first app launch), and only call prepare() with
     * default roots when they do not.
     */
    private fun ensureRuntimePathsLocked(): AndroidRuntimePaths {
        val packagedAbis = appContext.assets.list("android-runtime")?.toSet() ?: emptySet()
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it in packagedAbis }
            ?: throw PreflightException("no packaged Android runtime ABI for this device")
        val runtimeDir = File(appContext.filesDir, "android-runtime/$abi")
        val proot = File(runtimeDir, "proot")
        val loader = File(runtimeDir, "loader")
        if (!proot.exists() || !loader.exists()) {
            return AndroidRuntimeAssets.prepare(
                appContext,
                File(appContext.filesDir, "runtime"),
                File(appContext.filesDir, "workspaces"),
            )
        }
        return AndroidRuntimePaths(
            abi = abi,
            runtimeDir = runtimeDir,
            rootfsDir = File(runtimeDir, "rootfs"),
            busybox = File(runtimeDir, "busybox"),
            bash = File(runtimeDir, "bash"),
            proot = proot,
            loader = loader,
            nativeLibraryDir = File(appContext.applicationInfo.nativeLibraryDir),
            runtimeRoot = File(appContext.filesDir, "runtime"),
            workspaceRoot = File(appContext.filesDir, "workspaces"),
            internalRoot = appContext.filesDir,
            tmpDir = File(runtimeDir, "tmp"),
        )
    }

    /** Approximates repairAndroidMountPlaceholders for storage/sdcard. */
    private fun repairMountPlaceholder(dir: File) {
        try {
            val stat = Os.lstat(dir.absolutePath)
            val isDir = OsConstants.S_ISDIR(stat.st_mode)
            val mode = stat.st_mode and MODE_MASK
            if (isDir && mode == 0 && (dir.list()?.isEmpty() != false)) {
                Os.chmod(dir.absolutePath, MODE_0700)
            }
        } catch (error: ErrnoException) {
            dir.mkdirs()
        }
    }

    private fun writeBootstrapScriptLocked(): File {
        val dir = File(appContext.filesDir, "devbox")
        dir.mkdirs()
        val script = File(dir, "bootstrap.sh")
        script.writeText(BOOTSTRAP_SCRIPT, Charsets.UTF_8)
        return script
    }

    private fun writeStateFileLocked(name: String, bytes: ByteArray) {
        val target = File(stateDir, name)
        val tmp = File(stateDir, "$name.tmp")
        tmp.writeBytes(bytes)
        chmodQuietly(tmp, MODE_0600)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        chmodQuietly(target, MODE_0600)
    }

    /**
     * True while the guest bootstrap is still installing musegadget (install
     * marker absent from the rootfs). Bootstrap and daemon are the same
     * child, so terminating it mid-apt orphans apt/dpkg grandchildren that
     * keep holding the dpkg lock; state changes must not restart it then.
     */
    private fun isBootstrapInProgressLocked(): Boolean {
        if (process == null) return false
        val rootfs = rootfsPath ?: return true
        val marker = File(rootfs, "opt/musegadget-venv/.install-complete-$SDK_COMMIT")
        return !marker.isFile
    }

    private fun restartChildIfRunningLocked() {
        val child = process ?: return
        if (isBootstrapInProgressLocked()) {
            // Files are already written; the daemon reads them when it
            // starts after bootstrap, and the deferred restart below covers
            // the case where bootstrap finishes first.
            if (!restartDeferredForBootstrap) {
                restartDeferredForBootstrap = true
                appendLogLocked(
                    "devbox restart deferred until bootstrap completes " +
                        "(state files already written)",
                )
                scheduleDeferredRestartLocked(child, generation)
            }
            return
        }
        generation++
        cancelPendingRestartLocked()
        process = null
        terminate(child)
        if (isDesiredRunning()) {
            // The SDK may take seconds saving a token rotation after SIGTERM;
            // never overlap the replacement with the old daemon.
            scheduleRespawnAfterExitLocked(child, generation, RESPAWN_WAIT_POLLS)
        }
    }

    /** Polls for bootstrap completion, then performs the deferred restart. */
    private fun scheduleDeferredRestartLocked(child: Process, myGeneration: Long) {
        executor.schedule({
            synchronized(lock) {
                if (generation != myGeneration || process !== child) {
                    restartDeferredForBootstrap = false
                    return@synchronized
                }
                if (isBootstrapInProgressLocked()) {
                    scheduleDeferredRestartLocked(child, myGeneration)
                } else {
                    restartDeferredForBootstrap = false
                    appendLogLocked("devbox bootstrap complete; applying deferred restart")
                    restartChildIfRunningLocked()
                }
            }
        }, BOOTSTRAP_POLL_SECONDS, TimeUnit.SECONDS)
    }

    /** Polls until [child] has exited (or the grace period is exhausted). */
    private fun scheduleRespawnAfterExitLocked(
        child: Process,
        myGeneration: Long,
        pollsLeft: Int,
    ) {
        executor.schedule({
            synchronized(lock) {
                if (generation != myGeneration || !isDesiredRunning()) {
                    return@synchronized
                }
                val exited = try {
                    child.exitValue()
                    true
                } catch (error: IllegalThreadStateException) {
                    false
                }
                if (exited) {
                    requestSpawnLocked()
                } else if (pollsLeft <= 0) {
                    // Never overlap a replacement with a live old child: its
                    // PRoot grandchildren may still hold the dpkg lock.
                    appendLogLocked(
                        "devbox old child still alive after grace; " +
                            "waiting for it to exit before respawning",
                    )
                    scheduleRespawnAfterExitLocked(
                        child, myGeneration, RESPAWN_WAIT_POLLS,
                    )
                } else {
                    scheduleRespawnAfterExitLocked(child, myGeneration, pollsLeft - 1)
                }
            }
        }, RESPAWN_POLL_SECONDS, TimeUnit.SECONDS)
    }

    private fun chmodQuietly(file: File, mode: Int) {
        try {
            Os.chmod(file.absolutePath, mode)
        } catch (error: Throwable) {
            Log.w(TAG, "Dev Box chmod failed for ${file.name}", error)
        }
    }

    /** True when Android will not battery-kill this app in background. */
    private fun isBatteryOptimizationIgnored(): Boolean = try {
        val pm = appContext.getSystemService(Context.POWER_SERVICE)
            as? PowerManager
        pm?.isIgnoringBatteryOptimizations(appContext.packageName) == true
    } catch (error: Throwable) {
        false
    }

    /**
     * Partial wake lock while Dev Box is desired-running. The foreground
     * service alone does not stop CPU suspend between daemon polls on
     * battery; without this the child can be frozen/killed in background
     * and the supervisor restart count climbs on every wake.
     */
    private fun acquireWakeLockLocked() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = appContext.getSystemService(Context.POWER_SERVICE)
                as? PowerManager ?: return
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "operit:devbox",
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (error: Throwable) {
            Log.w(TAG, "Dev Box wake lock acquire failed", error)
        }
    }

    private fun releaseWakeLockLocked() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (error: Throwable) {
            Log.w(TAG, "Dev Box wake lock release failed", error)
        }
        wakeLock = null
    }

    /**
     * Holds a Wi-Fi lock while Dev Box is desired-running so the daemon's
     * outbound connection is not starved by Wi-Fi power save. Best-effort:
     * Doze can still suspend network on battery; musegadget reconnects.
     */
    private fun acquireWifiLockLocked() {
        if (wifiLock?.isHeld == true) return
        try {
            val wifiManager =
                appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifiManager.createWifiLock(mode, "operit:devbox").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (error: Throwable) {
            Log.w(TAG, "Dev Box Wi-Fi lock acquire failed", error)
        }
    }

    private fun releaseWifiLockLocked() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (error: Throwable) {
            Log.w(TAG, "Dev Box Wi-Fi lock release failed", error)
        }
        wifiLock = null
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
                    if (exitCode == EXIT_CONFIG) {
                        recordErrorLocked(
                            "musegadget exited 78 (config/trust store); not restarting",
                        )
                    } else {
                        val restarts = prefs.getInt(KEY_RESTART_COUNT, 0) + 1
                        prefs.edit().putInt(KEY_RESTART_COUNT, restarts).apply()
                        scheduleRestartLocked(myGeneration)
                    }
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
                    requestSpawnLocked()
                }
            }
        }, delaySeconds, TimeUnit.SECONDS)
    }

    private fun cancelPendingRestartLocked() {
        restartFuture?.cancel(false)
        restartFuture = null
    }

    /**
     * Terminates the child and its whole process tree. PRoot grandchildren
     * (apt/dpkg during bootstrap, the daemon afterwards) survive a plain
     * destroy() of the PRoot process and can keep holding the dpkg lock.
     */
    private fun terminate(child: Process?) {
        if (child == null) return
        // Snapshot the tree now: once the PRoot root dies, grandchildren
        // are reparented and can no longer be found by ancestry.
        val treePids = collectTreePids()
        appendLog(
            "devbox terminate child tree pids=" +
                treePids.joinToString(",") { it.pid.toString() } +
                " self=${Os.getpid()}",
        )
        destroyTree(child, treePids, forcibly = false)
        executor.schedule({
            destroyTree(child, treePids, forcibly = true)
        }, TERMINATE_GRACE_SECONDS, TimeUnit.SECONDS)
    }

    /** A pid plus its /proc start time, so identity can be revalidated. */
    private class TreePid(val pid: Int, val startTime: Long?)

    private fun destroyTree(
        child: Process,
        treePids: List<TreePid>,
        forcibly: Boolean,
    ) {
        // Android has no ProcessHandle/destroyForcibly (Java 9 desktop API);
        // signal the tree by pid instead, deepest first so nothing is
        // reparented and lost. SIGTERM first, SIGKILL after the grace.
        val signal = if (forcibly) OsConstants.SIGKILL else OsConstants.SIGTERM
        for (treePid in treePids) {
            val pid = treePid.pid
            if (forcibly &&
                (treePid.startTime == null ||
                    procStartTime(pid) != treePid.startTime)
            ) {
                // Exited during the grace (or its pid was reused by an
                // unrelated process): never SIGKILL a pid whose identity
                // no longer matches the snapshot.
                continue
            }
            try {
                Os.kill(pid, signal)
            } catch (error: ErrnoException) {
                // Already exited (ESRCH) is the expected common case.
                if (error.errno != OsConstants.ESRCH) {
                    Log.w(TAG, "Dev Box kill pid=$pid signal=$signal failed", error)
                }
            } catch (error: Throwable) {
                Log.w(TAG, "Dev Box kill pid=$pid signal=$signal failed", error)
            }
        }
        try {
            child.destroy()
        } catch (error: Throwable) {
            Log.w(TAG, "Dev Box child destroy failed", error)
        }
    }

    /**
     * /proc/<pid>/stat field 22 (starttime, clock ticks since boot).
     * Together with the pid it identifies one process incarnation; a
     * reused pid has a different start time. Null if gone/unreadable.
     */
    private fun procStartTime(pid: Int): Long? {
        return try {
            val stat = java.io.FileInputStream(File("/proc/$pid/stat"))
                .use { input -> String(input.readBytes(), Charsets.UTF_8) }
            // Fields after the last ')': [0]=state (field 3), so field 22
            // is index 19. comm may contain spaces/parens.
            val fields = stat.substringAfterLast(')').trim().split(' ')
            fields.getOrNull(19)?.toLongOrNull()
        } catch (error: Throwable) {
            null
        }
    }

    /**
     * Pids of the PRoot child and all its descendants, deepest first.
     * The child is a direct child of this app process; identify it among
     * our children by its bootstrap argv so other app children are never
     * signalled. /proc is readable for same-uid processes.
     */
    private fun collectTreePids(): List<TreePid> {
        val parentByPid = HashMap<Int, Int>()
        val cmdlineByPid = HashMap<Int, String>()
        val procEntries = File("/proc").listFiles() ?: return emptyList()
        for (entry: File in procEntries) {
            val pid = entry.name.toIntOrNull() ?: continue
            try {
                // stat: pid (comm) state ppid ... — comm may contain
                // spaces/parens, so parse fields after the last ')'.
                val stat = java.io.FileInputStream(File(entry, "stat"))
                    .use { input -> String(input.readBytes(), Charsets.UTF_8) }
                val fields = stat.substringAfterLast(')').trim().split(' ')
                // fields[0] = state, fields[1] = ppid
                parentByPid[pid] = fields[1].toInt()
                cmdlineByPid[pid] =
                    java.io.FileInputStream(File(entry, "cmdline"))
                        .use { input ->
                            String(input.readBytes(), Charsets.UTF_8)
                        }
            } catch (error: Throwable) {
                // Process exited mid-scan; skip it.
            }
        }
        val myPid = Os.getpid()
        val roots = parentByPid.entries
            .filter { (pid, ppid) ->
                ppid == myPid &&
                    (cmdlineByPid[pid]?.contains(BOOTSTRAP_SCRIPT_NAME) == true)
            }
            .map { it.key }
        if (roots.isEmpty()) return emptyList()
        val childrenByParent = HashMap<Int, MutableList<Int>>()
        for ((pid, ppid) in parentByPid) {
            childrenByParent.getOrPut(ppid) { mutableListOf() }.add(pid)
        }
        // Breadth-first from the roots, then reverse so leaves die first.
        val ordered = mutableListOf<Int>()
        ordered.addAll(roots)
        var index = 0
        while (index < ordered.size) {
            childrenByParent[ordered[index]]?.let { ordered.addAll(it) }
            index++
        }
        // Never signal ourselves, whatever ancestry /proc reports.
        return ordered.reversed()
            .filter { it != myPid }
            .map { TreePid(it, procStartTime(it)) }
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

    private class PreflightException(message: String) : Exception(message)

    companion object {
        private const val TAG = "DevBoxSupervisor"
        private const val PREFS_NAME = "pixel_devbox"
        private const val LOG_FILE_NAME = "devbox-supervisor.log"
        private const val STATE_DIR_NAME = "devbox-state"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_DESIRED_RUNNING = "desiredRunning"
        private const val KEY_RESTART_COUNT = "restartCount"
        private const val KEY_LAST_ERROR = "lastError"
        private const val KEY_STARTED_AT = "startedAtMillis"
        private const val KEY_ROOTFS_PATH = "rootfsPath"
        private const val MAX_LOG_FILE_BYTES = 256 * 1024
        private const val TRIMMED_LOG_BYTES = 128 * 1024
        private const val MAX_LOG_READ_BYTES = 128 * 1024
        private const val MAX_STATE_FILE_BYTES = 1024 * 1024
        private const val MAX_BACKOFF_SECONDS = 60L
        private const val MAX_BACKOFF_EXPONENT = 6
        private const val STABLE_UPTIME_MILLIS = 30_000L
        private const val TERMINATE_GRACE_SECONDS = 10L
        private const val RESPAWN_POLL_SECONDS = 1L
        // Terminate grace plus margin for the force-kill to land.
        private const val RESPAWN_WAIT_POLLS = 15
        private const val BOOTSTRAP_POLL_SECONDS = 5L
        private const val SDK_COMMIT = "dfff3ea5e2b97b493b0b6495cb290dd2221662ed"
        private const val EXIT_CONFIG = 78
        private const val BOOTSTRAP_SCRIPT_NAME = "bootstrap.sh"
        private const val MODE_0700 = 0x1C0
        private const val MODE_0600 = 0x180
        private const val MODE_MASK = 0x1FF

        private val STATE_FILE_NAMES = setOf("identity.json", "pairing.json", "sdk_token")
        private val JSON_STATE_FILE_NAMES = setOf("identity.json", "pairing.json")
        private val ROOTFS_DIR_REGEX = Regex("^rootfs_[0-9a-fA-F]{32}$")
        // 43-char base64url of 32 bytes: the final character encodes only
        // 4 bits, so its low 2 bits must be zero (canonical form the SDK
        // checks); other endings are rejected by the SDK as unauthenticated.
        private val SDK_TOKEN_REGEX =
            Regex("^mgst_[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$")
        private val NODE_ID_REGEX = Regex("\"node_id\"\\s*:\\s*\"([^\"]+)\"")

        // Fixed guest bootstrap: install musegadget once (network required),
        // then exec the daemon in the foreground. Never caller-supplied.
        // SDK pinned to the commit S2 was written against.
        private val BOOTSTRAP_SCRIPT = """
            #!/bin/bash
            set -u
            export PYTHONUNBUFFERED=1
            # mktemp needs TMPDIR to exist (ca-certificates postinst fails
            # without it); fall back to /tmp if it cannot be created.
            if [ -n "${'$'}{TMPDIR:-}" ]; then
              mkdir -p "${'$'}TMPDIR" 2>/dev/null || export TMPDIR=/tmp
            else
              export TMPDIR=/tmp
            fi
            mkdir -p "${'$'}TMPDIR" /tmp 2>/dev/null || true
            VENV=/opt/musegadget-venv
            SDK_DIR=/opt/muse-gadget-sdk
            SDK_COMMIT=$SDK_COMMIT
            log() { echo "devbox-bootstrap: ${'$'}*"; }
            INSTALL_MARKER="${'$'}VENV/.install-complete-${'$'}SDK_COMMIT"
            if [ ! -f "${'$'}INSTALL_MARKER" ]; then
              log "installing musegadget (first run, needs network)"
              export DEBIAN_FRONTEND=noninteractive
              # Self-repair a rootfs an interrupted bootstrap left behind:
              # configure half-installed packages and fix broken deps.
              # Tolerant: on a fresh rootfs these are no-ops.
              dpkg --configure -a || true
              apt-get -o DPkg::Lock::Timeout=120 -f install -y || true
              apt-get -o DPkg::Lock::Timeout=120 update || exit 1
              apt-get -o DPkg::Lock::Timeout=120 install -y --no-install-recommends \
                ca-certificates git python3 python3-venv python3-cryptography || exit 1
              if [ ! -d "${'$'}SDK_DIR/.git" ]; then
                git clone https://github.com/meta/muse-gadget-sdk "${'$'}SDK_DIR" || exit 1
              fi
              git -C "${'$'}SDK_DIR" checkout "${'$'}SDK_COMMIT" || exit 1
              python3 -m venv --system-site-packages "${'$'}VENV" || exit 1
              "${'$'}VENV/bin/pip" install --no-deps "${'$'}SDK_DIR/linux" || exit 1
              "${'$'}VENV/bin/pip" install 'websockets>=15' || exit 1
              touch "${'$'}INSTALL_MARKER" || exit 1
              log "musegadget installed"
            fi
            mkdir -p "${'$'}MUSEGADGET_STATE_DIR"
            log "starting musegadget run (state ${'$'}MUSEGADGET_STATE_DIR)"
            exec "${'$'}VENV/bin/musegadget" run --run-as root
        """.trimIndent() + "\n"

        @Volatile
        private var instance: DevBoxSupervisor? = null

        fun get(context: Context): DevBoxSupervisor {
            return instance ?: synchronized(this) {
                instance ?: DevBoxSupervisor(context).also { instance = it }
            }
        }
    }
}
