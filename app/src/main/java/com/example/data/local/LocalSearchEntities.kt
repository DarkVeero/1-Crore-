package com.example.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.qa.BookEntry
import com.example.qa.QaEntry
import org.json.JSONArray

// Fix 303 (local search, owner order 5 Dec 2026): Book Finder + Ask
// search data lives on the phone now, not in Firestore — the data
// files (GitHub-hosted, versioned JSON, gzip) download in the
// background and land in these tables. Durood, groups, announcements
// and sync stay on Firestore; only search moved. The stored rows are
// the Firestore docs verbatim (same fields, same values), so the
// scorers in BookRepository / QaRepository behave exactly as they did
// on DocumentSnapshots — only the fetch changed (Room instead of a
// Firestore query), never the ranking.
//
// keywordsText / keywordsNormText are the lowercased keywords joined
// with single spaces and padded with one space on each side
// (" kw1 kw2 ") — the DAO matches a whole word with LIKE, which is
// the Room equivalent of Firestore's array-contains-any (whole-value
// equality, not substring). The JSON columns keep the exact list for
// the scorer; the text columns exist only for the fetch.

internal fun keywordsToText(keywords: List<String>): String =
    keywords.joinToString(" ") { it.lowercase() }
        .let { if (it.isBlank()) "" else " $it " }

internal fun keywordsToJson(keywords: List<String>): String =
    JSONArray(keywords).toString()

internal fun keywordsFromJson(json: String): List<String> {
    if (json.isBlank()) return emptyList()
    return try {
        val array = JSONArray(json)
        // Round 1 Area C: a JSON null element optStrings to the text
        // "null" — never a keyword.
        (0 until array.length())
            .filter { !array.isNull(it) }
            .mapNotNull { array.optString(it).takeIf { s -> s.isNotEmpty() && s != "null" } }
    } catch (_: Exception) {
        emptyList()
    }
}

// Round 1 Area C: rows imported before the JSON-null fix carry the
// literal text "null" in nullable fields (year/volume/audience/
// reference...). They stay until the next data file lands, so the
// entity -> entry mapping cleans them here: "null" reads as absent,
// which also restores the darja/audience fallbacks on old rows.
internal fun cleanNullText(value: String?): String =
    value?.takeIf { it.isNotBlank() && it != "null" } ?: ""

internal fun cleanNullTextOrNull(value: String?): String? =
    value?.takeIf { it.isNotBlank() && it != "null" }

// Fix 304 (code 125, launch crash 5 Dec 2026): the darja index MUST
// be declared here — MIGRATION_7_8 creates it in the database, and
// Room validates the schema after migration (columns + indices).
// The index existed in the DB but not in the entity, so validation
// failed with "Migration didn't properly handle: local_books" and the
// app crashed on first launch after the update. Never create an
// index in a migration without declaring it on the entity.
@Entity(
    tableName = "local_books",
    indices = [Index(value = ["darja"], name = "index_local_books_darja")]
)
data class LocalBookEntity(
    @PrimaryKey val id: String,
    val title: String = "",
    val type: String = "book",
    val source: String = "drive",
    val driveUrl: String = "",
    val downloadUrl: String = "",
    val coverUrl: String = "",
    val bookName: String = "",
    val topic: String = "",
    val darja: String = "",
    val volume: String? = null,
    val year: String? = null,
    val yearUr: String? = null,
    val audience: String? = null,
    val language: String = "ur",
    val sizeBytes: Long = 0L,
    val sizeMB: Double = 0.0,
    // Exact keyword list (JSON array) for the scorer.
    val keywordsJson: String = "[]",
    // Lowercased, space-padded keywords for the whole-word LIKE fetch.
    val keywordsText: String = "",
    val active: Boolean = true,
    // Firestore createdAt, millis since epoch (0 on test data — the
    // on-disk dumps carry no createdAt; the live export fills it).
    // The darja branch orders by this, newest first (Fix 299).
    val createdAtMillis: Long = 0L
) {
    fun toBookEntry(): BookEntry {
        val fileId = id.removePrefix("qb_")
        // Round 13 Area C (P3-1): normalize on READ too. Import
        // normalization (Rounds 3/12) only fixes rows written
        // after it landed — rows already on the phone keep
        // " Notes " / " DawatEIslami " / " UR " until the next
        // data file, and every exact comparison downstream
        // (source link rule, type rank/filter, language chip)
        // missed them. The entry the scorer sees is always
        // canonical, whatever the stored row carries.
        val cleanType = cleanNullText(type).trim().lowercase().ifBlank { "book" }
        val cleanSource = cleanNullText(source).trim().lowercase().ifBlank { "drive" }
        return BookEntry(
            id = id,
            title = title,
            type = cleanType,
            source = cleanSource,
            driveUrl = driveUrl,
            // Same rule as BookRepository.scoreEntries (Fix 252/277/282):
            // Dawat-e-Islami books keep their stored direct link; a
            // Drive book's download link is built from the STORED
            // driveUrl's file id (/file/d/ or ?id=), falling back to
            // the doc id only when no file id parses out.
            downloadUrl = if (cleanSource == "dawateislami") {
                downloadUrl
            } else {
                val driveFileId = Regex("/file/d/([^/]+)")
                    .find(driveUrl)?.groupValues?.getOrNull(1)
                    ?: Regex("[?&]id=([^&]+)")
                        .find(driveUrl)?.groupValues?.getOrNull(1)
                    ?: fileId
                "https://drive.google.com/uc?export=download&id=$driveFileId"
            },
            coverUrl = cleanNullText(coverUrl),
            bookName = cleanNullText(bookName),
            topic = cleanNullText(topic),
            // Round 13 Area C (P3-1): darja trimmed — a stored
            // " Sadisa " never equalled the parsed label.
            darja = cleanNullText(darja).trim(),
            volume = cleanNullTextOrNull(volume),
            year = cleanNullTextOrNull(year),
            yearUr = cleanNullTextOrNull(yearUr),
            audience = cleanNullTextOrNull(audience),
            language = cleanNullText(language).trim().lowercase().ifBlank { "ur" },
            sizeBytes = sizeBytes,
            sizeMB = sizeMB,
            keywords = keywordsFromJson(keywordsJson),
            active = active
        )
    }

    companion object {
        fun fromBookEntry(entry: BookEntry, createdAtMillis: Long = 0L): LocalBookEntity {
            val keywords = entry.keywords.map { it.lowercase() }
            return LocalBookEntity(
                id = entry.id,
                title = entry.title,
                // Round 13 Area C (P3-1): canonical on write as
                // well, so a re-stored row never reintroduces
                // the unnormalized form the read side cleans.
                type = entry.type.trim().lowercase().ifBlank { "book" },
                source = entry.source.trim().lowercase().ifBlank { "drive" },
                driveUrl = entry.driveUrl,
                // Stored as-is; toBookEntry() rebuilds the Drive
                // download link from driveUrl, exactly like scoreEntries.
                downloadUrl = entry.downloadUrl,
                coverUrl = entry.coverUrl,
                bookName = entry.bookName,
                topic = entry.topic,
                darja = entry.darja.trim(),
                volume = entry.volume,
                year = entry.year,
                yearUr = entry.yearUr,
                audience = entry.audience,
                language = entry.language.trim().lowercase().ifBlank { "ur" },
                sizeBytes = entry.sizeBytes,
                sizeMB = entry.sizeMB,
                keywordsJson = keywordsToJson(keywords),
                keywordsText = keywordsToText(keywords),
                active = entry.active,
                createdAtMillis = createdAtMillis
            )
        }
    }
}

// Fix 304 (code 125): same as local_books — the bookName index
// created by MIGRATION_7_8 must be declared here, or Room's
// post-migration validation fails and the app crashes on launch.
@Entity(
    tableName = "local_qa",
    indices = [Index(value = ["bookName"], name = "index_local_qa_bookName")]
)
data class LocalQaEntity(
    @PrimaryKey val id: String,
    val question: String = "",
    val answer: String = "",
    val answerEn: String = "",
    val answerAr: String = "",
    val questionEn: String = "",
    val questionAr: String = "",
    val questionUr: String = "",
    val referenceEn: String = "",
    val referenceAr: String = "",
    val title: String = "",
    val titleEn: String = "",
    val titleAr: String = "",
    val bookName: String = "",
    val reference: String = "",
    val category: String = "",
    val duroodTextAr: String = "",
    val linkedDuroodId: String = "",
    val linkedDuroodLabel: String = "",
    val bookDownloadUrl: String = "",
    val bookPageUrl: String = "",
    val keywordsNormJson: String = "[]",
    val keywordsNormText: String = "",
    val keywordsJson: String = "[]",
    val keywordsText: String = "",
    val active: Boolean = true
) {
    fun toQaEntry(): QaEntry {
        return QaEntry(
            id = id,
            question = question,
            answer = answer,
            answerEn = answerEn,
            answerAr = answerAr,
            questionEn = questionEn,
            questionAr = questionAr,
            questionUr = questionUr,
            referenceEn = cleanNullText(referenceEn),
            referenceAr = cleanNullText(referenceAr),
            title = title,
            titleEn = titleEn,
            titleAr = titleAr,
            bookName = cleanNullText(bookName),
            reference = cleanNullText(reference),
            category = cleanNullText(category),
            duroodTextAr = cleanNullText(duroodTextAr),
            linkedDuroodId = cleanNullText(linkedDuroodId),
            linkedDuroodLabel = cleanNullText(linkedDuroodLabel),
            bookDownloadUrl = cleanNullText(bookDownloadUrl),
            bookPageUrl = cleanNullText(bookPageUrl),
            keywordsNorm = keywordsFromJson(keywordsNormJson),
            keywords = keywordsFromJson(keywordsJson),
            active = active
        )
    }

    companion object {
        fun fromQaEntry(entry: QaEntry): LocalQaEntity {
            val keywordsNorm = entry.keywordsNorm.map { it.lowercase() }
            val keywords = entry.keywords.map { it.lowercase() }
            return LocalQaEntity(
                id = entry.id,
                question = entry.question,
                answer = entry.answer,
                answerEn = entry.answerEn,
                answerAr = entry.answerAr,
                questionEn = entry.questionEn,
                questionAr = entry.questionAr,
                questionUr = entry.questionUr,
                referenceEn = entry.referenceEn,
                referenceAr = entry.referenceAr,
                title = entry.title,
                titleEn = entry.titleEn,
                titleAr = entry.titleAr,
                bookName = entry.bookName,
                reference = entry.reference,
                category = entry.category,
                duroodTextAr = entry.duroodTextAr,
                linkedDuroodId = entry.linkedDuroodId,
                linkedDuroodLabel = entry.linkedDuroodLabel,
                bookDownloadUrl = entry.bookDownloadUrl,
                bookPageUrl = entry.bookPageUrl,
                keywordsNormJson = keywordsToJson(keywordsNorm),
                keywordsNormText = keywordsToText(keywordsNorm),
                keywordsJson = keywordsToJson(keywords),
                keywordsText = keywordsToText(keywords),
                active = entry.active
            )
        }
    }
}

// One row per data file ("starter" | "books"): which manifest
// version is on the phone, when it landed, how many entries it
// holds. The sync manager reads this — never the tables — to decide
// whether a download is due, and the repositories read it to know
// whether a search can run yet.
@Entity(tableName = "local_data_meta")
data class LocalDataMetaEntity(
    @PrimaryKey val key: String,
    val version: Int = 0,
    val updatedAtMillis: Long = 0L,
    val entryCount: Int = 0
)
