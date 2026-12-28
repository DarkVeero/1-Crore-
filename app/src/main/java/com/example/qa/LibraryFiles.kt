package com.example.qa

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.room.withTransaction
import com.example.MainActivity
import com.example.R
import com.example.announcements.isValidHttpUrlWithHost
import com.example.data.local.AppDatabase
import com.example.data.local.LocalQaEntity
import com.example.safeGetInt
import com.example.safeGetString
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

// Files system (owner order 25 Dec 2026, approved plan):
// Ask popup ki khaali jagah mein saari data files ki list aati hai.
// List server manifest ("library" array) se aati hai, is liye future
// file bina app update show ho jati hai. Download SIRF user ke
// dabane par hota hai (purana auto-download Ask/books ke liye band);
// progress wahiin chalta hai; complete hotay hi us file ke
// sawalat/jawabat Ask search mein aa jate hain (local_qa rows,
// id prefix "lib:<fileId>:" — starter/durood rows se kabhi takraav
// nahi, aur starter import in rows ko preserve karta hai).
//
// Har file ka version hai. Ghalti fix ya mazeed add = server par
// naya version + ek chhota delta file (sirf badlay hue sawalat +
// hataye gaye ids). Update mein sirf delta download hota hai,
// poori file nahi. Delta na mile (purana version jump) to poori
// file download hoti hai. Har cheez SHA-256 + size + count se
// verify hoti hai aur Room transaction mein lagti hai — download
// ya update beech mein ruk jaye to purana version waisa hi chalta
// rehta hai. Bari ghalti par file "important" mark ho sakti hai:
// notification + Ask popup mein wazeh message.
//
// Nayi file/update par notification aata hai (ek version par ek
// dafa). Check app khulne par (LocalDataSync.syncNow) aur 30-minute
// periodic worker se hota hai. Durood Collection/Qasida is system
// se alag app file ke andar hi rehte hain (owner order).
object LibraryFiles {
    private const val TAG = "LibraryFiles"
    private const val PREFS = "one_crore_library_files"
    private const val CHANNEL_ID = "library_files"
    private const val MAX_FILE_BYTES = 16 * 1024 * 1024
    private const val MAX_MANIFEST_BYTES = 512 * 1024
    private const val MAX_DECOMPRESSED_BYTES = 96 * 1024 * 1024
    const val STARTER_ID = "starter"
    const val ID_PREFIX = "lib:"
    const val MAX_PARALLEL_DOWNLOADS = 2

    data class LibraryFile(
        val id: String,
        val title: String,
        val description: String,
        val version: Int,
        val bytes: Int,
        val sha256: String,
        val url: String,
        val entries: Int,
        val important: Boolean = false,
        val bundled: Boolean = false,
        val deltaFromVersion: Int = 0,
        val deltaUrl: String = "",
        val deltaBytes: Int = 0,
        val deltaSha256: String = ""
    )

    enum class FileState {
        NOT_DOWNLOADED, DOWNLOADED, UPDATE_AVAILABLE, DOWNLOADING, QUEUED, ERROR
    }

    // Owner order 26 Dec 2026: ek waqt mein 2 files parallel
    // download hon; teesri/chothi queue mein lagein aur jaisay hi
    // ek complete/fail ho, agli khud auto start ho jaye — user ko
    // dobara dabana na paray, chup chaap ignore kabhi nahi.
    internal class DownloadGate(private val maxParallel: Int = MAX_PARALLEL_DOWNLOADS) {
        enum class Admission { STARTED, QUEUED, ALREADY }

        private val active = mutableSetOf<String>()
        private val queue = ArrayDeque<String>()

        @Synchronized
        fun admit(fileId: String): Admission = when {
            fileId in active || fileId in queue -> Admission.ALREADY
            active.size < maxParallel -> {
                active += fileId
                Admission.STARTED
            }
            else -> {
                queue.addLast(fileId)
                Admission.QUEUED
            }
        }

        // Ek download khatam (complete ya fail): jagah khaali ho to
        // queue ki pehli file ko active karke us ka id wapas karo —
        // caller usay foran auto start karay. Warna null.
        @Synchronized
        fun finish(fileId: String): String? {
            active.remove(fileId)
            if (active.size >= maxParallel) return null
            val next = queue.pollFirst() ?: return null
            active += next
            return next
        }

        @Synchronized
        fun activeCount(): Int = active.size

        @Synchronized
        fun queuedIds(): List<String> = queue.toList()
    }

    // AK fix 3 (28 Dec 2026): queue race ka root. Pehle gate.admit()
    // aur pendingDownloads mein daalna do alag steps thay — beech
    // mein koi active download khatam ho jaye to finish() queued id
    // nikaal leta, lekin pending map mein us ka kaam abhi daala hi
    // nahi gaya hota tha: file kabhi start nahi hoti thi, gate mein
    // active slot bhi leak ho jata tha, aur row restart tak
    // "Queued" par atki rehti thi. Ab admit + pending register ek
    // hi lock ke andar hota hai, aur finish + pending nikaalna bhi
    // usi lock mein — queued file ya to foran STARTED hoti hai ya
    // finish() usay payload samait wapas karta hai, teesri surat
    // mumkin hi nahi. Agar kisi wajah se payload na mile to slot
    // leak karne ke bajaye agli queued file promote ho jati hai.
    internal class DownloadCoordinator<T>(
        maxParallel: Int = MAX_PARALLEL_DOWNLOADS
    ) {
        private val gate = DownloadGate(maxParallel)
        private val pending = mutableMapOf<String, T>()
        private val lock = Any()

        fun submit(fileId: String, payload: T): DownloadGate.Admission =
            synchronized(lock) {
                val admission = gate.admit(fileId)
                if (admission == DownloadGate.Admission.QUEUED) {
                    pending[fileId] = payload
                }
                admission
            }

        // Ek download khatam: agli queued file payload samait
        // wapas (caller foran start karay), warna null.
        fun finish(fileId: String): Pair<String, T>? = synchronized(lock) {
            var current = fileId
            var promoted: Pair<String, T>? = null
            var searching = true
            while (searching) {
                val nextId = gate.finish(current)
                if (nextId == null) {
                    searching = false
                } else {
                    val payload = pending.remove(nextId)
                    if (payload != null) {
                        promoted = nextId to payload
                        searching = false
                    } else {
                        // Payload ghayab (hona nahi chahiye): is
                        // phantom slot ko bhi khatam karke agli
                        // file promote karo, queue kabhi atki na
                        // rahe aur slot leak na ho.
                        current = nextId
                    }
                }
            }
            promoted
        }

        fun activeCount(): Int = gate.activeCount()

        fun queuedIds(): List<String> = gate.queuedIds()
    }

    data class FileRow(
        val file: LibraryFile,
        val installedVersion: Int,
        val state: FileState,
        val isNew: Boolean = false,
        val progressPercent: Int = 0,
        val progressBytesDone: Long = 0L,
        val progressBytesTotal: Long = 0L,
        val errorMessage: String? = null
    )

    private val _rows = MutableStateFlow<List<FileRow>>(emptyList())
    val rows: StateFlow<List<FileRow>> = _rows.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    // Important update jo abhi tak nahi liya gaya — Ask popup mein
    // wazeh message ke liye.
    private val _importantUpdate = MutableStateFlow<LibraryFile?>(null)
    val importantUpdate: StateFlow<LibraryFile?> = _importantUpdate.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // AK fix 3: gate + pending kaam ek coordinator mein, ek lock
    // ke saath — queue race ki jad yahi thi (upar tafseel).
    private val downloads =
        DownloadCoordinator<Pair<Context, LibraryFile>>()
    // Rows ki read-modify-write (progress callbacks, publish) ek
    // lock mein: parallel downloads ek doosray ki row update
    // overwrite na karein.
    private val rowsLock = Any()
    @Volatile private var lastFiles: List<LibraryFile> = emptyList()
    @Volatile private var bundledFilesCache: List<LibraryFile>? = null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun installedVersion(context: Context, fileId: String): Int =
        prefs(context).safeGetInt("installed_$fileId", 0)

    private fun rememberInstalled(context: Context, fileId: String, version: Int) {
        prefs(context).edit().putInt("installed_$fileId", version).apply()
    }

    internal fun rowState(file: LibraryFile, installed: Int): FileState = when {
        installed <= 0 -> FileState.NOT_DOWNLOADED
        installed >= file.version -> FileState.DOWNLOADED
        else -> FileState.UPDATE_AVAILABLE
    }

    // AK fix 1 (28 Dec 2026): offline fresh install par Files list
    // khaali aati thi — list sirf server manifest se banti thi aur
    // net na ho to koi row publish hi nahi hoti thi, halanke
    // bundled starter app ke andar maujood hai. Ab tartib ye hai:
    // server manifest, warna aakhri kamyab manifest ka cache,
    // warna APK ke andar wala bundled manifest. Is liye list kabhi
    // khaali nahi: kam az kam bundled starter ki row hamesha
    // dikhti hai.
    internal fun filesFromManifestTexts(
        vararg texts: String?
    ): List<LibraryFile> {
        for (text in texts) {
            if (text.isNullOrBlank()) continue
            val files = parseLibrary(text)
            if (files.isNotEmpty()) return files
        }
        return emptyList()
    }

    // Bundled starter phone par pehle se hai (APK ke andar), chahe
    // import abhi chal raha ho aur meta version 0 ho. Is liye
    // starter ka installed version kam az kam bundled version
    // mana jata hai: server par wohi version ho to "Downloaded",
    // naya version aa gaya ho to "Update", aur download karke
    // naya version lag chuka ho to wohi rehta hai.
    internal fun effectiveStarterInstalled(
        metaVersion: Int,
        bundledVersion: Int,
        manifestVersion: Int
    ): Int = maxOf(
        metaVersion.coerceAtLeast(0),
        minOf(bundledVersion.coerceAtLeast(0), manifestVersion.coerceAtLeast(0))
    )

    private fun bundledManifestText(context: Context): String? =
        runCatching {
            context.assets.open(LocalDataSync.BUNDLED_MANIFEST_ASSET)
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.onFailure { Log.w(TAG, "Bundled manifest read failed", it) }
            .getOrNull()

    private fun bundledFiles(context: Context): List<LibraryFile> {
        bundledFilesCache?.let { return it }
        val files = filesFromManifestTexts(bundledManifestText(context))
        if (files.isNotEmpty()) bundledFilesCache = files
        return files
    }

    private fun bundledStarterVersion(context: Context): Int =
        bundledFiles(context).firstOrNull { it.id == STARTER_ID }?.version ?: 0

    // Aakhri kamyab server manifest ka cache: net band ho to bhi
    // poori list (download ki hui files samait) waisi hi dikhti
    // hai jaisi aakhri dafa thi. Notification is cache se kabhi
    // nahi jata — woh sirf taza server manifest par hai.
    private const val MANIFEST_CACHE_FILE = "library-manifest-cache.json"

    private fun cachedManifestText(context: Context): String? =
        runCatching {
            val file = File(context.filesDir, MANIFEST_CACHE_FILE)
            if (!file.isFile || file.length() > MAX_MANIFEST_BYTES) {
                null
            } else {
                file.readText(Charsets.UTF_8)
            }
        }.getOrNull()

    private fun rememberManifest(context: Context, text: String) {
        runCatching {
            File(context.filesDir, MANIFEST_CACHE_FILE)
                .writeText(text, Charsets.UTF_8)
        }.onFailure { Log.w(TAG, "Manifest cache write failed", it) }
    }

    // Net ke baghair jo list dikhani hai: cache, warna bundled.
    private fun offlineFiles(context: Context): List<LibraryFile> =
        filesFromManifestTexts(
            cachedManifestText(context),
            bundledManifestText(context)
        )

    // ---- Manifest parsing -------------------------------------------

    internal fun parseLibrary(manifestText: String): List<LibraryFile> {
        if (!LocalDataSync.jsonDepthAcceptable(manifestText)) return emptyList()
        val root = runCatching { JSONObject(manifestText) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<LibraryFile>()
        // Bundled starter hamesha list mein pehle: "Downloaded" jab
        // phone par wahi version ho, warna Update (manual download).
        val filesObj = root.optJSONObject("files")
        val starterObj = filesObj?.optJSONObject("starter")
        if (starterObj != null) {
            val version = LocalDataSync.exactManifestInt(root, "version", 0) ?: 0
            val entriesObj = starterObj.optJSONObject("entries")
            val qa = entriesObj?.let { LocalDataSync.exactManifestInt(it, "qa", 0) } ?: 0
            val notes = entriesObj?.let { LocalDataSync.exactManifestInt(it, "notes", 0) } ?: 0
            val books = entriesObj?.let { LocalDataSync.exactManifestInt(it, "books", 0) } ?: 0
            out += LibraryFile(
                id = STARTER_ID,
                title = "Books, Notes & Answers",
                description = "$qa sawalat/jawabat, $notes notes, $books books",
                version = version,
                bytes = LocalDataSync.exactManifestInt(starterObj, "bytes", 0) ?: 0,
                sha256 = starterObj.optString("sha256"),
                url = starterObj.optString("url"),
                entries = qa + notes + books,
                bundled = true
            )
        }
        val library = root.optJSONArray("library") ?: return out
        val seenIds = mutableSetOf(STARTER_ID)
        for (i in 0 until library.length()) {
            val obj = library.optJSONObject(i) ?: continue
            val file = parseLibraryFile(obj) ?: continue
            if (!seenIds.add(file.id)) continue
            out += file
        }
        return out
    }

    private val ID_PATTERN = Regex("[a-z0-9][a-z0-9_-]{0,63}")

    internal fun parseLibraryFile(obj: JSONObject): LibraryFile? {
        val id = obj.optString("id").trim().lowercase(Locale.ROOT)
        if (!ID_PATTERN.matches(id)) return null
        val title = obj.optString("title").trim().take(120)
        if (title.isEmpty()) return null
        val version = LocalDataSync.exactManifestInt(obj, "version", 0) ?: return null
        val bytes = LocalDataSync.exactManifestInt(obj, "bytes", 0) ?: return null
        val entries = LocalDataSync.exactManifestInt(obj, "entries", 0) ?: return null
        val url = obj.optString("url").trim()
        val sha = obj.optString("sha256").trim().lowercase(Locale.ROOT)
        if (version <= 0 || bytes <= 0 || bytes > MAX_FILE_BYTES || entries <= 0) return null
        if (!isValidHttpUrlWithHost(url)) return null
        if (!Regex("[0-9a-f]{64}").matches(sha)) return null
        val delta = obj.optJSONObject("delta")
        var deltaFrom = 0
        var deltaUrl = ""
        var deltaBytes = 0
        var deltaSha = ""
        if (delta != null) {
            val from = LocalDataSync.exactManifestInt(delta, "fromVersion", 0) ?: 0
            val dUrl = delta.optString("url").trim()
            val dBytes = LocalDataSync.exactManifestInt(delta, "bytes", 0) ?: 0
            val dSha = delta.optString("sha256").trim().lowercase(Locale.ROOT)
            if (from > 0 && from < version && dBytes > 0 && dBytes <= MAX_FILE_BYTES &&
                isValidHttpUrlWithHost(dUrl) && Regex("[0-9a-f]{64}").matches(dSha)
            ) {
                deltaFrom = from
                deltaUrl = dUrl
                deltaBytes = dBytes
                deltaSha = dSha
            }
        }
        return LibraryFile(
            id = id,
            title = title,
            description = obj.optString("description").trim().take(240),
            version = version,
            bytes = bytes,
            sha256 = sha,
            url = url,
            entries = entries,
            important = obj.optBoolean("important", false),
            deltaFromVersion = deltaFrom,
            deltaUrl = deltaUrl,
            deltaBytes = deltaBytes,
            deltaSha256 = deltaSha
        )
    }

    // ---- List refresh + notifications -------------------------------

    fun refreshList(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            _loading.value = true
            try {
                // AK fix 1: net ka intezaar kiye baghair pehle
                // offline list (cache/bundled) dikha do taake
                // fresh install par bhi bundled starter ki
                // Downloaded row foran nazar aaye; server jawab
                // aate hi list taza ho jati hai.
                if (_rows.value.isEmpty()) {
                    val offline = offlineFiles(appContext)
                    if (offline.isNotEmpty()) publishRows(appContext, offline)
                }
                val text = httpGetText(LocalDataSync.MANIFEST_URL)
                val files = filesFromManifestTexts(text)
                if (files.isNotEmpty()) {
                    if (text != null) rememberManifest(appContext, text)
                    lastFiles = files
                    publishRows(appContext, files)
                    notifyNewOrUpdated(appContext, files)
                } else if (lastFiles.isNotEmpty()) {
                    publishRows(appContext, lastFiles)
                } else {
                    // Net nahi / manifest kharab: offline list hi
                    // rehti hai, khaali kabhi nahi.
                    val offline = offlineFiles(appContext)
                    if (offline.isNotEmpty()) publishRows(appContext, offline)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Library list refresh failed", e)
            } finally {
                _loading.value = false
            }
        }
    }

    // App khulne / periodic worker se: nayi file ya update ho to
    // notification (har version par sirf ek dafa). Pehli dafa
    // (naya install) purani files par notification nahi jata.
    fun checkAndNotify(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            try {
                val text = httpGetText(LocalDataSync.MANIFEST_URL)
                val files = filesFromManifestTexts(text)
                if (files.isEmpty()) {
                    // AK fix 1: offline ho to bhi list khaali na
                    // rahe (cache/bundled), lekin notification
                    // sirf taza server manifest par jata hai.
                    if (_rows.value.isEmpty()) {
                        val offline = offlineFiles(appContext)
                        if (offline.isNotEmpty()) {
                            publishRows(appContext, offline)
                        }
                    }
                    return@launch
                }
                if (text != null) rememberManifest(appContext, text)
                lastFiles = files
                publishRows(appContext, files)
                notifyNewOrUpdated(appContext, files)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Library check failed", e)
            }
        }
    }

    private suspend fun publishRows(context: Context, files: List<LibraryFile>) {
        val db = AppDatabase.getInstance(context)
        val starterLocal = db.localDataMetaDao().getMeta(LocalDataSync.KEY_STARTER)?.version ?: 0
        // AK fix 1: bundled starter app ke andar hai, is liye
        // import meta abhi 0 ho tab bhi row Downloaded/Update
        // dikhti hai, Download button nahi.
        val bundledVersion = bundledStarterVersion(context)
        // AK fix 3: rows ki tabdeeli ek lock mein taake parallel
        // progress update is publish se overwrite na ho.
        synchronized(rowsLock) {
            val current = _rows.value.associateBy { it.file.id }
            _rows.value = files.map { file ->
                val installed = if (file.id == STARTER_ID) {
                    effectiveStarterInstalled(starterLocal, bundledVersion, file.version)
                } else {
                    installedVersion(context, file.id)
                }
                val prev = current[file.id]
                if (prev != null && (prev.state == FileState.DOWNLOADING ||
                        prev.state == FileState.QUEUED || prev.state == FileState.ERROR)
                ) {
                    prev.copy(file = file, installedVersion = installed)
                } else {
                    FileRow(
                        file = file,
                        installedVersion = installed,
                        state = rowState(file, installed),
                        isNew = installed <= 0 && file.id != STARTER_ID &&
                            prefs(context).safeGetInt("notified_${file.id}", 0) >= file.version &&
                            prefs(context).getBoolean("seen_once", false)
                    )
                }
            }
        }
        _importantUpdate.value = files.firstOrNull { file ->
            file.important && file.id != STARTER_ID &&
                installedVersion(context, file.id) in 1 until file.version
        }
    }

    private fun notifyNewOrUpdated(context: Context, files: List<LibraryFile>) {
        val p = prefs(context)
        val firstCheck = !p.getBoolean("seen_once", false)
        val editor = p.edit()
        for (file in files) {
            if (file.id == STARTER_ID) continue
            val notified = p.safeGetInt("notified_${file.id}", 0)
            if (file.version <= notified) continue
            editor.putInt("notified_${file.id}", file.version)
            if (firstCheck) continue
            val installed = installedVersion(context, file.id)
            val isUpdate = installed > 0
            if (installed >= file.version) continue
            showNotification(
                context,
                notificationId = 7000 + (file.id.hashCode() and 0x3FF),
                title = if (isUpdate) "File update aa gaya" else "New file aa gayi",
                text = file.title
            )
        }
        editor.putBoolean("seen_once", true).apply()
    }

    private fun showNotification(context: Context, notificationId: Int, title: String, text: String) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "New files", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                context, notificationId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .build()
            manager.notify(notificationId, notification)
        }.onFailure { Log.w(TAG, "Library notification failed", it) }
    }

    // ---- Download / update ------------------------------------------

    fun download(context: Context, file: LibraryFile) {
        val appContext = context.applicationContext
        // AK fix 3: admit + pending register ek hi atomic step
        // hai (coordinator ke lock mein) — beech mein koi download
        // khatam ho jaye to bhi queued file ghayab nahi hoti.
        when (downloads.submit(file.id, appContext to file)) {
            DownloadGate.Admission.ALREADY -> return
            DownloadGate.Admission.QUEUED -> {
                updateRow(file.id) {
                    it.copy(
                        state = FileState.QUEUED, progressPercent = 0,
                        progressBytesDone = 0L, errorMessage = null
                    )
                }
            }
            DownloadGate.Admission.STARTED -> startDownload(appContext, file)
        }
    }

    private fun startDownload(appContext: Context, file: LibraryFile) {
        scope.launch {
            try {
                updateRow(file.id) {
                    it.copy(
                        state = FileState.DOWNLOADING, progressPercent = 0,
                        progressBytesDone = 0L, errorMessage = null
                    )
                }
                val ok = if (file.id == STARTER_ID) {
                    LocalDataSync.downloadStarterManually(appContext) { done, total ->
                        updateProgress(file.id, done, total)
                    }
                } else {
                    downloadLibraryFile(appContext, file) { done, total ->
                        updateProgress(file.id, done, total)
                    }
                }
                if (ok) {
                    if (file.id != STARTER_ID) rememberInstalled(appContext, file.id, file.version)
                    LocalDataSync.bumpDataVersion()
                }
                if (lastFiles.isNotEmpty()) publishRows(appContext, lastFiles)
                updateRow(file.id) {
                    if (ok) {
                        it.copy(
                            state = FileState.DOWNLOADED,
                            installedVersion = file.version,
                            progressPercent = 100, errorMessage = null
                        )
                    } else {
                        it.copy(
                            state = FileState.ERROR,
                            errorMessage = "Download nahi ho saka. Net check karke dobara try karein."
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Library download failed", e)
                updateRow(file.id) {
                    it.copy(
                        state = FileState.ERROR,
                        errorMessage = "Download nahi ho saka. Net check karke dobara try karein."
                    )
                }
            } finally {
                // Complete ho ya fail: jagah khaali, queue ki agli
                // file khud auto start — fail wali Retry par rukti
                // hai, queue aage barhti rehti hai. AK fix 3:
                // finish + pending nikaalna bhi ek atomic step
                // hai, is liye promoted file hamesha payload
                // samait milti hai aur slot leak nahi hota.
                val next = downloads.finish(file.id)
                if (next != null) {
                    startDownload(next.second.first, next.second.second)
                }
            }
        }
    }

    private fun updateRow(fileId: String, transform: (FileRow) -> FileRow) {
        // AK fix 3: parallel downloads ke progress callbacks ek
        // doosray ki row tabdeeli overwrite na karein.
        synchronized(rowsLock) {
            _rows.value = _rows.value.map {
                if (it.file.id == fileId) transform(it) else it
            }
        }
    }

    private fun updateProgress(fileId: String, done: Long, total: Long) {
        updateRow(fileId) {
            it.copy(
                progressBytesDone = done,
                progressBytesTotal = total,
                progressPercent = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0
            )
        }
    }

    // Delta mumkin ho to pehle sirf delta, warna poori file. Dono
    // surat mein verify pehle, transaction baad mein — purana
    // data mehfooz.
    //
    // AK fix 2 (28 Dec 2026): delta kisi bhi wajah se fail ho
    // (download adhoora, SHA mismatch, kharab gzip, ya delta
    // import reject) to wohi koshish mein poori file download
    // karke laga di jati hai. Pehle delta fail = seedha ERROR,
    // aur Retry phir wohi kharab delta mangta tha — file kabhi
    // update hi nahi hoti thi.
    internal suspend fun downloadLibraryFile(
        context: Context,
        file: LibraryFile,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Boolean = downloadLibraryFile(
        db = AppDatabase.getInstance(context),
        installed = installedVersion(context, file.id),
        file = file,
        fetch = { url, bytes, progress -> downloadBytes(url, bytes, progress) },
        onProgress = onProgress
    )

    // Testable core: fetch bahar se aata hai taake delta-fail
    // fallback bina net ke test ho sakay.
    internal suspend fun downloadLibraryFile(
        db: AppDatabase,
        installed: Int,
        file: LibraryFile,
        fetch: (String, Int, (Long, Long) -> Unit) -> ByteArray?,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Boolean {
        val useDelta = installed > 0 && file.deltaFromVersion == installed &&
            file.deltaUrl.isNotEmpty()
        if (useDelta && tryDelta(db, file, fetch, onProgress)) return true
        if (useDelta) {
            Log.w(TAG, "Delta fail for ${file.id} v${file.version}; poori file fallback")
            // Progress bar poori file ke size se dobara shuru.
            onProgress(0L, file.bytes.toLong())
        }
        val gz = fetch(file.url, file.bytes, onProgress) ?: return false
        if (sha256Hex(gz) != file.sha256) return false
        val json = gunzipToString(gz) ?: return false
        return importFullFile(db, file, json)
    }

    private suspend fun tryDelta(
        db: AppDatabase,
        file: LibraryFile,
        fetch: (String, Int, (Long, Long) -> Unit) -> ByteArray?,
        onProgress: (Long, Long) -> Unit
    ): Boolean {
        val gz = fetch(file.deltaUrl, file.deltaBytes, onProgress) ?: return false
        if (sha256Hex(gz) != file.deltaSha256) return false
        val json = gunzipToString(gz) ?: return false
        return importDelta(db, file, json)
    }

    internal fun prefixedId(fileId: String, entryId: String): String =
        "$ID_PREFIX$fileId:$entryId"

    internal suspend fun importFullFile(
        db: AppDatabase,
        file: LibraryFile,
        jsonText: String
    ): Boolean {
        if (!LocalDataSync.jsonDepthAcceptable(jsonText)) return false
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return false
        val qaArray = root.optJSONArray("qa") ?: return false
        if (!LocalDataSync.importArrayLengthAcceptable(qaArray, file.entries)) return false
        val rows = parsePrefixedRows(file, qaArray) ?: return false
        if (rows.size != file.entries || rows.isEmpty()) return false
        db.withTransaction {
            db.localQaDao().deleteByIdPrefix("$ID_PREFIX${file.id}:")
            db.localQaDao().insertAll(rows)
        }
        return true
    }

    internal suspend fun importDelta(
        db: AppDatabase,
        file: LibraryFile,
        jsonText: String
    ): Boolean {
        if (!LocalDataSync.jsonDepthAcceptable(jsonText)) return false
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return false
        if (root.optString("fileId") != file.id) return false
        if (root.optInt("toVersion", 0) != file.version) return false
        val upsertsArray = root.optJSONArray("upserts") ?: JSONArray()
        val deletesArray = root.optJSONArray("deletes") ?: JSONArray()
        if (upsertsArray.length() > LocalDataSync.MAX_IMPORT_ROWS ||
            deletesArray.length() > LocalDataSync.MAX_IMPORT_ROWS
        ) return false
        val upserts = parsePrefixedRows(file, upsertsArray) ?: return false
        val deleteIds = mutableListOf<String>()
        for (i in 0 until deletesArray.length()) {
            val raw = deletesArray.optString(i).trim()
            if (raw.isEmpty() || raw.length > LocalDataSync.MAX_IMPORT_ID_CHARS) return false
            deleteIds += prefixedId(file.id, raw)
        }
        // Transaction se pehle natija gin lo: ghalat delta purana
        // data kharab nahi karega.
        val prefix = "$ID_PREFIX${file.id}:"
        val existingIds = db.localQaDao().getIdsByIdPrefix(prefix).toSet()
        val finalIds = (existingIds - deleteIds.toSet()) + upserts.map { it.id }.toSet()
        if (finalIds.size != file.entries) return false
        db.withTransaction {
            if (deleteIds.isNotEmpty()) db.localQaDao().deleteByIds(deleteIds)
            if (upserts.isNotEmpty()) db.localQaDao().insertAll(upserts)
        }
        return db.localQaDao().countByIdPrefix(prefix) == file.entries
    }

    private fun parsePrefixedRows(
        file: LibraryFile,
        array: JSONArray
    ): List<LocalQaEntity>? {
        val parsed = LocalDataSync.parseQaArray(array)
        if (parsed.size != array.length()) return null
        if (parsed.any {
                it.category.trim().equals(LocalDataSync.DUROOD_CATEGORY, ignoreCase = true)
            }
        ) return null
        val rows = parsed.map { it.copy(id = prefixedId(file.id, it.id)) }
        if (rows.distinctBy { it.id }.size != rows.size) return null
        return rows
    }

    // ---- HTTP helpers ------------------------------------------------

    private fun httpGetText(url: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 15_000
                setRequestProperty("Accept", "application/json")
            }
            if (connection.responseCode !in 200..299) return null
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > MAX_MANIFEST_BYTES) return null
                }
            }
            out.toString(Charsets.UTF_8.name())
        } catch (e: Exception) {
            Log.w(TAG, "Manifest fetch failed", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    internal fun downloadBytes(
        url: String,
        expectedBytes: Int,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): ByteArray? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
            }
            if (connection.responseCode !in 200..299) return null
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > MAX_FILE_BYTES) return null
                    onProgress(out.size().toLong(), expectedBytes.toLong())
                }
            }
            val bytes = out.toByteArray()
            if (bytes.size != expectedBytes) null else bytes
        } catch (e: Exception) {
            Log.w(TAG, "Download failed", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    internal fun gunzipToString(gzBytes: ByteArray): String? = runCatching {
        val out = ByteArrayOutputStream()
        GZIPInputStream(gzBytes.inputStream()).use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > MAX_DECOMPRESSED_BYTES) return null
            }
        }
        out.toString(Charsets.UTF_8.name())
    }.getOrNull()

    internal fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    internal fun formatSize(bytes: Int): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
