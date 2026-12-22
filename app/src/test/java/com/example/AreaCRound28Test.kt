package com.example

import android.content.Context
import androidx.compose.ui.text.LinkAnnotation
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAction
import com.example.announcements.AnnouncementItem
import com.example.announcements.isPreservableHttpUrl
import com.example.announcements.isValidHttpUrlWithHost
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.LocalQaEntity
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.normalizeBookVolume
import com.example.data.local.normalizeKeywords
import com.example.data.local.stripArabicDiacritics
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.example.ui.MainViewModel
import com.example.ui.components.announcementDurationDaysFieldError
import com.example.ui.components.announcementInactiveDaysFieldError
import com.example.ui.components.bookSizeText
import com.example.ui.components.bookVolumeLabel
import com.example.ui.components.buildLinkifiedAnnouncementBody
import com.example.update.AppUpdateInfo
import com.example.update.AppUpdateManager
import com.example.update.UpdateSource
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

// Round 28 Area C regression tests (written, not run here;
// the linkify pattern and the search fold were verified
// case-by-case against java.util.regex / a fold simulation
// before this file was written).
@RunWith(RobolectricTestRunner::class)
class AreaCRound28Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        AppUpdateManager.setUpdateSourceOverrideForTest(null)
        db.close()
    }

    private fun linkUrls(body: String): List<String> {
        val linkified = buildLinkifiedAnnouncementBody(body)
        return linkified.getLinkAnnotations(0, linkified.length)
            .map { (it.item as LinkAnnotation.Url).url }
    }

    // F1: invisible/format characters and fullwidth
    // punctuation stop the linkify match instead of riding
    // inside the opened URL; legit URL characters and a
    // non-ASCII path survive whole.
    @Test
    fun announcementLinkifyInvisibleAndFullwidth() {
        val url = "https://example.com/x"
        // ZWNJ, ZWJ, soft hyphen, Arabic letter mark,
        // LRM, RLM, word joiner, combining grapheme joiner.
        for (mark in listOf(
            "\u200C", "\u200D", "\u00AD", "\u061C",
            "\u200E", "\u200F", "\u2060", "\u034F"
        )) {
            assertEquals(
                listOf(url),
                linkUrls("link $url${mark}agla")
            )
        }
        // Fullwidth punctuation/brackets: ，。？！；：）］｝｜＼＾、
        for (mark in listOf(
            "\uFF0C", "\u3002", "\uFF1F", "\uFF01", "\uFF1B",
            "\uFF1A", "\uFF09", "\uFF3D", "\uFF5D", "\uFF5C",
            "\uFF3C", "\uFF3E", "\u3001"
        )) {
            assertEquals(
                listOf(url),
                linkUrls("link $url${mark}agla")
            )
        }
        // R26/R27 regressions still hold.
        assertEquals(
            listOf("https://example.com:8080/x"),
            linkUrls("see https://example.com:8080/x end")
        )
        assertEquals(
            listOf("https://example.com/a:b"),
            linkUrls("see https://example.com/a:b end")
        )
        assertEquals(
            listOf("https://example.com/it's-here"),
            linkUrls("it's https://example.com/it's-here ok")
        )
        assertEquals(
            listOf(url), linkUrls("link $url\u060Cagla")
        )
        assertEquals(
            listOf(url), linkUrls("link $url\u00A0agla jumla")
        )
        assertEquals(
            listOf(url), linkUrls("[https://example.com/x]next")
        )
        assertEquals(
            listOf(
                "https://example.com/a-b_c~d%20e?q=1&r=2#frag"
            ),
            linkUrls(
                "go https://example.com/a-b_c~d%20e?q=1&r=2#frag end"
            )
        )
        // No blanket non-ASCII ban: an Urdu path stays
        // whole — opened in its percent-encoded form
        // (Round 40 Area C NEW9), never truncated.
        assertEquals(
            listOf("https://example.com/%D8%A7%D8%B1%D8%AF%D9%88"),
            linkUrls("go https://example.com/اردو end")
        )
    }

    // F2: empty userinfo and out-of-range ports are
    // rejected by the strict announcement validator (the
    // Ask-link rule); normal ports pass; http stays
    // rejected there but preserved (non-openable) in
    // storage, bad port and all.
    @Test
    fun announcementUrlValidatorUserinfoAndPort() {
        assertFalse(isValidHttpUrlWithHost("https://@example.com/x"))
        assertFalse(
            isValidHttpUrlWithHost("https://user@example.com/x")
        )
        assertFalse(isValidHttpUrlWithHost("https://example.com:0/x"))
        assertFalse(
            isValidHttpUrlWithHost("https://example.com:99999/x")
        )
        assertFalse(
            isValidHttpUrlWithHost("https://example.com:65536/x")
        )
        assertTrue(isValidHttpUrlWithHost("https://example.com:443/x"))
        assertTrue(
            isValidHttpUrlWithHost("https://example.com:8080/x")
        )
        assertTrue(
            isValidHttpUrlWithHost("https://example.com:65535/x")
        )
        assertTrue(isValidHttpUrlWithHost("https://example.com/x"))
        assertFalse(isValidHttpUrlWithHost("http://example.com/x"))
        // Preserved-but-non-openable storage rule unchanged.
        assertTrue(isPreservableHttpUrl("http://example.com:99999/x"))
        assertFalse(
            isValidHttpUrlWithHost("http://example.com:99999/x")
        )
    }

    // F3: ٱ/ؤ/ئ folds and ZWNJ removal converge the
    // Arabic and Urdu spellings on both sides, without
    // merging distinct words.
    @Test
    fun searchFoldArabicVariantsAndZwnj() {
        assertEquals(
            stripArabicDiacritics("الله"),
            stripArabicDiacritics("ٱللَّه")
        )
        assertEquals(
            stripArabicDiacritics("مسئلہ"),
            stripArabicDiacritics("مسألة")
        )
        assertEquals(
            stripArabicDiacritics("مومن"),
            stripArabicDiacritics("مؤمن")
        )
        assertEquals(
            stripArabicDiacritics("رئیس"),
            stripArabicDiacritics("رئيس")
        )
        // Distinct words stay distinct.
        assertFalse(
            stripArabicDiacritics("سائل") ==
                stripArabicDiacritics("سال")
        )
        assertFalse(
            stripArabicDiacritics("قائم") ==
                stripArabicDiacritics("قام")
        )
        // ZWNJ keyword normalizes to the plain joined form.
        assertEquals(
            normalizeKeywords(listOf("میخواهم")),
            normalizeKeywords(listOf("می‌خواهم"))
        )
        // Existing folds unbroken.
        assertEquals("کیہہیاااہ", stripArabicDiacritics("كيهةىأإآۃ"))
        assertEquals(
            stripArabicDiacritics("درود"),
            stripArabicDiacritics("دُرُود")
        )
    }

    // F3 (integration): keyword-only entries are found by
    // the Arabic/ZWNJ spellings and by the plain spellings.
    @Test
    fun searchFindsVariantAndZwnjKeywordEntries() {
        val entries = listOf(
            QaEntry(
                id = "allah1",
                question = "Pehla sawal",
                answer = "Jawab",
                keywords = listOf("الله", "نماز")
            ),
            QaEntry(
                id = "masala1",
                question = "Doosra sawal",
                answer = "Jawab",
                keywords = listOf("مسئلہ", "نماز")
            ),
            QaEntry(
                id = "zwnj1",
                question = "Teesra sawal",
                answer = "Jawab",
                keywords = listOf("می‌خواهم", "نماز")
            )
        )
        runBlocking {
            db.localQaDao().insertAll(
                entries.map { LocalQaEntity.fromQaEntry(it) }
            )
        }
        val repo = QaRepository(context, db)
        assertEquals(
            listOf("allah1"),
            runBlocking {
                repo.searchKeyword("ٱللَّه نماز")
            }.entries.map { it.id }
        )
        assertEquals(
            listOf("masala1"),
            runBlocking {
                repo.searchKeyword("مسألة نماز")
            }.entries.map { it.id }
        )
        assertEquals(
            listOf("zwnj1"),
            runBlocking {
                repo.searchKeyword("می‌خواهم نماز")
            }.entries.map { it.id }
        )
        assertEquals(
            listOf("zwnj1"),
            runBlocking {
                repo.searchKeyword("میخواهم نماز")
            }.entries.map { it.id }
        )
    }

    // F4: day-count fields validate honestly — 999 and 0
    // block with a plain error, 365 passes, blank duration
    // keeps the documented default.
    @Test
    fun scheduleDayCountValidation() {
        assertEquals(
            "Inactive days must be 365 or less.",
            announcementInactiveDaysFieldError("999")
        )
        assertEquals(
            "Inactive days must be at least 1.",
            announcementInactiveDaysFieldError("0")
        )
        assertEquals(
            "Inactive days must be at least 1.",
            announcementInactiveDaysFieldError("")
        )
        assertNull(announcementInactiveDaysFieldError("365"))
        assertNull(announcementInactiveDaysFieldError("3"))

        assertEquals(
            "Duration must be 365 days or less.",
            announcementDurationDaysFieldError("999")
        )
        assertEquals(
            "Duration must be at least 1 day.",
            announcementDurationDaysFieldError("0")
        )
        assertNull(announcementDurationDaysFieldError("365"))
        assertNull(announcementDurationDaysFieldError("7"))
        assertNull(announcementDurationDaysFieldError(""))
    }

    // F5: sub-1 MB and tiny byte sizes show honestly; a
    // prefixed decimal volume is judged whole (2.5 is no
    // volume anywhere, 2.0 is volume 2), never truncated.
    @Test
    fun bookSizeAndVolumeHelpers() {
        assertEquals(
            "512 KB",
            bookSizeText(BookEntry(sizeMB = 0.5, sizeBytes = 0L))
        )
        assertEquals(
            "1 KB",
            bookSizeText(BookEntry(sizeMB = 0.0, sizeBytes = 500L))
        )
        assertEquals(
            "2 KB",
            bookSizeText(BookEntry(sizeMB = 0.0, sizeBytes = 2048L))
        )
        assertEquals(
            "2.5 MB",
            bookSizeText(BookEntry(sizeMB = 2.5, sizeBytes = 0L))
        )
        assertEquals(
            "",
            bookSizeText(BookEntry(sizeMB = 0.0, sizeBytes = 0L))
        )

        assertNull(boundedBookVolumeNumber("Jild 2.5"))
        assertNull(boundedBookVolumeNumber("Volume 2.5"))
        assertNull(boundedBookVolumeNumber("جلد 2.5"))
        assertNull(boundedBookVolumeNumber("2.5"))
        assertEquals(2, boundedBookVolumeNumber("Jild 2.0"))
        assertEquals(2, boundedBookVolumeNumber("Jild 2"))
        assertNull(normalizeBookVolume("Jild 2.5"))
        assertEquals("2", normalizeBookVolume("Jild 2.0"))
        assertNull(bookVolumeLabel(BookEntry(volume = "Jild 2.5")))
        assertEquals(
            "Jild 2",
            bookVolumeLabel(BookEntry(volume = "Jild 2.0"))
        )
        // Sort path (title fallback) agrees.
        val books = BookRepository(context, db)
        assertNull(
            books.volumeNumber(
                BookEntry(title = "Bahar-e-Shariat Jild 2.5")
            )
        )
        assertEquals(
            2,
            books.volumeNumber(
                BookEntry(title = "Bahar-e-Shariat Jild 2")
            )
        )
    }

    // F6: an UPDATE announcement tap with no cached update
    // says what happened — already latest when the check
    // answered, could-not-check when it failed — instead
    // of closing silently.
    @Test
    fun updateAnnouncementTapFeedback() {
        val remote = AtomicReference<AppUpdateInfo?>(
            AppUpdateInfo(
                versionCode = 1,
                versionName = "1.0",
                downloadUrl = "https://example.com/app.apk",
                changelog = ""
            )
        )
        AppUpdateManager.setUpdateSourceOverrideForTest(
            object : UpdateSource {
                override suspend fun fetchLatestRelease():
                    AppUpdateInfo? = remote.get()
            }
        )
        val now = System.currentTimeMillis()
        val vm = MainViewModel(
            repository = DuroodRepository(
                localDb = db,
                firestore = FirebaseFirestore.getInstance(),
                auth = FirebaseAuth.getInstance(),
                appContext = context
            ),
            currentUserId = "r28_update_tap_user",
            fallbackDisplayName = "Amina",
            accountCreatedAtMillis = now - 86_400_000L,
            appContext = context
        )
        val store = androidx.lifecycle.ViewModelStore()
        store.put("r28_update_tap_vm", vm)
        // uiState is WhileSubscribed — without a
        // collector the statusMessage never emits
        // into uiState.value (same fix as
        // AreaARound11Test, commit b307098).
        val uiScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.Main
        )
        val uiCollector = uiScope.launch {
            vm.uiState.collect { }
        }
        try {
            val item = AnnouncementItem(
                id = "r28_update_ann",
                title = "Update available",
                body = "Tap to update.",
                buttonText = "Update",
                buttonAction = AnnouncementAction.UPDATE
            )
            vm.onAnnouncementActionClicked(item)
            awaitTrue("already-latest message") {
                vm.uiState.value.statusMessage ==
                    "You are already on the latest version."
            }

            remote.set(null)
            vm.onAnnouncementActionClicked(item)
            awaitTrue("could-not-check message") {
                vm.uiState.value.statusMessage ==
                    "Could not check for updates. Please try again."
            }
        } finally {
            uiCollector.cancel()
            store.clear()
        }
    }

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (condition()) return
            Thread.sleep(20L)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Timed out waiting for: $what", condition())
    }
}
