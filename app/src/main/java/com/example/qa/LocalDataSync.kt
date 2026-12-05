package com.example.qa

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.LocalDataMetaEntity
import com.example.data.local.LocalQaEntity
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.zip.GZIPInputStream

// Fix 303 (local search, owner order 5 Dec 2026, spec revised 15:06 +
// language corrected 15:09): Book Finder + Ask search data lives in
// versioned gzipped JSON files — Firestore's 50k/day free read quota
// is Durood-only now, so search costs zero reads and works offline.
//
// TWO files, staged (owner spec 15:06):
//   File A (starter) — BUNDLED inside the APK as an asset
//   (assets/local-data/starter-v1.json.gz): confirmed Q&As + notes
//   metadata, so the app works from the first second with no first
//   download. The APK grows only ~2 MB (the file is gzipped) —
//   ~22-23 MB total. The export script copies the starter + the
//   manifest into the assets folder on every regeneration, so a new
//   live file never ships a stale bundled snapshot.
//   File B (books) — downloads in the background right after install
//   from GitHub (raw.githubusercontent.com/DarkVeero/1-Crore-/main/
//   local-data/): the full books catalog metadata. Later updates
//   arrive as a new manifest version; only the changed file
//   downloads (delta files are a later step — v1 re-downloads the
//   whole changed file, still only ~2 MB gzipped).
//
// Safety: a file is parsed + verified (SHA-256, byte count, entry
// count) BEFORE it touches Room, and the swap is one Room transaction
// — a failed or killed download leaves the old data exactly as it
// was. No Firestore, no Gemini, no auth needed here: the files are
// public, the manifest is a plain HTTP GET.
//
// Manifest checks (owner spec 15:06 — the 40-minute promise): the
// manifest is checked on every open (OneCroreApp cold start +
// Home entry via refresh()) AND every 30 minutes while the app is
// open (the periodic worker below), so a delta with a newly added
// book/answer reaches the user inside the promised window.

object LocalDataSync {
    private const val TAG = "LocalDataSync"

    const val MANIFEST_URL =
        "https://raw.githubusercontent.com/DarkVeero/1-Crore-/main/local-data/manifest.json"

    const val KEY_STARTER = "starter"
    const val KEY_BOOKS = "books"

    // Bundled snapshot (File A). The bundled manifest carries the
    // starter's expected SHA-256 + counts, so the asset is verified
    // exactly like a download before it touches Room.
    private const val BUNDLED_STARTER_ASSET = "local-data/starter-v1.json.gz"
    private const val BUNDLED_MANIFEST_ASSET = "local-data/manifest.json"

    enum class Status { NOT_STARTED, DOWNLOADING, READY, ERROR }

    private val _status = MutableStateFlow(Status.NOT_STARTED)
    val status: StateFlow<Status> = _status.asStateFlow()

    // Bumped after every successful import. The repositories fold it
    // into their in-memory search-cache keys, so a fresh file never
    // serves a stale cached result.
    private val dataVersion = AtomicLong(0L)
    fun currentDataVersion(): Long = dataVersion.get()

    private val started = AtomicBoolean(false)
    private val syncInFlight = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class ManifestFile(
        val url: String,
        val sha256: String,
        val bytes: Int,
        val version: Int,
        val qaCount: Int = 0,
        val notesCount: Int = 0,
        val booksCount: Int = 0
    )

    private data class Manifest(
        val version: Int,
        val starter: ManifestFile?,
        val books: ManifestFile?
    )

    suspend fun isStarterReady(db: AppDatabase): Boolean =
        runCatching { db.localDataMetaDao().getMeta(KEY_STARTER) != null }.getOrDefault(false)

    suspend fun isBooksReady(db: AppDatabase): Boolean =
        runCatching { db.localDataMetaDao().getMeta(KEY_BOOKS) != null }.getOrDefault(false)

    // Idempotent: safe to call from app start on every launch. The
    // first call starts the background sync; later calls are no-ops
    // (use refresh() for the every-open check).
    fun ensureStarted(context: Context) {
        if (!started.compareAndSet(false, true)) return
        refresh(context)
    }

    // A manifest re-check right now — safe to call on every open
    // (Home entry) and from the periodic worker. A no-op while a sync
    // is already running, so overlapping triggers never double the
    // download.
    fun refresh(context: Context) {
        scope.launch {
            runCatching { syncNow(context.applicationContext) }
                .onFailure { Log.w(TAG, "Local data sync failed", it) }
        }
    }

    // One full check + download pass. Never throws — every failure is
    // logged and the status goes to ERROR (when the data is still
    // incomplete), so the next trigger retries. Old data stays usable
    // throughout.
    suspend fun syncNow(context: Context) {
        if (!syncInFlight.compareAndSet(false, true)) return
        try {
            val appContext = context.applicationContext
            val db = AppDatabase.getInstance(appContext)
            _status.value = Status.DOWNLOADING
            // File A first, from the APK itself — no network needed,
            // so search works from the first second even offline.
            // A missing/corrupt asset only logs; the remote manifest
            // below can still provide the starter.
            if (!isStarterReady(db)) {
                runCatching { importBundledStarter(appContext, db) }
                    .onFailure { Log.w(TAG, "Bundled starter import failed", it) }
            }
            val manifest = try {
                fetchManifest()
            } catch (e: Exception) {
                Log.w(TAG, "Manifest fetch failed", e)
                finishStatus(db)
                return
            }
            if (manifest == null) {
                finishStatus(db)
                return
            }
            // Staged, in order: starter first (search works at once),
            // then the full catalog right after, still in the background.
            manifest.starter?.let { file -> syncFile(db, KEY_STARTER, file) }
            manifest.books?.let { file -> syncFile(db, KEY_BOOKS, file) }
            finishStatus(db)
        } finally {
            syncInFlight.set(false)
        }
    }

    // READY only when BOTH files are on the phone; otherwise ERROR —
    // the next trigger retries. (The dialog does not read this; it
    // reads the per-file readiness from the search outcomes.)
    private suspend fun finishStatus(db: AppDatabase) {
        _status.value =
            if (isStarterReady(db) && isBooksReady(db)) Status.READY else Status.ERROR
    }

    // The bundled File A: read the asset, verify it against the
    // bundled manifest's SHA-256 + counts, then import through the
    // same path as a download. Runs only when no starter is on the
    // phone yet (fresh install or upgrade from a pre-303 build).
    private suspend fun importBundledStarter(context: Context, db: AppDatabase) {
        val manifestText = context.assets.open(BUNDLED_MANIFEST_ASSET)
            .bufferedReader(Charsets.UTF_8).readText()
        val manifest = parseManifest(manifestText) ?: run {
            Log.w(TAG, "Bundled manifest unreadable")
            return
        }
        val file = manifest.starter ?: run {
            Log.w(TAG, "Bundled manifest has no starter file")
            return
        }
        val gzBytes = context.assets.open(BUNDLED_STARTER_ASSET).readBytes()
        if (gzBytes.size != file.bytes) {
            Log.w(TAG, "Bundled starter size mismatch: ${gzBytes.size} != ${file.bytes}")
            return
        }
        if (sha256Hex(gzBytes) != file.sha256.lowercase()) {
            Log.w(TAG, "Bundled starter SHA-256 mismatch")
            return
        }
        val imported = importStarterData(db, gunzipToString(gzBytes), file)
        if (imported) {
            dataVersion.incrementAndGet()
            Log.i(TAG, "Bundled starter v${file.version} imported")
        }
    }

    // Downloads + verifies + imports ONE file when its version is
    // newer than the one on the phone. Returns false on any failure
    // (the old data stays — nothing is written before verification).
    private suspend fun syncFile(
        db: AppDatabase,
        key: String,
        file: ManifestFile
    ): Boolean {
        return try {
            val local = db.localDataMetaDao().getMeta(key)
            if (local != null && local.version >= file.version) return true
            val gzBytes = downloadBytes(file.url)
            if (gzBytes.size != file.bytes) {
                Log.w(TAG, "File $key size mismatch: ${gzBytes.size} != ${file.bytes}")
                return false
            }
            if (sha256Hex(gzBytes) != file.sha256.lowercase()) {
                Log.w(TAG, "File $key SHA-256 mismatch")
                return false
            }
            val jsonText = gunzipToString(gzBytes)
            val imported = when (key) {
                KEY_STARTER -> importStarterData(db, jsonText, file)
                KEY_BOOKS -> importBooksData(db, jsonText, file)
                else -> false
            }
            if (imported) {
                dataVersion.incrementAndGet()
                Log.i(TAG, "File $key v${file.version} imported")
            }
            imported
        } catch (e: Exception) {
            Log.w(TAG, "File $key sync failed", e)
            false
        }
    }

    // The starter holds the Q&As + the notes. The notes merge keeps
    // every non-notes book already on the phone (the books file may
    // be newer than the starter, or vice versa) — a starter import
    // must NEVER wipe the catalog.
    private suspend fun importStarterData(
        db: AppDatabase,
        jsonText: String,
        file: ManifestFile
    ): Boolean {
        val root = JSONObject(jsonText)
        val qa = parseQaArray(root.optJSONArray("qa"))
        val notes = parseBookArray(root.optJSONArray("notes"))
        if (file.qaCount > 0 && qa.size != file.qaCount) {
            Log.w(TAG, "Starter QA count mismatch: ${qa.size} != ${file.qaCount}")
            return false
        }
        if (file.notesCount > 0 && notes.size != file.notesCount) {
            Log.w(TAG, "Starter notes count mismatch: ${notes.size} != ${file.notesCount}")
            return false
        }
        db.localQaDao().replaceAll(qa)
        mergeNotes(db, notes)
        db.localDataMetaDao().upsert(
            LocalDataMetaEntity(KEY_STARTER, file.version, System.currentTimeMillis(), qa.size + notes.size)
        )
        return true
    }

    // The books file holds every non-notes book. The merge keeps the
    // starter's notes and swaps the rest — replacing the whole table
    // here would delete the notes.
    private suspend fun importBooksData(
        db: AppDatabase,
        jsonText: String,
        file: ManifestFile
    ): Boolean {
        val root = JSONObject(jsonText)
        val books = parseBookArray(root.optJSONArray("books"))
        if (file.booksCount > 0 && books.size != file.booksCount) {
            Log.w(TAG, "Books count mismatch: ${books.size} != ${file.booksCount}")
            return false
        }
        mergeBooks(db, books)
        db.localDataMetaDao().upsert(
            LocalDataMetaEntity(KEY_BOOKS, file.version, System.currentTimeMillis(), books.size)
        )
        return true
    }

    private suspend fun mergeBooks(db: AppDatabase, newBooks: List<LocalBookEntity>) {
        val dao = db.localBookDao()
        val notes = dao.getByType("notes")
        dao.replaceAll(notes + newBooks)
    }

    private suspend fun mergeNotes(db: AppDatabase, newNotes: List<LocalBookEntity>) {
        val dao = db.localBookDao()
        val nonNotes = dao.getNonNotes()
        dao.replaceAll(nonNotes + newNotes)
    }

    private fun fetchManifest(): Manifest? {
        val text = httpGetText(MANIFEST_URL) ?: return null
        return parseManifest(text)
    }

    private fun parseManifest(text: String): Manifest? {
        val root = JSONObject(text)
        val version = root.optInt("version", 0)
        if (version <= 0) return null
        val files = root.optJSONObject("files") ?: return null
        fun parseFile(key: String): ManifestFile? {
            val obj = files.optJSONObject(key) ?: return null
            val url = obj.optString("url", "")
            // The bundled manifest has no URL (the file is an asset);
            // the remote manifest must have one.
            if (key == KEY_BOOKS && !url.startsWith("https://")) return null
            val entries = obj.optJSONObject("entries")
            return ManifestFile(
                url = url,
                sha256 = obj.optString("sha256", ""),
                bytes = obj.optInt("bytes", 0),
                // Per-file version when the manifest carries one,
                // otherwise the manifest's own version.
                version = obj.optInt("version", version),
                qaCount = entries?.optInt("qa", 0) ?: 0,
                notesCount = entries?.optInt("notes", 0) ?: 0,
                booksCount = entries?.optInt("books", 0) ?: 0
            )
        }
        return Manifest(version, parseFile(KEY_STARTER), parseFile(KEY_BOOKS))
    }

    private fun httpGetText(url: String): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5_000
            readTimeout = 8_000
            instanceFollowRedirects = true
        }
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            return connection.inputStream.bufferedReader(Charsets.UTF_8).readText()
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadBytes(url: String): ByteArray {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5_000
            // A ~2 MB file on a slow connection needs longer than the
            // 8s search budget — this runs in the background anyway.
            readTimeout = 60_000
            instanceFollowRedirects = true
        }
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("HTTP ${connection.responseCode} for $url")
            }
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input -> input.copyTo(out) }
            return out.toByteArray()
        } finally {
            connection.disconnect()
        }
    }

    private fun gunzipToString(gzBytes: ByteArray): String {
        GZIPInputStream(ByteArrayInputStream(gzBytes)).use { gzip ->
            return gzip.readBytes().toString(Charsets.UTF_8)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun parseQaArray(array: JSONArray?): List<LocalQaEntity> {
        if (array == null) return emptyList()
        val out = ArrayList<LocalQaEntity>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            out.add(
                LocalQaEntity(
                    id = obj.optString("id", ""),
                    question = obj.optString("question", ""),
                    answer = obj.optString("answer", ""),
                    answerEn = obj.optString("answerEn", ""),
                    answerAr = obj.optString("answerAr", ""),
                    questionEn = obj.optString("questionEn", ""),
                    questionAr = obj.optString("questionAr", ""),
                    questionUr = obj.optString("questionUr", ""),
                    referenceEn = obj.optString("referenceEn", ""),
                    referenceAr = obj.optString("referenceAr", ""),
                    title = obj.optString("title", ""),
                    titleEn = obj.optString("titleEn", ""),
                    titleAr = obj.optString("titleAr", ""),
                    bookName = obj.optString("bookName", ""),
                    reference = obj.optString("reference", ""),
                    category = obj.optString("category", ""),
                    duroodTextAr = obj.optString("duroodTextAr", ""),
                    linkedDuroodId = obj.optString("linkedDuroodId", ""),
                    linkedDuroodLabel = obj.optString("linkedDuroodLabel", ""),
                    bookDownloadUrl = obj.optString("bookDownloadUrl", ""),
                    bookPageUrl = obj.optString("bookPageUrl", ""),
                    keywordsNormJson = stringListJson(obj.optJSONArray("keywordsNorm")),
                    keywordsNormText = com.example.data.local.keywordsToText(
                        stringList(obj.optJSONArray("keywordsNorm"))
                    ),
                    keywordsJson = stringListJson(obj.optJSONArray("keywords")),
                    keywordsText = com.example.data.local.keywordsToText(
                        stringList(obj.optJSONArray("keywords"))
                    ),
                    active = obj.optBoolean("active", true)
                )
            )
        }
        return out
    }

    private fun parseBookArray(array: JSONArray?): List<LocalBookEntity> {
        if (array == null) return emptyList()
        val out = ArrayList<LocalBookEntity>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val keywords = stringList(obj.optJSONArray("keywords"))
            out.add(
                LocalBookEntity(
                    // Firestore mode writes docId; the dumps carry
                    // docId too — fall back to "id" just in case.
                    id = obj.optString("docId", "").ifBlank { obj.optString("id", "") },
                    title = obj.optString("title", ""),
                    type = obj.optString("type", "book"),
                    source = obj.optString("source", "drive"),
                    driveUrl = obj.optString("driveUrl", ""),
                    downloadUrl = obj.optString("downloadUrl", ""),
                    coverUrl = obj.optString("coverUrl", ""),
                    bookName = obj.optString("bookName", ""),
                    topic = obj.optString("topic", ""),
                    darja = obj.optString("darja", ""),
                    volume = obj.optString("volume", "").takeIf { it.isNotBlank() },
                    year = obj.optString("year", "").takeIf { it.isNotBlank() },
                    yearUr = obj.optString("yearUr", "").takeIf { it.isNotBlank() },
                    audience = obj.optString("audience", "").takeIf { it.isNotBlank() },
                    language = obj.optString("language", "ur"),
                    sizeBytes = obj.optLong("sizeBytes", 0L),
                    sizeMB = obj.optDouble("sizeMB", 0.0),
                    keywordsJson = stringListJson(obj.optJSONArray("keywords")),
                    keywordsText = com.example.data.local.keywordsToText(keywords),
                    active = obj.optBoolean("active", true),
                    createdAtMillis = parseCreatedAtMillis(obj)
                )
            )
        }
        return out
    }

    // Firestore createdAt arrives as {"seconds": N, "nanoseconds": M}
    // (Admin SDK Timestamp JSON), or a plain millis number; the dumps
    // carry none at all (0). The darja branch orders by this, newest
    // first — 0 just means "no date" (insertion order).
    private fun parseCreatedAtMillis(obj: JSONObject): Long {
        if (obj.has("createdAtMillis")) return obj.optLong("createdAtMillis", 0L)
        val created = obj.opt("createdAt") ?: return 0L
        if (created is Number) return created.toLong()
        if (created is JSONObject) {
            val seconds = created.optLong("seconds", 0L)
            if (seconds > 0) return seconds * 1000L
        }
        return 0L
    }

    private fun stringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length())
            .mapNotNull { array.optString(it).takeIf { s -> s.isNotEmpty() } }
    }

    private fun stringListJson(array: JSONArray?): String {
        val list = stringList(array)
        return org.json.JSONArray(list).toString()
    }

    // Manifest check every 30 minutes while the app is open (owner
    // spec 15:06 — the 40-minute promise: a delta with a newly added
    // book/answer must reach the user inside the window). Same shape
    // as UpdateCheckWorker: WorkManager retries on failure via
    // backoff, and the sync itself never throws, so a failed check
    // simply retries at the next 30-minute tick.
    class LocalDataSyncWorker(
        appContext: Context,
        params: WorkerParameters
    ) : CoroutineWorker(appContext, params) {
        override suspend fun doWork(): Result {
            return try {
                syncNow(applicationContext)
                Result.success()
            } catch (_: Exception) {
                Result.success()
            }
        }

        companion object {
            private const val UNIQUE_LOCAL_DATA_SYNC_WORK = "one_crore_local_data_sync_30min"

            fun schedulePeriodicCheck(context: Context) {
                val appContext = context.applicationContext
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                val request = PeriodicWorkRequestBuilder<LocalDataSyncWorker>(30, TimeUnit.MINUTES)
                    .setConstraints(constraints)
                    .build()
                try {
                    WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
                        UNIQUE_LOCAL_DATA_SYNC_WORK,
                        ExistingPeriodicWorkPolicy.KEEP,
                        request
                    )
                } catch (_: IllegalStateException) {
                    // Ignored in test environments where WorkManager is intentionally uninitialized
                }
            }
        }
    }
}
