package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.qa.LibraryFiles
import com.example.qa.LocalDataSync
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Files system (owner order 25 Dec 2026): manifest list, full
// download import, delta update (sirf badla hissa), ghalat delta
// par purana data mehfooz, starter import par library rows preserve.
@RunWith(RobolectricTestRunner::class)
class LibraryFilesTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun file(version: Int, entries: Int) = LibraryFiles.LibraryFile(
        id = "namaz-qa",
        title = "Namaz Sawalat",
        description = "Namaz ke sawalat/jawabat",
        version = version,
        bytes = 1000,
        sha256 = "a".repeat(64),
        url = "https://example.com/namaz-v$version.json.gz",
        entries = entries
    )

    private fun qaJson(ids: List<String>, answerSuffix: String = ""): String {
        val rows = ids.joinToString(",") { id ->
            """{"id":"$id","question":"Sawal $id?","answer":"Jawab $id$answerSuffix",""" +
                """"reference":"Test Kitab, safha 1","category":"Namaz","keywords":["namaz"]}"""
        }
        return """{"kind":"library","fileId":"namaz-qa","qa":[$rows]}"""
    }

    @Test
    fun `manifest parse - starter bundled pehle, library file baad mein`() {
        val manifest = """
            {"version":14,"files":{"starter":{
              "url":"https://example.com/starter-v14.json.gz",
              "sha256":"${"b".repeat(64)}","bytes":3478688,
              "entries":{"qa":2220,"notes":1553,"books":4276}}},
             "library":[{"id":"namaz-qa","title":"Namaz Sawalat",
              "description":"Namaz ke sawalat","version":2,
              "url":"https://example.com/namaz-v2.json.gz",
              "sha256":"${"a".repeat(64)}","bytes":972,"entries":50,
              "important":true,
              "delta":{"fromVersion":1,
                "url":"https://example.com/namaz-delta.json.gz",
                "sha256":"${"c".repeat(64)}","bytes":228}}]}
        """.trimIndent()
        val files = LibraryFiles.parseLibrary(manifest)
        assertEquals(2, files.size)
        assertEquals("starter", files[0].id)
        assertTrue(files[0].bundled)
        assertEquals(2220 + 1553 + 4276, files[0].entries)
        assertEquals("namaz-qa", files[1].id)
        assertEquals(2, files[1].version)
        assertTrue(files[1].important)
        assertEquals(1, files[1].deltaFromVersion)
        assertEquals(228, files[1].deltaBytes)
    }

    @Test
    fun `manifest parse - ghalat library entry reject, sahi rehti hai`() {
        val manifest = """
            {"version":14,"files":{},"library":[
              {"id":"Bad ID!","title":"X","version":1,
               "url":"https://example.com/x.gz",
               "sha256":"${"a".repeat(64)}","bytes":10,"entries":1},
              {"id":"http-file","title":"X","version":1,
               "url":"http://example.com/x.gz",
               "sha256":"${"a".repeat(64)}","bytes":10,"entries":1},
              {"id":"ok-file","title":"Theek File","version":1,
               "url":"https://example.com/ok.gz",
               "sha256":"${"a".repeat(64)}","bytes":10,"entries":1}]}
        """.trimIndent()
        val files = LibraryFiles.parseLibrary(manifest)
        assertEquals(listOf("ok-file"), files.map { it.id })
    }

    @Test
    fun `row state - download, downloaded, update`() {
        assertEquals(
            LibraryFiles.FileState.NOT_DOWNLOADED,
            LibraryFiles.rowState(file(2, 50), installed = 0)
        )
        assertEquals(
            LibraryFiles.FileState.DOWNLOADED,
            LibraryFiles.rowState(file(2, 50), installed = 2)
        )
        assertEquals(
            LibraryFiles.FileState.UPDATE_AVAILABLE,
            LibraryFiles.rowState(file(2, 50), installed = 1)
        )
    }

    @Test
    fun `full import phir delta update - sirf badla hissa lagta hai`() = runBlocking {
        val v1 = file(version = 1, entries = 3)
        assertTrue(LibraryFiles.importFullFile(db, v1, qaJson(listOf("a", "b", "c"))))
        assertEquals(3, db.localQaDao().countByIdPrefix("lib:namaz-qa:"))
        assertNotNull(db.localQaDao().getById("lib:namaz-qa:a"))

        // v2 delta: a badla, c hata, d naya — kul phir 3.
        val delta = """
            {"kind":"delta","fileId":"namaz-qa","fromVersion":1,"toVersion":2,
             "upserts":[
               {"id":"a","question":"Sawal a?","answer":"Badla jawab",
                "reference":"Test Kitab, safha 1","category":"Namaz","keywords":["namaz"]},
               {"id":"d","question":"Sawal d?","answer":"Jawab d",
                "reference":"Test Kitab, safha 2","category":"Namaz","keywords":["namaz"]}],
             "deletes":["c"]}
        """.trimIndent()
        val v2 = file(version = 2, entries = 3)
        assertTrue(LibraryFiles.importDelta(db, v2, delta))
        assertEquals(3, db.localQaDao().countByIdPrefix("lib:namaz-qa:"))
        assertEquals("Badla jawab", db.localQaDao().getById("lib:namaz-qa:a")?.answer)
        assertEquals(null, db.localQaDao().getById("lib:namaz-qa:c"))
        assertNotNull(db.localQaDao().getById("lib:namaz-qa:d"))
        // b waisa ka waisa raha.
        assertEquals("Jawab b", db.localQaDao().getById("lib:namaz-qa:b")?.answer)
    }

    @Test
    fun `ghalat delta reject - purana data waisa hi rehta hai`() = runBlocking {
        val v1 = file(version = 1, entries = 2)
        assertTrue(LibraryFiles.importFullFile(db, v1, qaJson(listOf("a", "b"))))
        // Delta kehta hai kul 5 entries hongi, lekin natija 2 banta hai.
        val badDelta = """
            {"kind":"delta","fileId":"namaz-qa","fromVersion":1,"toVersion":2,
             "upserts":[],"deletes":[]}
        """.trimIndent()
        assertFalse(LibraryFiles.importDelta(db, file(version = 2, entries = 5), badDelta))
        assertEquals(2, db.localQaDao().countByIdPrefix("lib:namaz-qa:"))
        assertEquals("Jawab a", db.localQaDao().getById("lib:namaz-qa:a")?.answer)
    }

    @Test
    fun `full import count mismatch reject`() = runBlocking {
        val v1 = file(version = 1, entries = 5)
        assertFalse(LibraryFiles.importFullFile(db, v1, qaJson(listOf("a", "b"))))
        assertEquals(0, db.localQaDao().countByIdPrefix("lib:namaz-qa:"))
    }

    @Test
    fun `starter import library rows preserve karta hai`() = runBlocking {
        val v1 = file(version = 1, entries = 2)
        assertTrue(LibraryFiles.importFullFile(db, v1, qaJson(listOf("a", "b"))))
        val starterJson = """
            {"qa":[{"id":"s1","question":"Sawal?","answer":"Jawab",
                     "reference":"Kitab, safha 1","category":"Madani Muzakra",
                     "keywords":["test"]}],
             "notes":[{"id":"n1","title":"Note","type":"notes"}],
             "books":[{"id":"bk1","title":"Book","type":"book"}]}
        """.trimIndent()
        val starterFile = LocalDataSync.ManifestFile(
            url = "https://example.com/starter.json.gz",
            sha256 = "d".repeat(64),
            bytes = 100,
            version = 15,
            qaCount = 1,
            notesCount = 1,
            booksCount = 1
        )
        assertTrue(LocalDataSync.importStarterData(db, starterJson, starterFile))
        // Library rows starter update ke baad bhi maujood.
        assertEquals(2, db.localQaDao().countByIdPrefix("lib:namaz-qa:"))
        assertNotNull(db.localQaDao().getById("s1"))
        assertEquals(1, db.localBookDao().countByType("notes"))
        assertTrue(db.localBookDao().getNonNotes().any { it.id == "bk1" })
    }

    @Test
    fun `2 parallel download - teesri queue mein, chup chaap ignore nahi`() {
        val gate = LibraryFiles.DownloadGate()
        assertEquals(
            LibraryFiles.DownloadGate.Admission.STARTED, gate.admit("file-a")
        )
        assertEquals(
            LibraryFiles.DownloadGate.Admission.STARTED, gate.admit("file-b")
        )
        // 2 chal rahi hain: teesri/chothi queue mein, ignore nahi.
        assertEquals(
            LibraryFiles.DownloadGate.Admission.QUEUED, gate.admit("file-c")
        )
        assertEquals(
            LibraryFiles.DownloadGate.Admission.QUEUED, gate.admit("file-d")
        )
        assertEquals(2, gate.activeCount())
        assertEquals(listOf("file-c", "file-d"), gate.queuedIds())
        // Wohi file dobara dabaye to duplicate nahi banti.
        assertEquals(
            LibraryFiles.DownloadGate.Admission.ALREADY, gate.admit("file-a")
        )
        assertEquals(
            LibraryFiles.DownloadGate.Admission.ALREADY, gate.admit("file-c")
        )
    }

    @Test
    fun `queue auto-next - ek khatam ho to agli khud start, fail par bhi`() {
        val gate = LibraryFiles.DownloadGate()
        gate.admit("file-a")
        gate.admit("file-b")
        gate.admit("file-c")
        gate.admit("file-d")
        // a complete: c auto start (FIFO), active phir 2.
        assertEquals("file-c", gate.finish("file-a"))
        assertEquals(2, gate.activeCount())
        assertEquals(listOf("file-d"), gate.queuedIds())
        // b fail: d auto start, queue khaali.
        assertEquals("file-d", gate.finish("file-b"))
        assertEquals(2, gate.activeCount())
        assertEquals(emptyList<String>(), gate.queuedIds())
        // Queue khaali ho to kuch auto start nahi hota.
        assertEquals(null, gate.finish("file-c"))
        assertEquals(1, gate.activeCount())
        // Jagah hai to nayi file foran start.
        assertEquals(
            LibraryFiles.DownloadGate.Admission.STARTED, gate.admit("file-e")
        )
        assertEquals(2, gate.activeCount())
    }

    @Test
    fun `sha aur size format`() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            LibraryFiles.sha256Hex("abc".toByteArray())
        )
        assertEquals("972 B", LibraryFiles.formatSize(972))
        assertEquals("129 KB", LibraryFiles.formatSize(132251))
        assertEquals("3.3 MB", LibraryFiles.formatSize(3478688))
    }
}
