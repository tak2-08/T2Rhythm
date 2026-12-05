// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.shared.presentation.screens.settings

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.documentfile.provider.DocumentFile
import chromahub.rhythm.app.R
import chromahub.rhythm.app.core.domain.backup.BackupRestoreManager
import chromahub.rhythm.app.core.domain.backup.FullBackup
import chromahub.rhythm.app.core.domain.backup.FullBackupArchive
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.metadata.PersonalArchive
import chromahub.rhythm.app.shared.data.model.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** Backup and restore entry points shared by Settings and the first-run welcome screen. */
class BackupRestoreActions(
    val createBackup: () -> Unit,
    val restoreFile: () -> Unit,
    val restoreFolder: () -> Unit,
    val busy: Boolean,
    val progress: String?,
)

private sealed interface BackupDialog {
    data class Confirm(val manifest: FullBackupArchive.Manifest) : BackupDialog
    data class Message(val text: String, val restart: Boolean = false) : BackupDialog
}

/**
 * Hosts the document pickers and dialogs. Full backups are verified before anything changes and
 * replace app data on restart; legacy JSON backups and legacy backup folders are merged in place.
 */
@Composable
fun rememberBackupRestoreActions(beforeBackup: suspend () -> Unit = {}): BackupRestoreActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<BackupDialog?>(null) }

    fun failure(error: Throwable): String = when (error) {
        is FullBackupArchive.NewerBackupException -> context.getString(R.string.full_backup_newer, error.versionName)
        is FullBackupArchive.InvalidBackupException, is java.util.zip.ZipException -> context.getString(R.string.full_backup_invalid)
        else -> context.getString(R.string.full_backup_failed, error.message ?: error.javaClass.simpleName)
    }

    fun launchTask(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { dialog = BackupDialog.Message(failure(error)) }
            finally { busy = false; progress = null }
        }
    }

    suspend fun stage(source: Uri) {
        progress = context.getString(R.string.full_backup_reading)
        dialog = BackupDialog.Confirm(FullBackup.stage(context, source))
    }

    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(FullBackupArchive.MIME)) { uri ->
        if (uri != null) launchTask {
            beforeBackup()
            val output = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri, "wt") }.getOrNull()
                    ?: context.contentResolver.openOutputStream(uri)
            } ?: error("Unable to open backup destination")
            val manifest = FullBackup.create(context, output) { done, total ->
                progress = context.getString(R.string.full_backup_working, done, total)
            }
            AppSettings.getInstance(context).setBackupLocation(uri.toString())
            dialog = BackupDialog.Message(context.getString(R.string.full_backup_done, Formatter.formatShortFileSize(context, manifest.totalBytes)))
        }
    }

    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) launchTask {
            if (FullBackup.isArchive(context, uri)) stage(uri)
            else {
                progress = context.getString(R.string.full_backup_reading)
                val json = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytesLimited(64 * 1024 * 1024).toString(Charsets.UTF_8) }
                } ?: throw FullBackupArchive.InvalidBackupException("Unreadable")
                if (!restoreLegacyJson(context, json)) throw FullBackupArchive.InvalidBackupException("Invalid legacy backup")
                FullBackup.markRestored(context)
                dialog = BackupDialog.Message(context.getString(R.string.full_backup_legacy_done), restart = true)
            }
        }
    }

    val openFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) launchTask {
            runCatching {
                context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            val archive = withContext(Dispatchers.IO) { FullBackup.newestArchiveIn(context, tree) }
            if (archive != null) {
                stage(archive.uri)
                return@launchTask
            }
            // A folder written by an older version: plain metadata files plus JSON settings backups.
            progress = context.getString(R.string.full_backup_reading)
            val restored = withContext(Dispatchers.IO) {
                val personal = PersonalArchive(context)
                personal.selectTree(tree)
                val records = personal.restore()
                val settings = newestLegacySettings(context, tree)
                val json = settings?.let { file -> context.contentResolver.openInputStream(file.uri)?.use { it.readBytesLimited(64 * 1024 * 1024).toString(Charsets.UTF_8) } }
                val settingsRestored = json != null && restoreLegacyJson(context, json)
                records > 0 || settingsRestored
            }
            if (!restored) {
                dialog = BackupDialog.Message(context.getString(R.string.full_backup_folder_empty))
                return@launchTask
            }
            FullBackup.markRestored(context)
            dialog = BackupDialog.Message(context.getString(R.string.full_backup_legacy_done), restart = true)
        }
    }

    when (val current = dialog) {
        is BackupDialog.Confirm -> {
            val manifest = current.manifest
            AlertDialog(
                onDismissRequest = { FullBackup.cancelStaged(context); dialog = null },
                title = { Text(stringResource(R.string.full_backup_confirm_title)) },
                text = {
                    Text(stringResource(
                        R.string.full_backup_confirm_message,
                        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(manifest.createdAt)),
                        manifest.appVersionName,
                        Formatter.formatShortFileSize(context, manifest.totalBytes),
                    ))
                },
                confirmButton = {
                    TextButton(onClick = {
                        dialog = null
                        runCatching { FullBackup.confirmStaged(context) }
                            .onSuccess { FullBackup.restart(context as? Activity, context) }
                            .onFailure { dialog = BackupDialog.Message(context.getString(R.string.full_backup_invalid)) }
                    }) {
                        Text(stringResource(R.string.full_backup_confirm))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { FullBackup.cancelStaged(context); dialog = null }) { Text(stringResource(android.R.string.cancel)) }
                },
            )
        }
        is BackupDialog.Message -> AlertDialog(
            onDismissRequest = { if (!current.restart) dialog = null },
            text = { Text(current.text) },
            confirmButton = {
                TextButton(onClick = {
                    dialog = null
                    if (current.restart) FullBackup.restart(context as? Activity, context)
                }) { Text(stringResource(if (current.restart) R.string.full_backup_restart else android.R.string.ok)) }
            },
        )
        null -> Unit
    }

    return BackupRestoreActions(
        createBackup = { if (!busy) create.launch(FullBackup.fileName()) },
        restoreFile = { if (!busy) openFile.launch(arrayOf("*/*")) },
        restoreFolder = {
            if (!busy) openFolder.launch(Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FRhythmBackups"))
        },
        busy = busy,
        progress = progress,
    )
}

private suspend fun restoreLegacyJson(context: Context, json: String): Boolean = withContext(Dispatchers.IO) {
    val manager = BackupRestoreManager(context, AppSettings.getInstance(context), RhythmDatabase.getInstance(context))
    manager.restoreFromBackupPayload(json, AppSettings.BackupRestoreSections())
}

/** Older versions saved weekly settings backups beside the metadata files. */
private fun newestLegacySettings(context: Context, tree: Uri): DocumentFile? {
    val root = DocumentFile.fromTreeUri(context, tree) ?: return null
    val base = root.findFile("T2Rhythm") ?: root
    val candidates = listOfNotNull(base.findFile("music_metadata")?.findFile("settings"), base, root)
    return candidates.flatMap { it.listFiles().toList() }
        .filter { it.isFile && it.name?.endsWith(".json") == true && (it.name!!.startsWith("auto_backup_") || it.name!!.startsWith("rhythm_backup_")) }
        .maxByOrNull { it.lastModified() }
}

private fun java.io.InputStream.readBytesLimited(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        if (out.size() + read > limit) throw FullBackupArchive.InvalidBackupException("Backup is too large")
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}
