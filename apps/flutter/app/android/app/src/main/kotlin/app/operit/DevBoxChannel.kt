package app.operit

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/**
 * Dev Box methods on the existing operit/runtime channel.
 *
 * Kept as its own handler, routed by RuntimeMethodChannelRouter, so it does
 * not need to modify the large AndroidPlatformChannel. The surface is fixed:
 * start/stop/status/logs plus pairing-state import; no caller-supplied
 * command. State file contents and the SDK token are never logged.
 */
class DevBoxChannel(private val activity: MainActivity) {

    init {
        // Survives engine teardown on purpose: if the activity/engine is
        // destroyed behind DocumentsUI, the returning folder result has
        // no live Dart Result, but the durable marker lets us finish the
        // import natively. A recreated activity's channel overwrites
        // this with its own handler.
        activity.documentPickerRequest.droppedResultHandler = { resultCode, data ->
            handleDroppedFolderResult(resultCode, data)
        }
    }

    private val pendingImportMarker: File
        get() = File(activity.filesDir, PENDING_IMPORT_MARKER)

    /**
     * Engine teardown: release a pending folder pick so its completion
     * cannot scan/import after the requesting engine is gone (mirrors
     * DocumentInputChannel.clear).
     */
    fun clear() {
        activity.documentPickerRequest.release(this)
    }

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
                "devBoxImportState" -> {
                    val raw = call.argument<Map<String, String>>("files")
                        ?: throw IllegalArgumentException("files argument is required")
                    val files = raw.mapValues { (_, encoded) ->
                        Base64.decode(encoded, Base64.DEFAULT)
                    }
                    result.success(DevBoxSupervisor.get(activity).importState(files))
                    true
                }
                "devBoxImportFromFolder" -> {
                    importFromFolder(result)
                    true
                }
                "devBoxSetSdkToken" -> {
                    val token = call.argument<String>("token")
                        ?: throw IllegalArgumentException("token argument is required")
                    result.success(DevBoxSupervisor.get(activity).setSdkToken(token))
                    true
                }
                "devBoxClearState" -> {
                    result.success(DevBoxSupervisor.get(activity).clearState())
                    true
                }
                else -> false
            }
        } catch (error: Throwable) {
            result.error("DEVBOX_ERROR", error.message, null)
            true
        }
    }

    /**
     * Folder import (Tapebound-style): the user grants one folder via SAF
     * OpenDocumentTree and we scan it (depth-limited) for the pairing
     * state files instead of making them multi-select exact files in
     * DocumentsUI. Found bytes go through the same atomic
     * DevBoxSupervisor.importState validation/logging as the file picker.
     */
    private fun importFromFolder(result: MethodChannel.Result) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            // Persistable flag so the durable path can legally call
            // takePersistableUriPermission on the returned tree URI;
            // without it that call throws SecurityException.
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            )
        }
        activity.documentPickerRequest.launch(
            owner = this,
            start = { requestCode ->
                // Durable marker written only once the picker is
                // actually launching: if this activity/engine instance
                // dies behind DocumentsUI, handleDroppedFolderResult
                // uses it to recognize and finish the import on the
                // recreated instance. Writing it before launch() would
                // orphan it on PICK_IN_PROGRESS (another picker open),
                // and a later dropped result from any picker would be
                // hijacked as a state-folder import. A launch throw
                // reaches fail as PICK_FAILED, which deletes it.
                try {
                    pendingImportMarker.writeText(
                        System.currentTimeMillis().toString(),
                    )
                } catch (error: Throwable) {
                    Log.w(TAG, "could not write pending folder-import marker", error)
                }
                @Suppress("DEPRECATION")
                activity.startActivityForResult(intent, requestCode)
            },
            complete = { resultCode, data ->
                pendingImportMarker.delete()
                val treeUri = data?.data
                if (resultCode != Activity.RESULT_OK || treeUri == null) {
                    result.error("DEVBOX_CANCELLED", "Folder pick cancelled", null)
                } else {
                // SAF queries + reads are IPC/IO: keep them off the UI
                // thread, reply back on it.
                Thread {
                    try {
                        val files = scanFolderForStateFiles(treeUri)
                        val status = DevBoxSupervisor.get(activity).importState(files)
                        activity.runOnUiThread { result.success(status) }
                    } catch (error: Throwable) {
                        activity.runOnUiThread {
                            result.error("DEVBOX_ERROR", error.message, null)
                        }
                    }
                }.apply { isDaemon = true; name = "devbox-folder-import" }.start()
                }
            },
            fail = { code, message ->
                // Preserve the marker on CHANNEL_CLOSED: engine teardown
                // behind DocumentsUI releases this request, and the
                // recreated activity needs the marker to finish the
                // import via handleDroppedFolderResult. PICK_IN_PROGRESS
                // likewise leaves any awaiting import's marker intact.
                // Only a genuine launch failure clears it; cancel and
                // complete delete it in complete above.
                if (code == "PICK_FAILED") {
                    pendingImportMarker.delete()
                }
                result.error(code, message, null)
            },
        )
    }

    /**
     * Folder result with no live requesting engine (activity/engine
     * destroyed behind DocumentsUI). Consumes the result only when the
     * durable marker says a DevBox folder import was awaiting it; the
     * scan + importState run natively, outcomes go to the supervisor
     * log the panel tails, and the status panel re-reads
     * state on resume. Returns false (result dropped, logged by the
     * picker) when no marker exists, so other pickers are unaffected.
     */
    private fun handleDroppedFolderResult(resultCode: Int, data: Intent?): Boolean {
        val marker = pendingImportMarker
        if (!marker.exists()) return false
        // TTL: the marker timestamp bounds how long a dropped result
        // may be claimed as this import. An expired or unreadable
        // marker is deleted and the result ignored (not consumed),
        // so a stale marker can never hijack a later picker result.
        val writtenAt = try {
            marker.readText(Charsets.UTF_8).trim().toLongOrNull()
        } catch (error: Throwable) {
            null
        }
        marker.delete()
        val ageMillis = writtenAt?.let { System.currentTimeMillis() - it }
        if (ageMillis == null || ageMillis < 0 ||
            ageMillis > PENDING_IMPORT_TTL_MILLIS
        ) {
            Log.w(TAG, "durable folder import: stale marker ignored")
            DevBoxSupervisor.get(activity).logNote(
                "devbox durable folder import: stale pending marker " +
                    "ignored (expired or unreadable)",
            )
            return false
        }
        val supervisor = DevBoxSupervisor.get(activity)
        val treeUri = data?.data
        if (resultCode != Activity.RESULT_OK || treeUri == null) {
            Log.i(TAG, "durable folder import: pick cancelled after recreation")
            supervisor.logNote(
                "devbox durable folder import: pick cancelled after recreation",
            )
            return true
        }
        Log.i(TAG, "durable folder import: finishing import after recreation")
        supervisor.logNote(
            "devbox durable folder import: finishing import after recreation",
        )
        // Only take a persistable grant the picker actually offered;
        // calling takePersistableUriPermission without the flag in
        // the result throws. The transient grant covers the scan.
        val offeredFlags = data?.flags ?: 0
        if (offeredFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0) {
            try {
                activity.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (error: Throwable) {
                Log.w(
                    TAG,
                    "takePersistableUriPermission failed; using transient grant",
                    error,
                )
            }
        }
        Thread {
            try {
                val files = scanFolderForStateFiles(treeUri)
                supervisor.importState(files)
                Log.i(TAG, "durable folder import: state imported")
                supervisor.logNote(
                    "devbox durable folder import: state imported " +
                        "after recreation",
                )
            } catch (error: Throwable) {
                // Visible in the panel log tail, not just logcat: a
                // scan failure never reaches importState's own log.
                Log.w(TAG, "durable folder import failed", error)
                supervisor.logNote(
                    "devbox durable folder import failed: ${error.message}",
                )
            }
        }.apply { isDaemon = true; name = "devbox-folder-import-durable" }.start()
        return true
    }

    private fun scanFolderForStateFiles(treeUri: Uri): Map<String, ByteArray> {
        val resolver = activity.contentResolver
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        // canonical name -> (rank, documentId); exactness is primary and
        // depth secondary: any exact canonical name beats any renamed
        // copy (even a shallower one, which may be stale), and among
        // equals the shallower file wins.
        val found = mutableMapOf<String, Pair<Int, String>>()
        var visited = 0
        fun walk(parentId: String, depth: Int) {
            if (depth > MAX_SCAN_DEPTH || visited >= MAX_SCAN_ENTRIES) return
            val childrenUri =
                DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            resolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                ),
                null, null, null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (++visited > MAX_SCAN_ENTRIES) return
                    val docId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        walk(docId, depth + 1)
                    } else {
                        val canonical = canonicalStateName(name) ?: continue
                        val rank = if (name == canonical) depth else 100 + depth
                        val existing = found[canonical]
                        if (existing == null || rank < existing.first) {
                            found[canonical] = rank to docId
                        }
                    }
                }
            }
        }
        walk(rootId, 0)
        require(found.isNotEmpty()) {
            "no pairing state files found in that folder (looked for " +
                "identity.json, pairing.json, sdk_token)"
        }
        return found.mapValues { (canonical, rankAndId) ->
            val docUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri, rankAndId.second,
            )
            val bytes = resolver.openInputStream(docUri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    require(out.size() <= MAX_STATE_FILE_BYTES) {
                        "$canonical is larger than 1 MiB and cannot be a " +
                            "pairing state file"
                    }
                }
                out.toByteArray()
            } ?: throw IllegalArgumentException("could not read $canonical")
            bytes
        }
    }

    /** Same normalization as the Dart file picker: exact, 'name (N)', sdk_token.txt. */
    private fun canonicalStateName(name: String): String? {
        for (canonical in STATE_FILE_NAMES) {
            if (name == canonical ||
                Regex("^" + Regex.escape(canonical) + " \\(\\d+\\)\$")
                    .matches(name) ||
                (canonical == "sdk_token" && name == "sdk_token.txt")
            ) {
                return canonical
            }
        }
        return null
    }

    companion object {
        private const val TAG = "DevBoxChannel"
        private const val PENDING_IMPORT_MARKER = "devbox-pending-folder-import"
        // A folder pick left open longer than this is not claimed by
        // the durable path; the user can simply pick again.
        private const val PENDING_IMPORT_TTL_MILLIS = 60L * 60L * 1000L
        private const val DEFAULT_LOG_BYTES = 16 * 1024
        private const val MAX_SCAN_DEPTH = 3
        private const val MAX_SCAN_ENTRIES = 500
        private const val MAX_STATE_FILE_BYTES = 1024 * 1024
        private val STATE_FILE_NAMES =
            listOf("identity.json", "pairing.json", "sdk_token")
    }
}
