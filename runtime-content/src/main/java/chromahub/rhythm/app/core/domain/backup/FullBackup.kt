// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.core.domain.backup

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Environment
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import chromahub.rhythm.app.BuildConfig
import chromahub.rhythm.app.features.local.data.metadata.PersonalArchive
import chromahub.rhythm.app.shared.data.model.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Android side of [FullBackupArchive]: one file in, one file out, for every kind of app data. */
object FullBackup {
    private const val TAG = "FullBackup"
    private const val RESTORED_MARKER = "t2-restored-backup"
    private const val AUTO_PREFIX = "T2Rhythm-auto-backup-"
    private const val KEEP_AUTOMATIC = 2
    private val lock = Mutex()

    fun fileName(prefix: String = "T2Rhythm-backup-"): String =
        prefix + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + "." + FullBackupArchive.EXTENSION

    /** Writes a complete backup to [output] and records it as the latest backup. */
    suspend fun create(context: Context, output: OutputStream, onProgress: (Int, Int) -> Unit = { _, _ -> }): FullBackupArchive.Manifest =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val app = context.applicationContext
                // Flush queued preference writes of the main settings file and fold database WALs
                // into their main files so the copy is self-consistent.
                AppSettings.getInstance(app).prefs.edit().commit()
                checkpointDatabases(app)
                output.use {
                    FullBackupArchive.write(app.dataDir, it, BuildConfig.VERSION_CODE.toLong(), BuildConfig.VERSION_NAME, onProgress = onProgress)
                }.also { AppSettings.getInstance(app).setLastBackupTimestamp(it.createdAt) }
            }
        }

    suspend fun create(context: Context, destination: Uri): FullBackupArchive.Manifest {
        val output = runCatching { context.contentResolver.openOutputStream(destination, "wt") }.getOrNull()
            ?: context.contentResolver.openOutputStream(destination)
            ?: error("Unable to open backup destination")
        return create(context, output).also { AppSettings.getInstance(context).setBackupLocation(destination.toString()) }
    }

    /** Verifies [source] completely and keeps it ready to replace app data at the next start. */
    suspend fun stage(context: Context, source: Uri): FullBackupArchive.Manifest = withContext(Dispatchers.IO) {
        lock.withLock {
            val input = context.contentResolver.openInputStream(source) ?: error("Unable to read backup")
            input.use { FullBackupArchive.stage(context.applicationContext.dataDir, it, BuildConfig.VERSION_CODE.toLong()) }
        }
    }

    fun cancelStaged(context: Context) = FullBackupArchive.cancelPending(context.applicationContext.dataDir)

    fun confirmStaged(context: Context) = FullBackupArchive.confirmPending(context.applicationContext.dataDir)

    /** Reads the first bytes of [source] to tell a full backup from a legacy JSON settings backup. */
    suspend fun isArchive(context: Context, source: Uri): Boolean = withContext(Dispatchers.IO) {
        context.contentResolver.openInputStream(source)?.use { input ->
            val header = ByteArray(4)
            var read = 0
            while (read < 4) { val n = input.read(header, read, 4 - read); if (n < 0) break; read += n }
            FullBackupArchive.looksLikeArchive(header)
        } ?: false
    }

    /**
     * Called first thing at process start. Swaps in a staged backup before any preference file or
     * database is opened, and leaves a marker so setup can skip straight to permissions.
     */
    fun applyPendingAtStartup(context: Context) {
        val dataDir = context.dataDir
        if (!File(dataDir, FullBackupArchive.PENDING_DIRECTORY).exists()) return
        // Only the main process may swap data; helper processes start while the app is running.
        val process = if (android.os.Build.VERSION.SDK_INT >= 28) android.app.Application.getProcessName()
            else runCatching { File("/proc/self/cmdline").readText().trimEnd('\u0000') }.getOrDefault("")
        if (process != context.packageName) return
        try {
            val manifest = FullBackupArchive.applyPending(dataDir) ?: return
            File(context.noBackupFilesDir, RESTORED_MARKER).writeText(manifest.createdAt.toString())
            Log.i(TAG, "Restored backup from ${manifest.createdAt} (${manifest.entries.size} files)")
        } catch (error: Exception) {
            Log.e(TAG, "Unable to apply staged backup", error)
        }
    }

    /** True after a restore until setup has finished once. */
    fun wasJustRestored(context: Context): Boolean = File(context.noBackupFilesDir, RESTORED_MARKER).isFile

    fun markRestored(context: Context) {
        File(context.noBackupFilesDir, RESTORED_MARKER).writeText(System.currentTimeMillis().toString())
    }

    fun clearRestoredMarker(context: Context) {
        File(context.noBackupFilesDir, RESTORED_MARKER).delete()
    }

    /** Restarts the app so a staged restore is applied by a fresh process. */
    fun restart(activity: Activity?, context: Context) {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val restart = Intent.makeRestartActivityTask(intent?.component)
        context.startActivity(restart)
        activity?.finish()
        Runtime.getRuntime().exit(0)
    }

    /**
     * Writes an automatic backup into the backup folder (the chosen folder, or
     * Documents/RhythmBackups/T2Rhythm) and keeps the newest [KEEP_AUTOMATIC].
     */
    suspend fun writeAutomatic(context: Context): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val name = fileName(AUTO_PREFIX)
        val tree = PersonalArchive(app).tree?.let(Uri::parse)?.let { DocumentFile.fromTreeUri(app, it) }
        if (tree != null && tree.canWrite()) {
            val folder = tree.findFile("T2Rhythm")?.takeIf { it.isDirectory } ?: tree.createDirectory("T2Rhythm") ?: tree
            val partial = folder.createFile(FullBackupArchive.MIME, "$name.partial") ?: error("Unable to create backup file")
            try {
                create(app, app.contentResolver.openOutputStream(partial.uri) ?: error("Unable to open backup file"))
                check(partial.renameTo(name))
            } catch (error: Exception) {
                partial.delete(); throw error
            }
            folder.listFiles()
                .filter { it.name?.startsWith(AUTO_PREFIX) == true && it.name?.endsWith(".${FullBackupArchive.EXTENSION}") == true }
                .sortedByDescending { it.name }
                .drop(KEEP_AUTOMATIC)
                .forEach { it.delete() }
            folder.uri.toString()
        } else {
            val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "RhythmBackups/T2Rhythm")
            check(folder.isDirectory || folder.mkdirs()) { "Select a writable backup folder" }
            val partial = File(folder, "$name.partial")
            try {
                create(app, partial.outputStream())
                check(partial.renameTo(File(folder, name)))
            } catch (error: Exception) {
                partial.delete(); throw error
            }
            folder.listFiles { file -> file.name.startsWith(AUTO_PREFIX) && file.name.endsWith(".${FullBackupArchive.EXTENSION}") }
                ?.sortedByDescending { it.name }
                ?.drop(KEEP_AUTOMATIC)
                ?.forEach { it.delete() }
            "Documents/RhythmBackups/T2Rhythm/$name"
        }
    }

    /**
     * Finds the newest full backup inside a chosen folder (searching the folder itself and a
     * `T2Rhythm` subfolder), so restoring by folder needs no second choice.
     */
    fun newestArchiveIn(context: Context, tree: Uri): DocumentFile? {
        val root = DocumentFile.fromTreeUri(context, tree) ?: return null
        return listOfNotNull(root, root.findFile("T2Rhythm"))
            .flatMap { it.listFiles().toList() }
            .filter { it.isFile && it.name?.endsWith(".${FullBackupArchive.EXTENSION}") == true }
            .maxByOrNull { it.lastModified() }
    }

    private fun checkpointDatabases(context: Context) {
        File(context.dataDir, "databases").listFiles()?.forEach { file ->
            if (!file.isFile || !FullBackupArchive.includes("databases/${file.name}") || file.name.endsWith("-wal")) return@forEach
            // Only write-ahead-log databases need folding, and opening them in WAL mode keeps their
            // journal mode unchanged. Other databases are copied as they are.
            if ((File(file.path + "-wal").takeIf { it.isFile }?.length() ?: 0L) == 0L) return@forEach
            val header = runCatching { file.inputStream().use { input -> ByteArray(16).also { input.read(it) } } }.getOrNull() ?: return@forEach
            if (String(header, Charsets.US_ASCII) != "SQLite format 3\u0000") return@forEach
            runCatching {
                SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING).use { database ->
                    database.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                }
            }.onFailure { Log.w(TAG, "Checkpoint skipped for ${file.name}", it) }
        }
    }
}
