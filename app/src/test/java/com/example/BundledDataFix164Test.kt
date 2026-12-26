package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.qa.LocalDataSync
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Fix 164 (owner order 23 Dec 2026): Durood + books/Q&A
 * bundled inside the APK — no download wait on first open
 * (Shahzaib's phone sat on "Durood are downloading").
 * Future updates auto-download on open with a top
 * progress bar (files + percent).
 */
@RunWith(RobolectricTestRunner::class)
class BundledDataFix164Test {

    private val context: Context =
        ApplicationProvider.getApplicationContext()

    @Test
    fun bundledStarterV14Whole() {
        val text = context.assets
            .open("local-data/starter-v14.json")
            .bufferedReader().use { it.readText() }
        val root = JSONObject(text)
        assertEquals(14, root.optInt("version"))
        assertEquals(2_220, LocalDataSync.parseQaArray(root.optJSONArray("qa")).size)
        assertEquals(1_553, LocalDataSync.parseBookArray(root.optJSONArray("notes")).size)
        assertEquals(4_276, LocalDataSync.parseBookArray(root.optJSONArray("books")).size)
    }

    @Test
    fun bundledDuroodV8Whole() {
        val text = context.assets
            .open("local-data/durood-v8.json")
            .bufferedReader().use { it.readText() }
        val root = JSONObject(text)
        assertEquals(8, root.optInt("version"))
        assertEquals(154, root.optJSONArray("durood")?.length())
    }

    @Test
    fun bundledManifestListsBoth() {
        val text = context.assets
            .open("local-data/manifest.json")
            .bufferedReader().use { it.readText() }
        val manifest = LocalDataSync.parseManifest(text)
        assertTrue(manifest?.starter != null)
        assertTrue(manifest?.durood != null)
        assertEquals(14, manifest?.starter?.version)
        assertEquals(8, manifest?.durood?.version)
        assertEquals(154, manifest?.durood?.duroodCount)
    }

    @Test
    fun progressPercentMath() {
        val p = LocalDataSync.DownloadProgress(
            active = true, label = "Durood",
            filesDone = 1, filesTotal = 2,
            bytesDone = 50L, bytesTotal = 200L
        )
        assertEquals(25, p.percent)
        assertEquals(
            0,
            LocalDataSync.DownloadProgress().percent
        )
        assertEquals(
            "Durood",
            LocalDataSync.downloadLabel(LocalDataSync.KEY_DUROOD)
        )
    }
}
