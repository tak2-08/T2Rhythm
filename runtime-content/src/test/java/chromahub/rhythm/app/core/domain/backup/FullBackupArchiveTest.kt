// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.core.domain.backup

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class FullBackupArchiveTest {
    @get:Rule val temp = TemporaryFolder()

    private fun File.put(relative: String, text: String) = File(this, relative).apply { parentFile.mkdirs(); writeText(text) }

    private fun sampleData(): File = temp.newFolder("source").apply {
        put("shared_prefs/rhythm_preferences.xml", "<map><boolean name=\"onboarding_completed\" value=\"true\"/></map>")
        put("shared_prefs/personal_archive.xml", "<map><string name=\"tree\">content://old</string></map>")
        put("shared_prefs/native-update-lifecycle.xml", "<map/>")
        put("databases/rhythm_database", "SQLite format 3 playlists")
        put("databases/rhythm_database-wal", "wal")
        put("databases/rhythm_database-shm", "shm")
        put("databases/androidx.work.workdb", "work")
        put("databases/listening_ledger.db", "ledger")
        put("files/listening_history/2026-11.jsonl", "{\"song\":1}")
        put("files/music_metadata/images/a.jpg", "jpeg-bytes")
        put("files/music_metadata/records/b.json", "{}")
        put("files/playback_history.json", "[]")
        put("files/verified-updates/update.apk", "apk")
        put("files/runtime-trial/x", "x")
        put("files/music_metadata/records/c.json.tmp", "partial")
        put("no_backup/music_ai/connections.enc", "secret")
    }

    private fun archive(source: File, version: Long = 10): ByteArray =
        ByteArrayOutputStream().also { FullBackupArchive.write(source, it, version, "1.0", now = 1234L) }.toByteArray()

    @Test fun `backup keeps personal data and leaves device state and secrets out`() {
        val names = ZipInputStream(archive(sampleData()).inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.map { it.name }.toList()
        }
        assertEquals("manifest.json", names.last())
        assertTrue(names.containsAll(listOf(
            "shared_prefs/rhythm_preferences.xml", "databases/rhythm_database", "databases/rhythm_database-wal",
            "databases/listening_ledger.db", "files/listening_history/2026-11.jsonl", "files/music_metadata/images/a.jpg",
            "files/music_metadata/records/b.json", "files/playback_history.json",
        )))
        listOf("personal_archive", "native-update-lifecycle", "-shm", "workdb", "verified-updates", "runtime-trial", ".tmp", "no_backup", "music_ai")
            .forEach { excluded -> assertTrue(excluded, names.none { excluded in it }) }
    }

    @Test fun `restore replaces app data at the next start and keeps excluded state`() {
        val bytes = archive(sampleData())
        val target = temp.newFolder("target").apply {
            put("shared_prefs/rhythm_preferences.xml", "<map/>")
            put("shared_prefs/native-update-lifecycle.xml", "<map>keep</map>")
            put("databases/rhythm_database", "fresh install")
            put("databases/rhythm_database-shm", "stale shm")
            put("databases/androidx.work.workdb", "keep work")
            put("files/music_metadata/records/new.json", "{}")
            put("files/verified-updates/keep.apk", "keep")
        }
        val manifest = FullBackupArchive.stage(target, bytes.inputStream(), currentVersionCode = 10)
        assertEquals(1234L, manifest.createdAt)
        // Staging alone changes nothing, and an unconfirmed backup is never applied.
        assertFalse(FullBackupArchive.hasPending(target))
        assertEquals("<map/>", File(target, "shared_prefs/rhythm_preferences.xml").readText())
        FullBackupArchive.confirmPending(target)
        assertTrue(FullBackupArchive.hasPending(target))

        assertNotNull(FullBackupArchive.applyPending(target))
        assertFalse(FullBackupArchive.hasPending(target))
        assertTrue(File(target, "shared_prefs/rhythm_preferences.xml").readText().contains("onboarding_completed"))
        assertEquals("SQLite format 3 playlists", File(target, "databases/rhythm_database").readText())
        assertEquals("wal", File(target, "databases/rhythm_database-wal").readText())
        assertFalse(File(target, "databases/rhythm_database-shm").exists())
        assertFalse(File(target, "files/music_metadata/records/new.json").exists())
        assertEquals("{\"song\":1}", File(target, "files/listening_history/2026-11.jsonl").readText())
        assertEquals("<map>keep</map>", File(target, "shared_prefs/native-update-lifecycle.xml").readText())
        assertEquals("keep work", File(target, "databases/androidx.work.workdb").readText())
        assertEquals("keep", File(target, "files/verified-updates/keep.apk").readText())
        assertNull(FullBackupArchive.applyPending(target))
    }

    @Test fun `an interrupted apply resumes without deleting already restored files`() {
        val target = temp.newFolder("target")
        FullBackupArchive.stage(target, archive(sampleData()).inputStream(), 10)
        FullBackupArchive.confirmPending(target)
        val pending = File(target, FullBackupArchive.PENDING_DIRECTORY)
        // Simulate a crash after clearing and moving one file.
        File(pending, "CLEARED").writeText("1")
        File(target, "files").mkdirs()
        File(pending, "files/playback_history.json").renameTo(File(target, "files/playback_history.json"))
        FullBackupArchive.applyPending(target)
        assertEquals("[]", File(target, "files/playback_history.json").readText())
        assertEquals("ledger", File(target, "databases/listening_ledger.db").readText())
    }

    @Test fun `damaged foreign or newer backups are rejected without changing anything`() {
        val target = temp.newFolder("target").apply { put("shared_prefs/rhythm_preferences.xml", "mine") }
        val good = archive(sampleData())

        val tampered = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                ZipInputStream(good.inputStream()).use { input ->
                    generateSequence { input.nextEntry }.forEach { entry ->
                        val data = input.readBytes()
                        zip.putNextEntry(ZipEntry(entry.name))
                        zip.write(if (entry.name == "files/playback_history.json") "[1]".toByteArray() else data)
                        zip.closeEntry()
                    }
                }
            }
        }.toByteArray()
        assertThrows(FullBackupArchive.InvalidBackupException::class.java) { FullBackupArchive.stage(target, tampered.inputStream(), 10) }

        val escaping = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip -> zip.putNextEntry(ZipEntry("files/../../evil")); zip.write(1); zip.closeEntry() }
        }.toByteArray()
        assertThrows(FullBackupArchive.InvalidBackupException::class.java) { FullBackupArchive.stage(target, escaping.inputStream(), 10) }

        assertThrows(FullBackupArchive.InvalidBackupException::class.java) {
            FullBackupArchive.stage(target, "{\"preferences\":{}}".byteInputStream(), 10)
        }
        assertThrows(FullBackupArchive.NewerBackupException::class.java) { FullBackupArchive.stage(target, good.inputStream(), 9) }

        assertFalse(FullBackupArchive.hasPending(target))
        assertFalse(File(target, FullBackupArchive.PENDING_DIRECTORY).exists())
        assertEquals("mine", File(target, "shared_prefs/rhythm_preferences.xml").readText())
    }

    @Test fun `a verified backup the user did not confirm is discarded at the next start`() {
        val target = temp.newFolder("target").apply { put("shared_prefs/rhythm_preferences.xml", "mine") }
        FullBackupArchive.stage(target, archive(sampleData()).inputStream(), 10)
        assertNull(FullBackupArchive.applyPending(target))
        assertFalse(File(target, FullBackupArchive.PENDING_DIRECTORY).exists())
        assertEquals("mine", File(target, "shared_prefs/rhythm_preferences.xml").readText())
    }

    @Test fun `archive detection tells full backups from legacy json`() {
        assertTrue(FullBackupArchive.looksLikeArchive(archive(sampleData()).copyOf(4)))
        assertFalse(FullBackupArchive.looksLikeArchive("{\"p\"".toByteArray()))
    }
}
