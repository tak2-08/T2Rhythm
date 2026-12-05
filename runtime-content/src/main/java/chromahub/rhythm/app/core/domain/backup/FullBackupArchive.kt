// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.core.domain.backup

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * One backup file for all personal app data.
 *
 * The archive is a zip of the app's own `files`, `databases` and `shared_prefs` directories plus a
 * trailing `manifest.json` that pins every entry's size and SHA-256. Device-bound state (installed
 * runtime modules, pending update downloads, folder permissions) and credentials, which live in
 * `no_backup` encrypted by a device key, are never written. Restoring is two-phased: [stage]
 * verifies the whole file into a private directory, [confirmPending] records the user's consent,
 * and [applyPending] swaps it in at the next process start, before preferences or databases are
 * opened. A verified but unconfirmed backup is discarded instead.
 */
object FullBackupArchive {
    const val FORMAT = "t2rhythm-full-backup"
    const val VERSION = 1
    const val EXTENSION = "t2backup"
    const val MIME = "application/octet-stream"
    const val PENDING_DIRECTORY = "t2-restore-pending"
    private const val MANIFEST = "manifest.json"
    private const val VERIFIED = "VERIFIED"
    private const val READY = "READY"
    private const val CLEARED = "CLEARED"
    private const val MAX_ENTRIES = 500_000
    private const val MAX_TOTAL_BYTES = 16L * 1024 * 1024 * 1024
    private const val MAX_MANIFEST_BYTES = 256 * 1024 * 1024

    val roots = listOf("files", "databases", "shared_prefs")

    private val excludedFiles = setOf(
        "runtime-trial", "verified-updates", "speech_models", "profileInstalled",
        "profileinstaller_profileWrittenFor_lastUpdateTime.dat",
    )
    private val excludedPreferences = setOf(
        "personal_archive", "native-update-lifecycle", "native-apk-upgrade-proof",
        "runtime-recovery-preservation", "app_updater_downloads", "cache_trim",
        "androidx.work.util.preferences", "WebViewChromiumPrefs", "backup_restore_state",
    )
    private val excludedDatabases = listOf("androidx.work.workdb", "archive_sync.db", "google_app_measurement")
    private val compressedExtensions = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "mp3", "mp4", "webm", "m4a", "ogg", "opus", "flac",
        "zip", "gz", "t2art", "enc",
    )

    class Manifest(
        val createdAt: Long,
        val appVersionCode: Long,
        val appVersionName: String,
        val entries: Map<String, Pair<Long, String>>,
    ) {
        val totalBytes: Long get() = entries.values.sumOf { it.first }
    }

    class InvalidBackupException(message: String) : IOException(message)

    /** Whether [relative] (`root/...`, '/'-separated) belongs in a backup. */
    fun includes(relative: String): Boolean {
        val parts = relative.split('/')
        if (parts.size < 2 || parts.size > 24 || parts.any { it.isEmpty() || it == "." || it == ".." || '\\' in it }) return false
        val root = parts[0]
        val name = parts.last()
        if (root !in roots) return false
        if (name.endsWith(".tmp") || name.endsWith(".lock") || ".pending-" in name) return false
        return when (root) {
            "files" -> parts[1] !in excludedFiles
            "shared_prefs" -> parts.size == 2 && name.endsWith(".xml") && name.removeSuffix(".xml") !in excludedPreferences
            else -> parts.size == 2 && !name.endsWith("-shm") && !name.endsWith("-journal") &&
                excludedDatabases.none { name.startsWith(it) }
        }
    }

    /** The included files under [dataDir], keyed by their archive path, in a stable order. */
    fun collect(dataDir: File): List<Pair<String, File>> = roots.flatMap { root ->
        val base = File(dataDir, root)
        if (!base.isDirectory) emptyList()
        else base.walkTopDown()
            .onEnter { directory -> directory == base || includes("$root/${directory.relativeTo(base).invariantSeparatorsPath}/x") }
            .filter { it.isFile }
            .map { "$root/${it.relativeTo(base).invariantSeparatorsPath}" to it }
            .filter { (relative, _) -> includes(relative) }
            .sortedBy { it.first }
            .toList()
    }

    /**
     * Writes every included file to [output]. A file that disappears or changes size while it is
     * read is written as it was read; a database is expected to have been checkpointed first.
     */
    fun write(
        dataDir: File,
        output: OutputStream,
        appVersionCode: Long,
        appVersionName: String,
        now: Long = System.currentTimeMillis(),
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Manifest {
        val files = collect(dataDir)
        val entries = linkedMapOf<String, Pair<Long, String>>()
        ZipOutputStream(output.buffered()).use { zip ->
            val buffer = ByteArray(64 * 1024)
            files.forEachIndexed { index, (relative, file) ->
                val stored = file.extension.lowercase() in compressedExtensions
                val entry = ZipEntry(relative).apply { time = file.lastModified() }
                if (stored) {
                    // STORED entries need size and CRC up front; media is already compressed, so a
                    // first streaming pass measures it instead of loading it into memory.
                    val crc = CRC32()
                    var measured = 0L
                    runCatching {
                        file.inputStream().use {
                            while (true) {
                                val read = it.read(buffer)
                                if (read < 0) break
                                crc.update(buffer, 0, read)
                                measured += read
                            }
                        }
                    }.getOrElse { return@forEachIndexed }
                    entry.method = ZipEntry.STORED
                    entry.size = measured
                    entry.compressedSize = measured
                    entry.crc = crc.value
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var size = 0L
                val input = runCatching { file.inputStream() }.getOrNull() ?: return@forEachIndexed
                zip.putNextEntry(entry)
                input.use {
                    while (true) {
                        val limit = if (stored) minOf(buffer.size.toLong(), entry.size - size).toInt() else buffer.size
                        if (limit <= 0) break
                        val read = it.read(buffer, 0, limit)
                        if (read < 0) break
                        digest.update(buffer, 0, read)
                        zip.write(buffer, 0, read)
                        size += read
                    }
                }
                if (stored && size != entry.size) throw IOException("${file.name} changed while it was backed up")
                zip.closeEntry()
                entries[relative] = size to digest.digest().hex()
                onProgress(index + 1, files.size)
            }
            val manifest = JSONObject()
                .put("format", FORMAT)
                .put("version", VERSION)
                .put("createdAt", now)
                .put("appVersionCode", appVersionCode)
                .put("appVersionName", appVersionName)
                .put("entries", JSONArray().apply {
                    entries.forEach { (path, value) ->
                        put(JSONObject().put("path", path).put("size", value.first).put("sha256", value.second))
                    }
                })
            zip.putNextEntry(ZipEntry(MANIFEST))
            zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return Manifest(now, appVersionCode, appVersionName, entries)
    }

    /** True when [header] starts like a zip file, which legacy JSON backups never do. */
    fun looksLikeArchive(header: ByteArray): Boolean =
        header.size >= 4 && header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte() &&
            header[2] == 3.toByte() && header[3] == 4.toByte()

    /**
     * Verifies [input] completely into `dataDir/t2-restore-pending`. Nothing outside that directory
     * changes; on any failure the directory is removed and the exception is rethrown.
     */
    fun stage(dataDir: File, input: InputStream, currentVersionCode: Long): Manifest {
        val pending = File(dataDir, PENDING_DIRECTORY)
        pending.deleteRecursively()
        check(pending.mkdirs()) { "Unable to prepare restore" }
        try {
            val seen = linkedMapOf<String, Pair<Long, String>>()
            var manifestJson: String? = null
            var total = 0L
            val buffer = ByteArray(64 * 1024)
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val name = entry.name
                    if (name == MANIFEST) {
                        if (manifestJson != null) throw InvalidBackupException("Duplicate manifest")
                        manifestJson = zip.readBounded(MAX_MANIFEST_BYTES).toString(Charsets.UTF_8)
                        continue
                    }
                    if (!includes(name) || name in seen) throw InvalidBackupException("Unexpected entry")
                    if (seen.size >= MAX_ENTRIES) throw InvalidBackupException("Too many entries")
                    val target = File(pending, name)
                    if (!target.canonicalPath.startsWith(pending.canonicalPath + File.separator)) throw InvalidBackupException("Unexpected entry")
                    target.parentFile!!.mkdirs()
                    val digest = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    target.outputStream().use { out ->
                        while (true) {
                            val read = zip.read(buffer)
                            if (read < 0) break
                            size += read
                            total += read
                            if (total > MAX_TOTAL_BYTES) throw InvalidBackupException("Backup is too large")
                            digest.update(buffer, 0, read)
                            out.write(buffer, 0, read)
                        }
                    }
                    seen[name] = size to digest.digest().hex()
                }
            }
            val manifest = parseManifest(manifestJson ?: throw InvalidBackupException("Not a T2Rhythm backup"))
            if (manifest.entries != seen) throw InvalidBackupException("Backup file is damaged")
            if (manifest.appVersionCode > currentVersionCode) throw NewerBackupException(manifest.appVersionName)
            File(pending, MANIFEST).writeText(manifestJson!!)
            File(pending, VERIFIED).writeText(manifest.createdAt.toString())
            return manifest
        } catch (error: Throwable) {
            pending.deleteRecursively()
            throw error
        }
    }

    class NewerBackupException(val versionName: String) : IOException("Backup was made by a newer app version ($versionName)")

    fun hasPending(dataDir: File): Boolean = File(File(dataDir, PENDING_DIRECTORY), READY).isFile

    /** Marks a verified staged backup as confirmed by the user; only then does [applyPending] use it. */
    fun confirmPending(dataDir: File) {
        val pending = File(dataDir, PENDING_DIRECTORY)
        check(File(pending, VERIFIED).isFile) { "No verified backup is waiting" }
        File(pending, READY).writeText("1")
    }

    fun cancelPending(dataDir: File) {
        File(dataDir, PENDING_DIRECTORY).deleteRecursively()
    }

    /**
     * Replaces the included app data with a staged backup. Safe to re-run after an interruption:
     * old data is cleared once (recorded by a marker), then staged files are moved in one by one.
     * Returns the staged manifest when a restore was applied.
     */
    fun applyPending(dataDir: File): Manifest? {
        val pending = File(dataDir, PENDING_DIRECTORY)
        if (!File(pending, READY).isFile) {
            if (pending.exists()) pending.deleteRecursively()
            return null
        }
        val manifest = parseManifest(File(pending, MANIFEST).readText())
        val cleared = File(pending, CLEARED)
        if (!cleared.exists()) {
            roots.forEach { root ->
                val base = File(dataDir, root)
                base.listFiles()?.forEach { child ->
                    val relative = "$root/${child.name}"
                    val databaseSidecar = root == "databases" && (child.name.endsWith("-shm") || child.name.endsWith("-journal") || child.name.endsWith("-wal")) &&
                        includes("$root/${child.name.removeSuffix("-shm").removeSuffix("-journal").removeSuffix("-wal")}")
                    val owned = if (child.isDirectory) includes("$relative/x") else includes(relative) || databaseSidecar
                    if (owned) child.deleteRecursively()
                }
            }
            cleared.writeText("1")
        }
        manifest.entries.keys.forEach { relative ->
            val source = File(pending, relative)
            if (!source.isFile) return@forEach // already moved by an interrupted earlier attempt
            val destination = File(dataDir, relative)
            destination.parentFile!!.mkdirs()
            if (destination.exists()) destination.delete()
            if (!source.renameTo(destination)) {
                source.copyTo(destination, overwrite = true)
                source.delete()
            }
        }
        pending.deleteRecursively()
        return manifest
    }

    fun parseManifest(json: String): Manifest {
        val root = try { JSONObject(json) } catch (error: Exception) { throw InvalidBackupException("Not a T2Rhythm backup") }
        if (root.optString("format") != FORMAT) throw InvalidBackupException("Not a T2Rhythm backup")
        if (root.optInt("version", -1) !in 1..VERSION) throw InvalidBackupException("Unsupported backup version")
        val array = root.getJSONArray("entries")
        if (array.length() > MAX_ENTRIES) throw InvalidBackupException("Too many entries")
        val entries = linkedMapOf<String, Pair<Long, String>>()
        for (index in 0 until array.length()) {
            val entry = array.getJSONObject(index)
            val path = entry.getString("path")
            val sha = entry.getString("sha256")
            if (!includes(path) || !sha.matches(Regex("[0-9a-f]{64}")) || entries.put(path, entry.getLong("size") to sha) != null)
                throw InvalidBackupException("Backup file is damaged")
        }
        return Manifest(root.getLong("createdAt"), root.getLong("appVersionCode"), root.optString("appVersionName"), entries)
    }

    private fun InputStream.readBounded(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = read(buffer)
            if (read < 0) break
            if (out.size() + read > limit) throw InvalidBackupException("Backup file is damaged")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
