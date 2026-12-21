package com.example.update

import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.BuildConfig
import com.example.R
import com.example.announcements.isValidHttpUrlWithHost
import com.example.announcements.percentEncodeNonAsciiUrlSuffix
import com.example.announcements.singleLineDisplayText
import com.example.announcements.stripUrlFormatControls
import com.example.capErrorDetailTextOrNull
import com.example.data.BackupCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Locale

object UpdateConfig {
    const val UPDATE_VERSION_URL =
        "https://drive.google.com/uc?export=download&id=1T013CXTJbJFbUkNc_euHiD3f147tzlTE"
    // R4-D-U9: the same version.json via Drive's alternate download host,
    // tried when the primary uc endpoint fails.
    const val UPDATE_VERSION_URL_FALLBACK =
        "https://drive.usercontent.google.com/download?id=1T013CXTJbJFbUkNc_euHiD3f147tzlTE&export=download"
    // Fix 131 (user order 13:49 + 14:08 PKT Nov 30): the share text is the
    // owner's own promo text, exactly as he sent it — the old draft lines
    // are gone. The *...* markers are WhatsApp bold on the MAIN lines only
    // (greeting, headline, app line, download line); the benefit lines,
    // incl. the group line, stay plain. The Home promo card renders the
    // same spans bold (Falak style).
    const val SHARE_APP_HEADER =
        "*صَلُّوا عَلَيْهِ وَسَلِّمُوا تَسْلِيمًا ﷺ*"
    const val SHARE_APP_HEADLINE =
        "🌹 *ایک کروڑ درود پاک*— ایک مقصد، *ایک سفر*"
    const val SHARE_APP_IQBAL_QUOTE =
        "ڈاکٹر محمد اقبالؒ سے منسوب ہے کہ مجھ پر یہ سب کرم نوازیاں ایک کروڑ مرتبہ درود پاک پڑھنے کے سبب ہیں۔\nاسی ترغیب سے، آئیے ہم بھی ایک کروڑ درود پاک مکمل کرنے کا عزم کریں۔"
    const val SHARE_APP_APP_LINE =
        "*📱 1 Crore App* — آپ کا درود، آپ کا حساب، ہمیشہ محفوظ"
    const val SHARE_APP_BENEFIT_1 =
        "✅ آپ کا سارا ڈیٹا آپ کے Email + Password پر ہمیشہ کے لیے محفوظ رہے گا — کبھی ختم نہیں ہوگا"
    const val SHARE_APP_BENEFIT_2 =
        "✅ Offline بھی چلے، Online بھی — انٹرنیٹ ملتے ہی ڈیٹا خودبخود محفوظ ہو جاتا ہے"
    const val SHARE_APP_BENEFIT_3 =
        "✅ اپنی تسبیح پر درود پڑھیں، دن میں ایک بار ایپ میں درج کریں — بس!"
    const val SHARE_APP_BENEFIT_4 =
        "✅ اپنا گروپ بنائیں — گھر والوں اور دوستوں کے ساتھ مل کر ایک کروڑ کا ہدف پورا کریں"
    const val SHARE_APP_INVITE_CTA =
        "🤲 آج ہی اپنا سفر شروع کریں — اور اس نیک عمل میں دوسروں کو بھی شریک کریں!"
    const val SHARE_APP_DOWNLOAD_CTA =
        "*📥 ایپ ڈاؤن لوڈ کریں:*"
    // Fix 248 (user order 2 Dec 15:30 PKT): every SHARE link is this Drive
    // APK link — NEVER the GitHub link. The in-app UPDATE flow still uses
    // version.json's downloadUrl (GitHub asset); only shared text carries
    // the Drive link, so an APK shared by a user always comes from Drive.
    // Round 13 (owner order 3 Dec 15:09 PKT): DIRECT download form, NOT the
    // /view link — the /view link opens the Drive preview/app and blocks
    // the phone; this drive.usercontent link opens in Chrome and downloads
    // in the background (confirm=t skips the virus-scan warning page).
    // Verified live 3 Dec: returns the APK, application/octet-stream.
    const val SHARE_APP_DOWNLOAD_URL =
        "https://drive.usercontent.google.com/download?id=1y4-ujfC3TNr_QYGh0Hr8wULWEGc5Kc39&export=download&confirm=t"
    const val SHARE_APP_TEXT_TITLE =
        "1 Crore — Durood Counter & Daily Target"
}

data class AppUpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val downloadUrl: String,
    val changelog: String,
    val isForced: Boolean = false,
    // Round 1 U-P2-3: expected release fingerprint, published in version.json
    // by the release flow. Null on older version.json files — validation then
    // falls back to package-name + signature only, never fails closed.
    val sha256: String? = null,
    val sizeBytes: Long? = null
)

sealed class ApkDownloadState {
    data class Downloading(
        val downloadId: Long,
        val bytesDownloaded: Long,
        val totalBytes: Long
    ) : ApkDownloadState() {
        val progress: Float?
            get() = if (totalBytes > 0L) {
                (bytesDownloaded.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
            } else {
                null
            }
    }

    data class ReadyToInstall(val apkFile: File) : ApkDownloadState()
    data class NeedsInstallPermission(val apkFile: File) : ApkDownloadState()
    data class Failed(
        val message: String,
        // U-P3-1: true only when the download is paused, not dead — the
        // DownloadManager row and partial file are still alive, so a retry
        // re-attaches and continues from the bytes already fetched instead
        // of starting from zero. Callers must NOT clean up the partial file
        // when this is true.
        val resumable: Boolean = false
    ) : ApkDownloadState()
}

/**
 * Abstraction for app update checks.
 * Currently backed by [DriveVersionJsonUpdateSource]; when publishing to Google Play,
 * swap to a Play In-App Updates implementation without changing UI or data-safety logic.
 */
interface UpdateSource {
    suspend fun fetchLatestRelease(): AppUpdateInfo?
}

class DriveVersionJsonUpdateSource(
    private val versionJsonUrl: String = UpdateConfig.UPDATE_VERSION_URL,
    private val fallbackVersionJsonUrl: String = UpdateConfig.UPDATE_VERSION_URL_FALLBACK
) : UpdateSource {

    override suspend fun fetchLatestRelease(): AppUpdateInfo? = withContext(Dispatchers.IO) {
        // R4-D-U9: try the primary URL, then the fallback host, instead of
        // failing silently on the single hardcoded Drive file id.
        val urls = listOf(versionJsonUrl, fallbackVersionJsonUrl)
            .filter { it.isNotBlank() && !it.contains("REPLACE_WITH_") }
            .distinct()
        for (url in urls) {
            fetchFromUrl(url)?.let { return@withContext it }
        }
        null
    }

    private fun fetchFromUrl(urlString: String): AppUpdateInfo? {
        var connection: HttpURLConnection? = null
        try {
            val url = URL(urlString)
            connection = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 5_000
                readTimeout = 5_000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
            }

            val code = connection.responseCode
            if (code !in 200..299) {
                Log.w("AppUpdate", "Version check failed: ${url.host} returned HTTP $code")
                return null
            }

            // Round 34 Area A F2: bounded read — an
            // unbounded readText let a huge/hostile
            // body OOM the check. Over-cap is a fetch
            // failure (null here, fallback host next,
            // FETCH_FAILED if both fail), never a
            // proven no-update.
            val body = connection.inputStream.use {
                readBoundedUtf8(it)
            }
            if (body == null) {
                Log.w("AppUpdate", "Version check failed: ${url.host} body over ${MAX_VERSION_JSON_BYTES} bytes")
                return null
            }
            // Round 60 Area A F8: a BOM-led
            // version.json (editor re-save) is
            // still version.json — strip the
            // BOM like the backup decode does
            // instead of reading non-JSON.
            val bomStripped =
                BackupCodec.stripLeadingBom(body)
            if (bomStripped.isBlank() ||
                !bomStripped.trimStart().startsWith("{")
            ) {
                Log.w("AppUpdate", "Version check failed: ${url.host} returned a non-JSON body")
                return null
            }

            val parsed = parseVersionJson(bomStripped)
            if (parsed == null) {
                Log.w("AppUpdate", "Version check failed: ${url.host} body did not parse as version info")
            }
            return parsed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("AppUpdate", "Version check failed (${runCatching { URL(urlString).host }.getOrNull() ?: "unknown host"}): ${e.message}")
            return null
        } finally {
            connection?.disconnect()
        }
    }

    companion object {
        // Round 34 Area A F2: version.json is a few
        // hundred bytes; 256KB is generous headroom
        // for a long changelog.
        internal const val MAX_VERSION_JSON_BYTES =
            256 * 1024

        // Round 35 Area A F1: the 256KB body cap
        // still let a ~250KB changelog (or a huge
        // versionName) through, and the update
        // dialog rendered it all in its scroll
        // column with Later / Update now buried
        // far below — on a forced update the
        // escape was effectively unreachable.
        // Cap both display fields at parse so
        // every consumer (dialog, cache,
        // notification) is safe; real release
        // names/notes are far under these.
        internal const val MAX_VERSION_NAME_CHARS = 100
        internal const val MAX_CHANGELOG_CHARS = 4_000

        // Round 36 Area A F3: the download URL was
        // the one uncapped field — a ~250KB apkUrl
        // inside the 256KB body cap parsed, was
        // persisted twice (cached JSON + latest
        // APK URL), then DownloadManager enqueue
        // failed on it: a forced update the user
        // could never actually download. Reject
        // (never truncate into a different link)
        // past 2048 chars, mirroring QaConfig's
        // boundedConfigUrl / MAX_CONFIG_URL_LENGTH.
        // Real Drive/GitHub APK links are far
        // shorter. Rejection is the existing
        // invalid-URL path: parse returns null,
        // the fetch reads as FETCH_FAILED (never
        // proven NO_UPDATE), and a legacy cached
        // copy re-parses to null and is cleared.
        internal const val MAX_DOWNLOAD_URL_CHARS =
            2_048

        /** Bounded https check for a download URL
         *  read back from persistence/memory, where
         *  a legacy over-cap value bypasses
         *  [parseVersionJson]. Pure for tests. */
        internal fun isUsableDownloadUrl(
            url: String
        ): Boolean {
            // Round 39 Area A F3: judge the RAW
            // length before trimming — a saved
            // mega-string was trimmed whole (a
            // multi-MB scan/copy) before the cap
            // ever saw it. Values this app saves
            // are already trimmed, so raw length
            // past the cap is corrupt/legacy and
            // reads unusable, never trimmed into
            // a usable link.
            if (url.length > MAX_DOWNLOAD_URL_CHARS) {
                return false
            }
            // Round 53 Area A (F3): length + scheme
            // was the whole judge — an apkUrl with
            // an inner space, an RLO/Cn format
            // control or no real host
            // ("https://exa mple/a.apk") parsed as
            // usable, won over a valid downloadUrl
            // alias, and DownloadManager failed on
            // it every retry (a forced update that
            // could never download). The ONE
            // announcement https judge now decides:
            // whitespace/control and bidi/format
            // (containsUrlBidiControl, incl. Cn)
            // refused, userinfo/backslash/nested
            // scheme refused, real public host
            // labels + sane port required. Padded
            // legit links still trim and pass. The
            // encoded form DownloadManager will
            // actually fetch must also fit the cap
            // — a non-ASCII path near the cap
            // percent-expands past it.
            if (!isValidHttpUrlWithHost(url)) {
                return false
            }
            val encoded =
                percentEncodeNonAsciiUrlSuffix(
                    url.trim()
                ) ?: return false
            return encoded.length <=
                MAX_DOWNLOAD_URL_CHARS
        }

        /**
         * Round 39 Area A F3: trimmed download
         * URL from persistence/memory, or null.
         * Raw length is judged before any trim
         * (see [isUsableDownloadUrl]). Pure.
         */
        internal fun boundedTrimmedDownloadUrl(
            raw: String?
        ): String? {
            if (raw == null ||
                raw.length > MAX_DOWNLOAD_URL_CHARS
            ) {
                return null
            }
            val trimmed = raw.trim()
            if (!isUsableDownloadUrl(trimmed)) {
                return null
            }
            // Round 53 Area A (F3): hand back the
            // form DownloadManager can fetch — the
            // judge accepts an uppercase scheme
            // and a non-ASCII (IRI) path, but the
            // raw spelling is what used to fail in
            // enqueue. Scheme lowercased, suffix
            // percent-encoded, exactly the
            // announcement opening form; a plain
            // ASCII https link is byte-identical.
            val encoded =
                percentEncodeNonAsciiUrlSuffix(trimmed)
                    ?: return null
            return "https://" + encoded.substring(8)
        }

        /**
         * Round 39 Area A F3: trimmed version
         * name from persistence/memory, or
         * null. Raw length judged before trim;
         * saved names are capped at
         * [MAX_VERSION_NAME_CHARS] at parse.
         * Pure for tests.
         */
        internal fun boundedTrimmedVersionName(
            raw: String?
        ): String? {
            if (raw == null ||
                raw.length > MAX_VERSION_NAME_CHARS
            ) {
                return null
            }
            // Round 52 Area A (P4): a legacy cached
            // name saved before the parse strip
            // must not re-spoof the share/dialog
            // title on read-back — same strip +
            // single-line route as parse.
            return singleLineDisplayText(
                stripUrlFormatControls(raw.trim())
            ).takeIf { it.isNotEmpty() }
        }

        /** Truncate to [maxChars] with an ellipsis,
         *  never splitting a surrogate pair. Pure
         *  for tests. */
        internal fun capUpdateText(
            text: String,
            maxChars: Int
        ): String {
            if (text.length <= maxChars) return text
            var cut = text.take(maxChars - 1).trimEnd()
            if (cut.isNotEmpty() &&
                cut.last().isHighSurrogate()
            ) {
                cut = cut.dropLast(1).trimEnd()
            }
            return cut + "\u2026"
        }

        /**
         * Read at most [maxBytes] of UTF-8 text;
         * null when the stream holds more (the
         * caller treats it as a fetch failure).
         * Never buffers past maxBytes + 1. Pure for
         * tests.
         */
        internal fun readBoundedUtf8(
            input: InputStream,
            maxBytes: Int = MAX_VERSION_JSON_BYTES
        ): String? {
            val buffer = ByteArray(8 * 1024)
            val out = java.io.ByteArrayOutputStream()
            // Round 35 Area A F3: a stream returning
            // 0 for a non-empty buffer looped here
            // forever (BackupCodec already guards
            // this). Bounded retries, then a fetch
            // failure like the over-cap path.
            var zeroReads = 0
            while (true) {
                val remaining = maxBytes + 1 - out.size()
                if (remaining <= 0) return null
                val read = input.read(
                    buffer, 0, minOf(buffer.size, remaining)
                )
                if (read < 0) break
                if (read == 0) {
                    if (++zeroReads >
                        BackupCodec.MAX_ZERO_READS
                    ) {
                        return null
                    }
                    continue
                }
                zeroReads = 0
                out.write(buffer, 0, read)
                if (out.size() > maxBytes) return null
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }

        fun parseVersionJson(jsonText: String): AppUpdateInfo? {
            // Round 39 Area A F3: bound the INPUT
            // before parsing. The fetch path caps
            // the body at MAX_VERSION_JSON_BYTES,
            // but the DataStore cache fed this
            // directly — a corrupt/legacy multi-MB
            // cached string was JSONObject-parsed
            // whole before any field cap applied.
            // Over-cap reads as unparseable (the
            // existing invalid-cache path: cleared
            // / fetch-failed, never no-update).
            if (jsonText.length >
                MAX_VERSION_JSON_BYTES
            ) {
                return null
            }
            return try {
                // Round 60 Area A F8: BOM strip
                // at parse too — the cached copy
                // feeds this directly and
                // org.json does not skip U+FEFF.
                val obj = JSONObject(
                    BackupCodec.stripLeadingBom(jsonText)
                )
                // Round 49 Area A F2: exact integral
                // only, via the BackupCodec sibling
                // judges. Number.toInt() truncated a
                // fractional 149.9 to 149 (an update
                // the release never published) and
                // saturated 1e20 to Int.MAX (a forced
                // update no build can ever reach);
                // a wrapped 4294967297 read as 1.
                // Fractional / saturating / wrapping
                // values now read absent and the
                // parse fails like any invalid
                // version.json. An exact integral
                // (149, 149.0, "149") is unchanged.
                // Round 61 Area A F9: snake_case
                // version_code reads too, first
                // VALID wins — a malformed
                // canonical no longer shadows a
                // good snake twin beside it.
                val versionCode = listOf(
                    "versionCode", "version_code",
                    // Round 62 Area A F10: kebab
                    // twin, same first-valid judge.
                    "version-code",
                    // Round 63 Area A F9:
                    // buildNumber names the same
                    // code (snake/kebab twins).
                    "buildNumber", "build_number",
                    "build-number",
                    // Round 64 Area A F5:
                    // buildCode / appVersionCode
                    // / releaseCode name the
                    // same code (twins too).
                    "buildCode", "build_code",
                    "build-code", "appVersionCode",
                    "app_version_code",
                    "app-version-code",
                    "releaseCode", "release_code",
                    "release-code"
                ).firstNotNullOfOrNull { key ->
                    BackupCodec.boundedInt(
                        obj, key, 1..Int.MAX_VALUE
                    )
                } ?: -1
                // Round 35 Area A F1: capped display
                // fields (see MAX_VERSION_NAME_CHARS).
                // Round 52 Area A (P4): both fields
                // were capped for LENGTH only — a
                // bidi/format control in versionName
                // ("150\u202Egnittes") spoofed the
                // update dialog title and TalkBack,
                // and an RLO in the changelog
                // reordered its lines. Both now parse
                // through the ONE stripUrlFormatControls
                // every other cloud display string
                // uses. versionName is a one-line
                // label, so ISO controls/separators
                // also collapse to spaces; the
                // changelog keeps its legit newlines
                // (the strip removes only Cf/format).
                // Round 62 Area A F10: first
                // VALID versionName wins — a
                // canonical carrying only format
                // controls ("\u202E") is non-blank
                // raw, strips to empty and
                // shadowed a good version_name /
                // version-name twin, rejecting
                // the whole update.
                val versionName = listOf(
                    "versionName", "version_name",
                    "version-name",
                    // Round 64 Area A F5:
                    // appVersion / releaseName
                    // name the same label
                    // (twins too, first valid).
                    "appVersion", "app_version",
                    "app-version", "releaseName",
                    "release_name", "release-name"
                ).firstNotNullOfOrNull { key ->
                    capUpdateText(
                        singleLineDisplayText(
                            stripUrlFormatControls(
                                obj.optString(key, "")
                                    .trim()
                            )
                        ),
                        MAX_VERSION_NAME_CHARS
                    ).takeIf { it.isNotEmpty() }
                }.orEmpty()
                // Round 53 Area A (F3): first VALID
                // alias wins — a present-but-broken
                // apkUrl (space/RLO/hostless) no
                // longer shadows a good downloadUrl
                // beside it. No valid alias reads
                // empty and the invalid-URL reject
                // below fires exactly as before.
                val downloadUrl = listOf(
                    "apkUrl", "downloadUrl",
                    "apkDownloadUrl", "url",
                    // Round 61 Area A F9:
                    // snake_case apk_url /
                    // download_url twins, same
                    // first-valid judge.
                    "apk_url", "download_url",
                    "apk_download_url",
                    // Round 62 Area A F10: kebab
                    // twins, same first-valid judge.
                    "apk-url", "download-url",
                    "apk-download-url",
                    // Round 64 Area A F5: link /
                    // file / release / update
                    // URL twins (snake/kebab
                    // too, first valid wins).
                    "apkLink", "apk_link",
                    "apk-link", "downloadLink",
                    "download_link",
                    "download-link", "fileUrl",
                    "file_url", "file-url",
                    "releaseUrl", "release_url",
                    "release-url", "updateUrl",
                    "update_url", "update-url"
                ).firstNotNullOfOrNull { key ->
                    boundedTrimmedDownloadUrl(
                        obj.optString(key, "")
                    )
                }.orEmpty()
                // Round 62 Area A F10:
                // releaseNotes / release_notes /
                // release-notes name the changelog
                // (first non-blank wins); a
                // control-only canonical does not
                // shadow a good twin.
                val changelog = listOf(
                    "changelog", "releaseNotes",
                    "release_notes", "release-notes",
                    // Round 63 Area A F9: whatsNew
                    // / changeLog / notes name the
                    // same text (snake/kebab
                    // twins).
                    "whatsNew", "whats_new",
                    "whats-new", "changeLog",
                    "change_log", "change-log",
                    "notes",
                    // Round 64 Area A F5:
                    // updateNotes / changes /
                    // description name the same
                    // text (twins too).
                    "updateNotes", "update_notes",
                    "update-notes", "changes",
                    "description"
                ).firstNotNullOfOrNull { key ->
                    capUpdateText(
                        stripUrlFormatControls(
                            obj.optString(key, "").trim()
                        ).trim(),
                        MAX_CHANGELOG_CHARS
                    ).takeIf { it.isNotEmpty() }
                }.orEmpty()
                // Round 63 Area A F9: mandatory
                // / forceUpdate / isMandatory /
                // is_critical / critical_update
                // name the same flag, and the
                // VALUE coerces like a console
                // writes it — optBoolean read
                // only a JSON boolean / "true",
                // so 1, "yes", "forced" and an
                // object wrapper
                // ({"value": true}) all read
                // optional. Only an explicit
                // true form forces; anything
                // else stays optional.
                fun forcedFlag(raw: Any?): Boolean =
                    when (raw) {
                        is Boolean -> raw
                        is Number ->
                            raw.toDouble() == 1.0
                        is String -> raw.trim()
                            .lowercase(Locale.US) in
                            setOf(
                                "true", "yes", "1",
                                "forced", "mandatory",
                                "critical",
                                // Round 64 Area A
                                // F5: required /
                                // must / y / on /
                                // enabled / force /
                                // urgent values
                                // force too.
                                "required", "must",
                                "y", "on", "enabled",
                                "force", "urgent"
                            )
                        is JSONObject -> listOf(
                            "value", "enabled",
                            "forced", "mandatory"
                        ).any { forcedFlag(raw.opt(it)) }
                        else -> false
                    }
                val isForced = listOf(
                    "isForced", "forced", "critical",
                    "isDataSafetyOrCritical",
                    // Round 62 Area A F10: snake /
                    // kebab forced twins.
                    "is_forced", "is-forced",
                    "forcedUpdate", "forced_update",
                    "forced-update",
                    "mandatory", "forceUpdate",
                    "force_update", "force-update",
                    "isMandatory", "is_mandatory",
                    "is-mandatory", "is_critical",
                    "isCritical", "is-critical",
                    "critical_update",
                    "criticalUpdate",
                    "critical-update",
                    // Round 64 Area A F5:
                    // mustUpdate / updateRequired
                    // / isRequired / compulsory
                    // name the same flag
                    // (twins too).
                    "mustUpdate", "must_update",
                    "must-update",
                    "updateRequired",
                    "update_required",
                    "update-required",
                    "isRequired", "is_required",
                    "is-required", "compulsory"
                ).any { forcedFlag(obj.opt(it)) }
                // Round 1 U-P2-3: expected release fingerprint. A malformed
                // value is ignored (null) instead of failing the whole check,
                // so an older or hand-written version.json still works.
                // Round 53 Area A (F3 twin): first
                // VALID fingerprint alias wins — a
                // malformed sha256 shadowed a good
                // apkSha256 and silently dropped
                // fingerprint validation.
                val sha256 = listOf(
                    "sha256", "apkSha256",
                    // Round 61 Area A F9:
                    // snake_case sha_256 /
                    // apk_sha256 twins, same
                    // first-valid judge.
                    "sha_256", "apk_sha256",
                    // Round 62 Area A F10: kebab
                    // sha-256 twin.
                    "sha-256", "apk-sha256",
                    // Round 63 Area A F9:
                    // apk-sha-256 / fingerprint /
                    // certificateSha256 name the
                    // same digest (twins too).
                    "apk-sha-256", "fingerprint",
                    "certificateSha256",
                    "certificate_sha256",
                    "certificate-sha256",
                    "certificate_sha_256",
                    // Round 64 Area A F5: sha /
                    // checksum / hash / apkHash
                    // / digest / fileSha256
                    // name the same digest
                    // (twins too, first valid).
                    "sha", "checksum", "hash",
                    "apkHash", "apk_hash",
                    "apk-hash", "digest",
                    "fileSha256", "file_sha256",
                    "file-sha256",
                    "file_sha_256",
                    "file-sha-256"
                ).firstNotNullOfOrNull { key ->
                    // Round 62 Area A F10: format
                    // controls (an RLO riding the
                    // fingerprint) strip before the
                    // judge — the raw candidate
                    // failed every shape and
                    // fingerprint validation
                    // dropped whole.
                    stripUrlFormatControls(
                        obj.optString(key, "")
                    ).trim {
                        it.isWhitespace() ||
                            it == '\u00A0' ||
                            it == '\u3000'
                    }
                        .lowercase(Locale.US)
                        // Round 63 Area A F9:
                        // fullwidth hex folds to
                        // ASCII before the judge.
                        .map { ch ->
                            if (ch in '\uFF01'..'\uFF5E') {
                                ch - 0xFEE0
                            } else {
                                ch
                            }
                        }.joinToString("")
                        .let { candidate ->
                            // Round 61 Area A F9:
                            // a colon-separated
                            // fingerprint
                            // ("ab:cd:…", the
                            // keytool / apksigner
                            // print form) reads as
                            // the plain hex it
                            // names instead of
                            // dropping fingerprint
                            // validation whole.
                            // Exactly 32 hex pairs;
                            // any other colon shape
                            // still drops to null.
                            when {
                                candidate.matches(
                                    Regex("[0-9a-f]{64}")
                                ) -> candidate
                                candidate.matches(
                                    Regex(
                                        "[0-9a-f]{2}" +
                                            "(:[0-9a-f]{2}){31}"
                                    )
                                ) -> candidate
                                    .replace(":", "")
                                // Round 62 Area A F10:
                                // space- / dash-separated
                                // 32-pair forms (the
                                // other keytool prints)
                                // read as the plain hex;
                                // any other shape still
                                // drops to null.
                                candidate.matches(
                                    Regex(
                                        "[0-9a-f]{2}" +
                                            "( [0-9a-f]{2}){31}"
                                    )
                                ) -> candidate
                                    .replace(" ", "")
                                candidate.matches(
                                    Regex(
                                        "[0-9a-f]{2}" +
                                            "(-[0-9a-f]{2}){31}"
                                    )
                                ) -> candidate
                                    .replace("-", "")
                                // Round 63 Area A F9:
                                // underscore / dot /
                                // NBSP / tab / fullwidth
                                // separators and the
                                // 8-hex x 8-group print
                                // read as the plain hex;
                                // any other shape still
                                // drops to null.
                                candidate.matches(
                                    Regex(
                                        "[0-9a-f]{2}" +
                                            "([_." +
                                            "\u00A0\t" +
                                            "\u3000\uFF1A" +
                                            // Round 64
                                            // Area A F6:
                                            // slash /
                                            // pipe /
                                            // semi /
                                            // comma /
                                            // middot /
                                            // en-dash
                                            // pair
                                            // separators
                                            // (exact
                                            // 32-pair
                                            // shape
                                            // only).
                                            "/|;,\u00B7" +
                                            "\u2013]" +
                                            "[0-9a-f]{2}){31}"
                                    )
                                ) -> candidate.replace(
                                    Regex(
                                        "[_." +
                                            "\u00A0\t" +
                                            "\u3000\uFF1A" +
                                            "/|;,\u00B7" +
                                            "\u2013]"
                                    ),
                                    ""
                                )
                                candidate.matches(
                                    Regex(
                                        "[0-9a-f]{8}" +
                                            "([:_." +
                                            " \u00A0\t-" +
                                            // Round 64
                                            // Area A F6:
                                            // the same
                                            // separators
                                            // in the
                                            // 8-group
                                            // print,
                                            // plus the
                                            // fullwidth
                                            // colon
                                            // (folded
                                            // to ':'
                                            // above) and
                                            // ideographic
                                            // space.
                                            "/|;,\u00B7" +
                                            "\u2013" +
                                            "\uFF1A" +
                                            "\u3000]" +
                                            "[0-9a-f]{8}){7}"
                                    )
                                ) -> candidate.replace(
                                    Regex(
                                        "[:_." +
                                            " \u00A0\t-" +
                                            "/|;,\u00B7" +
                                            "\u2013" +
                                            "\uFF1A" +
                                            "\u3000]"
                                    ),
                                    ""
                                )
                                else -> null
                            }
                        }
                }
                // Round 49 Area A F2: same exact
                // judge for the optional size — a
                // fractional 1.9 truncated to 1 and
                // a saturating 1e20 became Long.MAX,
                // so matchesExpectedRelease could
                // never pass and validation looped
                // on every download. A malformed
                // size now drops to null (like a
                // malformed sha256 above) and
                // validation falls back to package +
                // signature. The range top stays far
                // under the saturate point (mirroring
                // BackupCodec's version range), so no
                // value can saturate into range.
                // Round 54 Area A (F2): first VALID
                // size alias wins, like apkUrl/sha256
                // above — a present-but-malformed
                // sizeBytes (fractional, 0, negative,
                // saturating, non-numeric) shadowed a
                // good apkSizeBytes beside it because
                // the fallback key was read only when
                // sizeBytes was absent/null, silently
                // dropping size validation. No valid
                // alias still drops to null exactly
                // as before.
                val sizeBytes = listOf(
                    "sizeBytes", "apkSizeBytes",
                    // Round 62 Area A F10: snake /
                    // kebab size twins, same
                    // first-valid judge.
                    "size_bytes", "apk_size_bytes",
                    "size-bytes", "apk-size-bytes",
                    // Round 63 Area A F9: apkSize
                    // / fileSizeBytes name the
                    // same size (twins too).
                    "apkSize", "apk_size", "apk-size",
                    "fileSizeBytes",
                    "file_size_bytes",
                    "file-size-bytes",
                    // Round 64 Area A F5: size /
                    // fileSize / downloadSize /
                    // contentLength name the
                    // same size (twins too,
                    // first valid wins).
                    "size", "fileSize",
                    "file_size", "file-size",
                    "downloadSize",
                    "download_size",
                    "download-size",
                    "contentLength",
                    "content_length",
                    "content-length"
                ).firstNotNullOfOrNull { key ->
                    BackupCodec.boundedLong(
                        obj, key,
                        1L..Long.MAX_VALUE / 4
                    )
                }

                if (versionCode <= 0 || versionName.isEmpty() ||
                    !isUsableDownloadUrl(downloadUrl)
                ) {
                    null
                } else {
                    AppUpdateInfo(
                        versionCode = versionCode,
                        versionName = versionName,
                        downloadUrl = downloadUrl,
                        changelog = changelog,
                        isForced = isForced,
                        sha256 = sha256,
                        sizeBytes = sizeBytes
                    )
                }
            } catch (_: Exception) {
                null
            }
        }

        fun serialize(info: AppUpdateInfo): String {
            return JSONObject().apply {
                put("versionCode", info.versionCode)
                put("versionName", info.versionName)
                put("apkUrl", info.downloadUrl)
                put("changelog", info.changelog)
                put("isForced", info.isForced)
                info.sha256?.let { put("sha256", it) }
                info.sizeBytes?.let { put("sizeBytes", it) }
            }.toString()
        }
    }
}

private val Context.updatePrefs by preferencesDataStore(name = "update_prefs")

object AppUpdateManager {
    const val LATER_COOLDOWN_MILLIS = 10L * 60L * 1000L
    private val KEY_DISMISSED_DATE = stringPreferencesKey("update_dismissed_date")
    private val KEY_DISMISSED_AT_MILLIS = longPreferencesKey("update_dismissed_at_millis")
    private val KEY_DISMISSED_VERSION = intPreferencesKey("update_dismissed_version")
    private val KEY_CACHED_UPDATE_JSON = stringPreferencesKey("cached_update_json")
    private val KEY_LATEST_APK_URL = stringPreferencesKey("latest_apk_url")
    private val KEY_LATEST_APK_VERSION_NAME = stringPreferencesKey("latest_apk_version_name")
    private val KEY_PENDING_DOWNLOAD_ID = longPreferencesKey("pending_download_id")

    // Round 32 Area A F1: download generation fence.
    // A cancel used to race the download it meant to
    // stop: with no active id yet (cancel before the
    // first Downloading emission) the async
    // clearPendingDownload(null) read could land AFTER
    // a fresh download persisted its id and remove the
    // fresh row; and an enqueue that landed after the
    // cancel kept downloading and posted the 7001
    // install item for a cancelled download. Every
    // download observation now begins a generation;
    // cancel marks THAT generation synchronously, and
    // downloadApk re-checks the mark after enqueue +
    // persist (removing its own row), while
    // clearPendingDownload only acts when no newer
    // generation has begun since the cancel intent.
    // The mutex serializes enqueue+persist against
    // clear's read+remove so the two cannot interleave
    // halfway (a clear removing the row a fresh
    // download just re-attached to).
    private val downloadGeneration =
        java.util.concurrent.atomic.AtomicLong(0L)
    private val cancelledDownloadGeneration =
        java.util.concurrent.atomic.AtomicLong(-1L)
    private val downloadStateMutex = Mutex()

    // Round 34 Area A F1: ONE guard for every
    // updatePrefs DataStore touch. A corrupt store
    // file throws on data.first()/edit; the guarded
    // sites (saveCachedUpdate etc.) survived it, but
    // markDismissedForLater ("Later" tap), the
    // downloadApk persist edits ("Update now", after
    // enqueue — orphan DownloadManager row) and
    // cleanupStaleUpdateDownloads (a newer remote
    // never surfaced) crashed/blocked. Reads fall
    // back, edits are dropped; cancellation always
    // propagates. Internal for tests.
    internal suspend fun <T> guardUpdatePrefsRead(
        fallback: T,
        read: suspend () -> T
    ): T = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        fallback
    }

    internal suspend fun guardUpdatePrefsEdit(
        edit: suspend () -> Unit
    ) {
        try {
            edit()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /** Begin a download observation; returns its generation. */
    fun beginDownloadGeneration(): Long =
        downloadGeneration.incrementAndGet()

    fun currentDownloadGeneration(): Long =
        downloadGeneration.get()

    /** Mark [generation] (and anything older) cancelled. */
    fun cancelDownloadGeneration(generation: Long) {
        cancelledDownloadGeneration.accumulateAndGet(
            generation
        ) { current, mark -> maxOf(current, mark) }
    }

    internal fun isDownloadGenerationCancelled(
        generation: Long
    ): Boolean =
        generation <= cancelledDownloadGeneration.get()

    // Round 32 Area A F1: test seam — runs right after
    // dm.enqueue, before the cancelled re-check, so a
    // test can land a cancel in exactly that window.
    internal var afterEnqueueHookForTest: ((Long) -> Unit)? =
        null

    internal enum class ClearPendingDecision {
        SKIP_STALE_GENERATION,
        SKIP_NEWER_PERSISTED,
        REMOVE_AND_CLEAR
    }

    /**
     * Round 32 Area A F1: what clearPendingDownload may
     * do, pure for tests. A generation newer than the
     * cancel intent means a fresh download began after
     * it — never touch anything. A persisted id that
     * differs from the expected one is that fresh
     * download's row — never touch it. Otherwise
     * (matching id, nothing persisted, or the snapshot
     * read FAILED with a known expected id — the old
     * code early-returned there and its unconditional
     * clear was unreachable) remove the row and clear
     * the pref.
     */
    internal fun clearPendingDecision(
        generationStale: Boolean,
        readFailed: Boolean,
        persistedId: Long?,
        expectedDownloadId: Long?
    ): ClearPendingDecision = when {
        generationStale ->
            ClearPendingDecision.SKIP_STALE_GENERATION
        !readFailed && persistedId != null &&
            expectedDownloadId != null &&
            persistedId != expectedDownloadId ->
            ClearPendingDecision.SKIP_NEWER_PERSISTED
        else -> ClearPendingDecision.REMOVE_AND_CLEAR
    }

    // Round 31 Area A F2: progress in the tray while
    // downloading, but NO DownloadManager "completed"
    // item — VISIBILITY_VISIBLE_NOTIFY_COMPLETED
    // duplicated the app's own install tray item
    // (7001, posted by the completion receiver) and
    // the DM copy lingered after install/cancel. The
    // update stays noticeable: DM progress + 7001.
    internal const val UPDATE_DOWNLOAD_VISIBILITY =
        DownloadManager.Request.VISIBILITY_VISIBLE

    @Volatile
    private var dismissedVersionInSession: Int = 0

    @Volatile
    private var latestApkUrlMemory: String? = null

    @Volatile
    private var latestApkVersionNameMemory: String? = null

    private val defaultSource: UpdateSource = DriveVersionJsonUpdateSource()

    // Round 28 Area C (P3): test seam, same pattern as
    // shareTargetOverrideForTest — the UPDATE-announcement
    // tap feedback (latest vs could-not-check) is only
    // testable if the version.json fetch can be faked
    // without network.
    @Volatile
    private var updateSourceOverrideForTest: UpdateSource? = null

    private val source: UpdateSource
        get() = updateSourceOverrideForTest ?: defaultSource

    fun setUpdateSourceOverrideForTest(override: UpdateSource?) {
        updateSourceOverrideForTest = override
    }

    data class ShareDownloadTarget(
        val downloadUrl: String?,
        val versionName: String?
    )

    data class ProgressShareCardSpec(
        val todayCount: Long,
        val totalCount: Long,
        val targetCount: Long = 10_000_000L,
        val todayFormatted: String,
        val totalFormatted: String,
        val progressFraction: Float,
        val percentFormatted: String,
        val downloadUrl: String,
        val shareCaptionText: String,
        val renderedAtMillis: Long
    )

    @Volatile
    private var lastProgressCardSpecForTest: ProgressShareCardSpec? = null

    @Volatile
    private var lastProgressCardBitmapForTest: Bitmap? = null

    @Volatile
    private var lastShareModeForTest: String? = null

    @Volatile
    private var shareTargetOverrideForTest: ShareDownloadTarget? = null

    private val progressCardRenderCountForTest = java.util.concurrent.atomic.AtomicInteger(0)
    private val simpleShareCountForTest = java.util.concurrent.atomic.AtomicInteger(0)

    fun getLastProgressCardSpecForTest(): ProgressShareCardSpec? = lastProgressCardSpecForTest
    fun getLastProgressCardBitmapForTest(): Bitmap? = lastProgressCardBitmapForTest
    fun getLastShareModeForTest(): String? = lastShareModeForTest
    fun getProgressCardRenderCountForTest(): Int = progressCardRenderCountForTest.get()
    fun getSimpleShareCountForTest(): Int = simpleShareCountForTest.get()

    fun setShareTargetOverrideForTest(target: ShareDownloadTarget?) {
        shareTargetOverrideForTest = target
    }

    fun resetShareStateForTest(context: Context? = null) {
        lastProgressCardSpecForTest = null
        lastProgressCardBitmapForTest = null
        lastShareModeForTest = null
        shareTargetOverrideForTest = null
        progressCardRenderCountForTest.set(0)
        simpleShareCountForTest.set(0)
        if (context != null) {
            runCatching {
                File(File(context.applicationContext.cacheDir, "share"), PROGRESS_CARD_FILE_NAME).delete()
            }
        }
    }

    fun resolveEffectiveShareDownloadUrl(rawUrl: String? = null): String {
        // Round 36 Area A F3: bounded like parse —
        // a legacy over-cap URL falls through to
        // the next candidate instead of being
        // shared whole.
        // Round 39 Area A F3: raw length judged
        // before trim at every candidate.
        val candidate = DriveVersionJsonUpdateSource
            .boundedTrimmedDownloadUrl(rawUrl)
            ?: DriveVersionJsonUpdateSource
                .boundedTrimmedDownloadUrl(
                    shareTargetOverrideForTest?.downloadUrl
                )
            ?: DriveVersionJsonUpdateSource
                .boundedTrimmedDownloadUrl(
                    latestApkUrlMemory
                )
        return candidate ?: ""
    }

    private const val PROGRESS_CARD_FILE_NAME = "progress_share_card.png"
    private const val ONE_CRORE_TARGET = 10_000_000L

    // Round 33 Area A F1: a null update used to mean
    // both "checked, already latest" and "fetch failed,
    // nothing cached" — the VM claimed latest and
    // cancelled the 7001 tray item on a failed fetch.
    // The outcome separates proven no-update (the
    // remote answered, not newer) from fetch failure.
    enum class UpdateCheckOutcome {
        UPDATE_AVAILABLE, NO_UPDATE, FETCH_FAILED
    }

    data class UpdateCheckResult(
        val update: AppUpdateInfo?,
        val outcome: UpdateCheckOutcome
    )

    /** Pure classification for tests. */
    internal fun classifyUpdateCheck(
        remote: AppUpdateInfo?,
        installedVersionCode: Int,
        resolvedUpdate: AppUpdateInfo?
    ): UpdateCheckResult = when {
        remote == null -> UpdateCheckResult(
            resolvedUpdate,
            UpdateCheckOutcome.FETCH_FAILED
        )
        remote.versionCode > installedVersionCode ->
            UpdateCheckResult(
                resolvedUpdate ?: remote,
                UpdateCheckOutcome.UPDATE_AVAILABLE
            )
        else -> UpdateCheckResult(
            null, UpdateCheckOutcome.NO_UPDATE
        )
    }

    suspend fun checkForUpdateWithOutcome(
        context: Context,
        installedVersionCode: Int = BuildConfig.VERSION_CODE
    ): UpdateCheckResult {
        val remote = source.fetchLatestRelease()
        val resolved = applyFetchedRelease(
            context, installedVersionCode, remote
        )
        return classifyUpdateCheck(
            remote, installedVersionCode, resolved
        )
    }

    suspend fun checkForUpdate(
        context: Context,
        installedVersionCode: Int = BuildConfig.VERSION_CODE
    ): AppUpdateInfo? =
        checkForUpdateWithOutcome(
            context, installedVersionCode
        ).update

    /** S-P3-5: exposes the raw version.json fetch so the daily worker can
     * tell "could not check" apart from "no update available". */
    suspend fun fetchLatestReleaseInfo(): AppUpdateInfo? = source.fetchLatestRelease()

    /** Applies an already-fetched release: refreshes the cached APK link
     * and returns the update when the fetched version is newer. */
    suspend fun applyFetchedRelease(
        context: Context,
        installedVersionCode: Int = BuildConfig.VERSION_CODE,
        remote: AppUpdateInfo?
    ): AppUpdateInfo? {
        if (remote == null) {
            return getCachedAvailableUpdate(context, installedVersionCode)
        }
        if (DriveVersionJsonUpdateSource
                .isUsableDownloadUrl(remote.downloadUrl)) {
            latestApkUrlMemory = remote.downloadUrl
            latestApkVersionNameMemory = remote.versionName.takeIf { it.isNotBlank() }
            saveLatestApkInfo(context, remote.downloadUrl, remote.versionName)
        }
        return if (remote.versionCode > installedVersionCode) {
            saveCachedUpdate(context, remote)
            cleanupStaleUpdateDownloads(context, remote.versionCode)
            remote
        } else {
            clearCachedUpdate(context)
            cleanupStaleUpdateDownloads(context, null)
            null
        }
    }

    suspend fun resolveShareDownloadUrl(context: Context): String? =
        resolveShareDownloadTarget(context).downloadUrl

    suspend fun resolveShareDownloadTarget(context: Context): ShareDownloadTarget = withContext(Dispatchers.IO) {
        shareTargetOverrideForTest?.let { return@withContext it }
        // S-P3-4: warm in-memory link first — sharing must not wait up to
        // 2.5s on a live version.json fetch when we already know the URL.
        // Home-open checks refresh this cache, so it is at most one
        // session stale; the live fetch below still runs when it is empty.
        val warmUrl = DriveVersionJsonUpdateSource
            .boundedTrimmedDownloadUrl(latestApkUrlMemory)
            .orEmpty()
        val warmVersion = DriveVersionJsonUpdateSource
            .boundedTrimmedVersionName(
                latestApkVersionNameMemory
            )
        if (warmUrl.isNotEmpty()) {
            return@withContext ShareDownloadTarget(
                downloadUrl = warmUrl,
                versionName = warmVersion ?: BuildConfig.VERSION_NAME
            )
        }
        val remote = withTimeoutOrNull(2_500L) { source.fetchLatestRelease() }
        if (remote != null && DriveVersionJsonUpdateSource
                .isUsableDownloadUrl(remote.downloadUrl)) {
            val remoteVersion = remote.versionName.trim().takeIf { it.isNotEmpty() }
            latestApkUrlMemory = remote.downloadUrl
            latestApkVersionNameMemory = remoteVersion
            saveLatestApkInfo(context, remote.downloadUrl, remoteVersion)
            return@withContext ShareDownloadTarget(
                downloadUrl = remote.downloadUrl,
                versionName = remoteVersion ?: BuildConfig.VERSION_NAME
            )
        }

        val memUrl = DriveVersionJsonUpdateSource
            .boundedTrimmedDownloadUrl(latestApkUrlMemory)
            .orEmpty()
        val memVersion = DriveVersionJsonUpdateSource
            .boundedTrimmedVersionName(
                latestApkVersionNameMemory
            )
        if (memUrl.isNotEmpty()) {
            return@withContext ShareDownloadTarget(
                downloadUrl = memUrl,
                versionName = memVersion ?: BuildConfig.VERSION_NAME
            )
        }

        try {
            val prefs = guardUpdatePrefsRead<Preferences?>(null) {
                context.updatePrefs.data.first()
            } ?: return@withContext ShareDownloadTarget(
                downloadUrl = null,
                versionName = BuildConfig.VERSION_NAME
            )
            // Round 39 Area A F3: judge raw saved
            // length before trimming either field.
            val savedUrl = DriveVersionJsonUpdateSource
                .boundedTrimmedDownloadUrl(
                    prefs[KEY_LATEST_APK_URL]
                ).orEmpty()
            val savedVersion = DriveVersionJsonUpdateSource
                .boundedTrimmedVersionName(
                    prefs[KEY_LATEST_APK_VERSION_NAME]
                )
            if (savedUrl.isNotEmpty()) {
                latestApkUrlMemory = savedUrl
                latestApkVersionNameMemory = savedVersion
                return@withContext ShareDownloadTarget(
                    downloadUrl = savedUrl,
                    versionName = savedVersion ?: BuildConfig.VERSION_NAME
                )
            }
            val cachedRaw = prefs[KEY_CACHED_UPDATE_JSON]
            val parsed = cachedRaw?.let { DriveVersionJsonUpdateSource.parseVersionJson(it) }
            if (parsed != null && DriveVersionJsonUpdateSource
                .isUsableDownloadUrl(parsed.downloadUrl)) {
                val parsedVersion = parsed.versionName.trim().takeIf { it.isNotEmpty() }
                latestApkUrlMemory = parsed.downloadUrl
                latestApkVersionNameMemory = parsedVersion
                return@withContext ShareDownloadTarget(
                    downloadUrl = parsed.downloadUrl,
                    versionName = parsedVersion ?: BuildConfig.VERSION_NAME
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }

        ShareDownloadTarget(
            downloadUrl = null,
            versionName = BuildConfig.VERSION_NAME
        )
    }

    // Fix 131 (user order 13:49 PKT Nov 30): the shared text is the
    // owner's promo text, exactly as he sent it — headline, Iqbal lines,
    // app line, benefits (incl. the group line), invite, download line +
    // link. No version footer, no pointers: his text ends at the link.
    // versionName is kept for signature stability; his text carries none.
    fun buildShareText(
        downloadUrl: String?,
        versionName: String? = BuildConfig.VERSION_NAME
    ): String = buildString {
        appendLine(UpdateConfig.SHARE_APP_HEADER)
        appendLine()
        appendLine(UpdateConfig.SHARE_APP_HEADLINE)
        appendLine()
        appendLine(UpdateConfig.SHARE_APP_IQBAL_QUOTE)
        appendLine()
        appendLine(UpdateConfig.SHARE_APP_APP_LINE)
        appendLine()
        appendLine(UpdateConfig.SHARE_APP_BENEFIT_1)
        appendLine(UpdateConfig.SHARE_APP_BENEFIT_2)
        appendLine(UpdateConfig.SHARE_APP_BENEFIT_3)
        appendLine(UpdateConfig.SHARE_APP_BENEFIT_4)
        appendLine()
        appendLine(UpdateConfig.SHARE_APP_INVITE_CTA)
        appendLine()
        appendLine(UpdateConfig.SHARE_APP_DOWNLOAD_CTA)
        if (!downloadUrl.isNullOrBlank()) {
            append(downloadUrl)
        }
    }

    fun buildProgressShareCardSpec(
        todayCount: Long,
        totalCount: Long,
        downloadUrl: String? = null,
        nowMillis: Long = System.currentTimeMillis()
    ): ProgressShareCardSpec {
        val safeToday = todayCount.coerceAtLeast(0L)
        val safeTotal = totalCount.coerceAtLeast(0L)
        val numberFormat = java.text.NumberFormat.getNumberInstance(Locale.US)
        val todayFormatted = numberFormat.format(safeToday)
        val totalFormatted = numberFormat.format(safeTotal)
        val rawPercent = (safeTotal.toDouble() / ONE_CRORE_TARGET.toDouble()) * 100.0
        val clampedPercent = rawPercent.coerceIn(0.0, 100.0)
        val percentFormatted = String.format(Locale.US, "%.2f%%", clampedPercent)
        val progressFraction = (safeTotal.toDouble() / ONE_CRORE_TARGET.toDouble())
            .toFloat()
            .coerceIn(0f, 1f)
        val resolvedDownloadUrl = downloadUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: ""
        val caption = buildString {
            appendLine(UpdateConfig.SHARE_APP_HEADER)
            appendLine("Today: $todayFormatted · Total: $totalFormatted / 10,000,000 ($percentFormatted)")
            appendLine()
            if (!downloadUrl.isNullOrBlank()) appendLine(UpdateConfig.SHARE_APP_DOWNLOAD_CTA)
            if (resolvedDownloadUrl.isNotBlank()) {
                appendLine(resolvedDownloadUrl)
            }
        }.trim()
        return ProgressShareCardSpec(
            todayCount = safeToday,
            totalCount = safeTotal,
            targetCount = ONE_CRORE_TARGET,
            todayFormatted = todayFormatted,
            totalFormatted = totalFormatted,
            progressFraction = progressFraction,
            percentFormatted = percentFormatted,
            downloadUrl = resolvedDownloadUrl,
            shareCaptionText = caption,
            renderedAtMillis = nowMillis
        )
    }

    fun renderProgressShareCardBitmap(spec: ProgressShareCardSpec): Bitmap {
        val width = 1080
        val height = 1080
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // Strictly black & white / monochrome palette (R == G == B for every color)
        val pureWhite = Color.WHITE
        val pureBlack = Color.BLACK
        val subtextGrey = Color.rgb(85, 85, 85)
        val hairlineGrey = Color.rgb(224, 224, 224)
        val offWhite = Color.rgb(247, 247, 247)

        canvas.drawColor(pureWhite)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            color = pureBlack
        }
        val hairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = hairlineGrey
        }
        val fillBlackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = pureBlack
        }
        val fillOffWhitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = offWhite
        }
        val fillTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = hairlineGrey
        }

        // Outer monochrome frame
        canvas.drawRoundRect(36f, 36f, width - 36f, height - 36f, 36f, 36f, borderPaint)

        // Header label & Arabic blessing
        val headerLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pureBlack
            textSize = 30f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            letterSpacing = 0.08f
        }
        canvas.drawText("1 CRORE DUROOD TARGET", 96f, 126f, headerLabelPaint)

        val arabicPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = subtextGrey
            textSize = 32f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.NORMAL)
        }
        canvas.drawText("صَلُّوا عَلَيْهِ وَسَلِّمُوا تَسْلِيمًا ﷺ", 96f, 178f, arabicPaint)

        canvas.drawLine(96f, 214f, width - 96f, 214f, hairlinePaint)

        // Hero Section: TOTAL COUNT + % Badge
        val sectionLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = subtextGrey
            textSize = 26f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            letterSpacing = 0.06f
        }
        canvas.drawText("TOTAL COUNT", 96f, 286f, sectionLabelPaint)

        // Black pill badge for % progress on top-right of Hero section
        val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pureWhite
            textSize = 30f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val badgeWidth = 220f
        val badgeLeft = width - 96f - badgeWidth
        val badgeTop = 244f
        val badgeBottom = 304f
        canvas.drawRoundRect(badgeLeft, badgeTop, width - 96f, badgeBottom, 30f, 30f, fillBlackPaint)
        canvas.drawText(spec.percentFormatted, badgeLeft + badgeWidth / 2f, 285f, badgeTextPaint)

        // Giant Total number
        val totalNumberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pureBlack
            textSize = if (spec.totalFormatted.length > 9) 88f else 104f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
        }
        canvas.drawText(spec.totalFormatted, 96f, 412f, totalNumberPaint)

        val targetSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = subtextGrey
            textSize = 30f
        }
        canvas.drawText("out of 10,000,000 (1 Crore)", 96f, 466f, targetSubPaint)

        // Progress Bar toward 1 Crore
        val barLeft = 96f
        val barRight = width - 96f
        val barTop = 508f
        val barBottom = 532f
        canvas.drawRoundRect(barLeft, barTop, barRight, barBottom, 12f, 12f, fillTrackPaint)
        val visualFraction = if (spec.totalCount > 0L) {
            spec.progressFraction.coerceAtLeast(0.02f)
        } else {
            0f
        }
        if (visualFraction > 0f) {
            val fillRight = barLeft + (barRight - barLeft) * visualFraction
            canvas.drawRoundRect(barLeft, barTop, fillRight, barBottom, 12f, 12f, fillBlackPaint)
        }

        // Two side-by-side stat boxes: TODAY COUNT & % TOWARD 1 CRORE
        val boxTop = 584f
        val boxBottom = 796f
        val gap = 28f
        val boxWidth = (width - 192f - gap) / 2f
        val leftBoxRight = 96f + boxWidth
        val rightBoxLeft = leftBoxRight + gap
        val rightBoxRight = width - 96f

        canvas.drawRoundRect(96f, boxTop, leftBoxRight, boxBottom, 24f, 24f, fillOffWhitePaint)
        canvas.drawRoundRect(96f, boxTop, leftBoxRight, boxBottom, 24f, 24f, hairlinePaint)

        canvas.drawRoundRect(rightBoxLeft, boxTop, rightBoxRight, boxBottom, 24f, 24f, fillOffWhitePaint)
        canvas.drawRoundRect(rightBoxLeft, boxTop, rightBoxRight, boxBottom, 24f, 24f, hairlinePaint)

        canvas.drawText("TODAY COUNT", 132f, boxTop + 68f, sectionLabelPaint)
        val statValuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pureBlack
            textSize = 56f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
        }
        canvas.drawText(spec.todayFormatted, 132f, boxTop + 154f, statValuePaint)

        canvas.drawText("% OF 1 CRORE", rightBoxLeft + 36f, boxTop + 68f, sectionLabelPaint)
        canvas.drawText(spec.percentFormatted, rightBoxLeft + 36f, boxTop + 154f, statValuePaint)

        // Footer with App Download Link
        canvas.drawLine(96f, 846f, width - 96f, 846f, hairlinePaint)
        if (spec.downloadUrl.isNotBlank()) canvas.drawText("DOWNLOAD 1 CRORE APP", 96f, 902f, sectionLabelPaint)

        val linkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pureBlack
            textSize = 24f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
        }
        val linkDisplay = if (spec.downloadUrl.length > 58) {
            spec.downloadUrl.take(55) + "..."
        } else {
            spec.downloadUrl
        }
        canvas.drawText(linkDisplay, 96f, 954f, linkPaint)

        lastProgressCardSpecForTest = spec
        lastProgressCardBitmapForTest = bitmap
        return bitmap
    }

    suspend fun shareProgressCard(
        context: Context,
        todayCount: Long,
        totalCount: Long,
        downloadUrlOverride: String? = null
    ) {
        val appContext = context.applicationContext
        // Fix 248: the progress card carries the Drive link, never the
        // version.json/GitHub link. No version.json fetch here any more:
        // the link is fixed, so sharing never waits on the network.
        val resolvedUrl = resolveEffectiveShareDownloadUrl(downloadUrlOverride ?: UpdateConfig.SHARE_APP_DOWNLOAD_URL)
        val spec = buildProgressShareCardSpec(
            todayCount = todayCount,
            totalCount = totalCount,
            downloadUrl = resolvedUrl
        )
        val cardUri = withContext(Dispatchers.IO) {
            try {
                val shareDir = File(appContext.cacheDir, "share")
                if (!shareDir.exists()) {
                    shareDir.mkdirs()
                }
                // Always overwrite with a freshly rendered bitmap so numbers are NEVER cached/stale
                val cardFile = File(shareDir, PROGRESS_CARD_FILE_NAME)
                val bitmap = renderProgressShareCardBitmap(spec)
                FileOutputStream(cardFile, false).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.flush()
                }
                lastProgressCardBitmapForTest = bitmap
                FileProvider.getUriForFile(
                    appContext,
                    "${appContext.packageName}.fileprovider",
                    cardFile
                )
            } catch (_: Exception) {
                null
            }
        }
        lastProgressCardSpecForTest = spec
        lastShareModeForTest = "progress_card"
        progressCardRenderCountForTest.incrementAndGet()

        withContext(Dispatchers.Main) {
            if (cardUri != null) {
                try {
                    val clip = ClipData(
                        ClipDescription(
                            UpdateConfig.SHARE_APP_TEXT_TITLE,
                            arrayOf("image/png", ClipDescription.MIMETYPE_TEXT_PLAIN)
                        ),
                        ClipData.Item(spec.shareCaptionText, null, null, cardUri)
                    )
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, cardUri)
                        putExtra(Intent.EXTRA_TEXT, spec.shareCaptionText)
                        putExtra(Intent.EXTRA_TITLE, UpdateConfig.SHARE_APP_TEXT_TITLE)
                        putExtra(Intent.EXTRA_SUBJECT, UpdateConfig.SHARE_APP_TEXT_TITLE)
                        clipData = clip
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(sendIntent, UpdateConfig.SHARE_APP_TEXT_TITLE).apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        if (context !is android.app.Activity) {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    }
                    context.startActivity(chooser)
                    return@withContext
                } catch (_: Exception) {
                }
            }
            try {
                val textIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, spec.shareCaptionText)
                    putExtra(Intent.EXTRA_TITLE, UpdateConfig.SHARE_APP_TEXT_TITLE)
                    putExtra(Intent.EXTRA_SUBJECT, UpdateConfig.SHARE_APP_TEXT_TITLE)
                }
                val chooser = Intent.createChooser(textIntent, UpdateConfig.SHARE_APP_TEXT_TITLE).apply {
                    if (context !is android.app.Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                context.startActivity(chooser)
            } catch (_: Exception) {
            }
        }
    }

    suspend fun shareApp(context: Context) {
        lastShareModeForTest = "simple_progress"
        simpleShareCountForTest.incrementAndGet()
        val appContext = context.applicationContext
        val shareTarget = resolveShareDownloadTarget(appContext)
        // Fix 248: the shared text carries the Drive link, never the
        // version.json/GitHub link. The resolve call stays: its versionName
        // is kept for signature stability and it warms the update cache.
        val shareText = buildShareText(UpdateConfig.SHARE_APP_DOWNLOAD_URL, shareTarget.versionName)
        val logoUri = withContext(Dispatchers.IO) {
            prepareShareLogoUri(appContext)
        }

        withContext(Dispatchers.Main) {
            if (logoUri != null) {
                try {
                    val clip = ClipData(
                        ClipDescription(
                            UpdateConfig.SHARE_APP_TEXT_TITLE,
                            arrayOf("image/png", ClipDescription.MIMETYPE_TEXT_PLAIN)
                        ),
                        ClipData.Item(shareText, null, null, logoUri)
                    )
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, logoUri)
                        putExtra(Intent.EXTRA_TEXT, shareText)
                        putExtra(Intent.EXTRA_TITLE, UpdateConfig.SHARE_APP_TEXT_TITLE)
                        putExtra(Intent.EXTRA_SUBJECT, UpdateConfig.SHARE_APP_TEXT_TITLE)
                        clipData = clip
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(sendIntent, UpdateConfig.SHARE_APP_TEXT_TITLE).apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        if (context !is android.app.Activity) {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    }
                    context.startActivity(chooser)
                    return@withContext
                } catch (_: Exception) {
                    // Fall back to text-only share sheet if image sharing fails
                }
            }

            try {
                val textIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, shareText)
                    putExtra(Intent.EXTRA_TITLE, UpdateConfig.SHARE_APP_TEXT_TITLE)
                    putExtra(Intent.EXTRA_SUBJECT, UpdateConfig.SHARE_APP_TEXT_TITLE)
                }
                val chooser = Intent.createChooser(textIntent, UpdateConfig.SHARE_APP_TEXT_TITLE).apply {
                    if (context !is android.app.Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                context.startActivity(chooser)
            } catch (_: Exception) {
            }
        }
    }

    internal const val SHARE_LOGO_ASSET_VERSION = "v11_small_dot"

    internal fun resolveShareLogoDrawableResId(): Int = R.drawable.ic_one_crore_foreground

    internal fun prepareShareLogoUri(context: Context): Uri? {
        return try {
            val shareDir = File(context.cacheDir, "share")
            if (!shareDir.exists()) {
                shareDir.mkdirs()
            }
            val logoFile = File(shareDir, "1_crore_logo.png")
            val markerFile = File(shareDir, "1_crore_logo.version")
            val currentVersion = runCatching {
                if (markerFile.exists()) markerFile.readText().trim() else null
            }.getOrNull()
            if (!logoFile.exists() || logoFile.length() == 0L || currentVersion != SHARE_LOGO_ASSET_VERSION) {
                val fgBitmap = BitmapFactory.decodeResource(
                    context.resources,
                    resolveShareLogoDrawableResId()
                ) ?: return null
                val size = maxOf(fgBitmap.width, fgBitmap.height, 512)
                val combined = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(combined)
                canvas.drawColor(Color.BLACK)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                canvas.drawBitmap(fgBitmap, null, Rect(0, 0, size, size), paint)
                FileOutputStream(logoFile, false).use { out ->
                    combined.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.flush()
                }
                markerFile.writeText(SHARE_LOGO_ASSET_VERSION)
            }
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                logoFile
            )
        } catch (_: Exception) {
            null
        }
    }

    suspend fun getCachedAvailableUpdate(
        context: Context,
        installedVersionCode: Int = BuildConfig.VERSION_CODE
    ): AppUpdateInfo? {
        // Fix 316 (BUG-8): a corrupt/unreadable updatePrefs DataStore file
        // throws on .data.first() — that used to escape the ViewModel-init
        // launch and crash the app on open. Return null (no cached update)
        // instead; every caller is safe.
        val prefs = guardUpdatePrefsRead<Preferences?>(null) {
            context.updatePrefs.data.first()
        } ?: return null
        val raw = prefs[KEY_CACHED_UPDATE_JSON] ?: return null
        val parsed = DriveVersionJsonUpdateSource.parseVersionJson(raw)
        if (parsed != null && DriveVersionJsonUpdateSource
                .isUsableDownloadUrl(parsed.downloadUrl)) {
            latestApkUrlMemory = parsed.downloadUrl
            latestApkVersionNameMemory = parsed.versionName.takeIf { it.isNotBlank() }
        }
        if (parsed == null || parsed.versionCode <= installedVersionCode) {
            clearCachedUpdate(context)
            return null
        }
        return parsed
    }

    suspend fun shouldAutoShowDialog(
        context: Context,
        update: AppUpdateInfo,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        if (update.isForced) return true
        // Fix 316: same DataStore-read guard as getCachedAvailableUpdate —
        // on a corrupt prefs file behave as "no dismissal recorded" (show).
        val prefs = guardUpdatePrefsRead<Preferences?>(null) {
            context.updatePrefs.data.first()
        } ?: return true
        val dismissedVersion = prefs[KEY_DISMISSED_VERSION] ?: 0
        val dismissedAtMillis = prefs[KEY_DISMISSED_AT_MILLIS] ?: 0L
        // Fix 298: the in-session flag must not outlive the 10-min
        // cooldown — it used to suppress the dialog for the whole
        // process lifetime. Once the persisted dismissal is old
        // enough, the dialog shows again without a cold start.
        if (dismissedVersionInSession >= update.versionCode) {
            if (dismissedAtMillis <= 0L) return false
            val elapsed = nowMillis - dismissedAtMillis
            if (elapsed < LATER_COOLDOWN_MILLIS && elapsed >= 0L) return false
        }
        if (dismissedVersion < update.versionCode) return true

        if (dismissedAtMillis > 0L) {
            val elapsed = nowMillis - dismissedAtMillis
            return elapsed >= LATER_COOLDOWN_MILLIS || elapsed < 0L
        }
        // Fix 175 (Round 10 L5-P3-3a): a dismissal recorded by a pre-Fix-116
        // build has no dismissedAtMillis, so the old fallback ("dismissed
        // date != today") suppressed the dialog until tomorrow instead of
        // 10 minutes. Migrate it once: a legacy dismissal from today is
        // stamped at now, so the 10-minute cooldown applies from this check
        // on; a legacy dismissal from an earlier day is already past any
        // cooldown and shows the dialog at once.
        val dismissedDate = prefs[KEY_DISMISSED_DATE] ?: ""
        val today = LocalDate.now().toString()
        if (dismissedDate != today) return true
        guardUpdatePrefsEdit {
            context.updatePrefs.edit { mutable ->
                mutable[KEY_DISMISSED_AT_MILLIS] = nowMillis
            }
        }
        return false
    }

    // Fix 116 (Round 6 U-6-P3-6): renamed from markDismissedForToday —
    // "Later" re-shows the dialog after LATER_COOLDOWN_MILLIS (10 min),
    // not tomorrow. The DataStore keys keep their names so a dismissal
    // recorded by an older build still applies.
    suspend fun markDismissedForLater(
        context: Context,
        versionCode: Int,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        dismissedVersionInSession = versionCode
        // Round 34 Area A F1: a corrupt store must
        // not crash the "Later" tap — the in-session
        // dismissal above still applies.
        guardUpdatePrefsEdit {
            context.updatePrefs.edit { mutable ->
                mutable[KEY_DISMISSED_DATE] =
                    LocalDate.now().toString()
                mutable[KEY_DISMISSED_AT_MILLIS] = nowMillis
                mutable[KEY_DISMISSED_VERSION] = versionCode
            }
        }
    }

    fun clearSessionDismissalForTest() {
        dismissedVersionInSession = 0
    }

    suspend fun resetDismissedStateForTest(context: Context) {
        dismissedVersionInSession = 0
        context.updatePrefs.edit { mutable ->
            mutable.remove(KEY_DISMISSED_DATE)
            mutable.remove(KEY_DISMISSED_AT_MILLIS)
            mutable.remove(KEY_DISMISSED_VERSION)
        }
    }

    private suspend fun saveLatestApkInfo(context: Context, apkUrl: String, versionName: String?) {
        guardUpdatePrefsEdit {
            context.updatePrefs.edit { mutable ->
                mutable[KEY_LATEST_APK_URL] = apkUrl
                val trimmedVersion = versionName?.trim().orEmpty()
                if (trimmedVersion.isNotEmpty()) {
                    mutable[KEY_LATEST_APK_VERSION_NAME] = trimmedVersion
                }
            }
        }
    }

    private suspend fun saveCachedUpdate(context: Context, update: AppUpdateInfo) {
        // Bug-hunt 6 Dec 2026: guard the DataStore write like
        // saveLatestApkInfo above — a corrupt prefs file must never
        // throw out of the update check and crash the app.
        guardUpdatePrefsEdit {
            context.updatePrefs.edit { mutable ->
                mutable[KEY_CACHED_UPDATE_JSON] = DriveVersionJsonUpdateSource.serialize(update)
                if (DriveVersionJsonUpdateSource
                        .isUsableDownloadUrl(update.downloadUrl)) {
                    mutable[KEY_LATEST_APK_URL] = update.downloadUrl
                    if (update.versionName.isNotBlank()) {
                        mutable[KEY_LATEST_APK_VERSION_NAME] = update.versionName.trim()
                    }
                }
            }
        }
    }

    private suspend fun clearCachedUpdate(context: Context) {
        // Bug-hunt 6 Dec 2026: same guard as saveCachedUpdate.
        guardUpdatePrefsEdit {
            context.updatePrefs.edit { mutable ->
                mutable.remove(KEY_CACHED_UPDATE_JSON)
            }
        }
    }

    // Round 33 Area A F3: clear the pending-download
    // pref ONLY when it still holds the snapshot id
    // this caller judged. Four sites removed the key
    // unconditionally outside the Round 32 mutex — a
    // fresh download persisting its id between the
    // snapshot read and the clear lost its pref (its
    // row then looked orphaned / unresumable). The
    // check runs inside the DataStore edit, which is
    // atomic against the fresh download's persist
    // edit, and ids are never reused, so a different
    // stored id is always a newer download's.
    internal fun shouldClearPendingId(
        storedId: Long?,
        snapshotId: Long?
    ): Boolean =
        snapshotId != null && storedId == snapshotId

    internal suspend fun clearPendingDownloadIdIfMatches(
        context: Context,
        snapshotId: Long?
    ) {
        if (snapshotId == null) return
        guardUpdatePrefsEdit {
            context.applicationContext.updatePrefs.edit {
                if (shouldClearPendingId(
                        it[KEY_PENDING_DOWNLOAD_ID],
                        snapshotId
                    )
                ) {
                    it.remove(KEY_PENDING_DOWNLOAD_ID)
                }
            }
        }
    }

    // Test seams for the F3 fence above.
    internal suspend fun setPendingDownloadIdForTest(
        context: Context,
        downloadId: Long?
    ) {
        context.applicationContext.updatePrefs.edit {
            if (downloadId == null) {
                it.remove(KEY_PENDING_DOWNLOAD_ID)
            } else {
                it[KEY_PENDING_DOWNLOAD_ID] = downloadId
            }
        }
    }

    internal suspend fun pendingDownloadIdForTest(
        context: Context
    ): Long? =
        context.applicationContext.updatePrefs.data
            .first()[KEY_PENDING_DOWNLOAD_ID]

    suspend fun findCompletedDownload(
        context: Context,
        expectedVersionCode: Int? = null,
        expected: AppUpdateInfo? = null
    ): Pair<Long, File>? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val dm = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return@withContext null
        // Fix 316 (BUG-8): guard the DataStore read — corrupt updatePrefs
        // must not crash the init launch that calls this.
        val persistedId = guardUpdatePrefsRead<Long?>(null) {
            appContext.updatePrefs.data.first()[KEY_PENDING_DOWNLOAD_ID]
        } ?: return@withContext null
        if (persistedId <= 0L) return@withContext null

        var status = -1
        var localUri: String? = null
        dm.query(DownloadManager.Query().setFilterById(persistedId))?.use { cursor ->
            if (cursor.moveToFirst()) {
                status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val uriIndex = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
                if (uriIndex >= 0) {
                    localUri = cursor.getString(uriIndex)
                }
            }
        }
        if (status != DownloadManager.STATUS_SUCCESSFUL) return@withContext null

        val downloadsDir = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return@withContext null
        val candidateFile = if (expectedVersionCode != null) {
            File(downloadsDir, "1crore-update-$expectedVersionCode.apk")
        } else {
            val uriPath = localUri?.let { runCatching { Uri.parse(it).path }.getOrNull() }
            val uriFile = uriPath?.let { File(it) }
            if (uriFile != null && uriFile.name.startsWith("1crore-update-") && uriFile.name.endsWith(".apk")) {
                uriFile
            } else {
                downloadsDir.listFiles()
                    ?.filter { it.name.startsWith("1crore-update-") && it.name.endsWith(".apk") }
                    ?.maxByOrNull { it.lastModified() }
            }
        } ?: return@withContext null

        // Fix R3-U-P2-1 (Round 3): the fresh-download path checks the
        // version.json fingerprint (size + SHA-256) but this remembered-
        // APK path only ran isValidApkFile — a same-versionCode republish
        // would install the stale remembered file. Compare against the
        // expected release too; a mismatch is treated as invalid (deleted
        // below) so the next download fetches the new bytes.
        if (!candidateFile.exists() || candidateFile.length() == 0L || !isValidApkFile(appContext, candidateFile) ||
            !matchesExpectedRelease(candidateFile, expected, appContext)
        ) {
            if (expectedVersionCode != null) {
                runCatching { if (candidateFile.exists()) candidateFile.delete() }
                runCatching { dm.remove(persistedId) }
                // Round 33 Area A F3: snapshot-fenced.
                clearPendingDownloadIdIfMatches(
                    appContext, persistedId
                )
            }
            return@withContext null
        }

        persistedId to candidateFile
    }

    // Round 1 U-P2-5: public so MainViewModel can re-attach the UI to an
    // in-progress download when the app reopens after being killed mid-download.
    suspend fun findResumableDownloadId(context: Context): Long {
        val dm = context.applicationContext.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return -1L
        // Fix 316 (BUG-9): guard the DataStore read — corrupt updatePrefs
        // must not crash the nested launch that calls this.
        val persistedId = guardUpdatePrefsRead<Long?>(null) {
            context.applicationContext.updatePrefs.data.first()[KEY_PENDING_DOWNLOAD_ID]
        } ?: return -1L
        if (persistedId <= 0L) return -1L
        var status = -1
        dm.query(DownloadManager.Query().setFilterById(persistedId))?.use { cursor ->
            if (cursor.moveToFirst()) {
                status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            }
        }
        return if (status == DownloadManager.STATUS_RUNNING || status == DownloadManager.STATUS_PAUSED || status == DownloadManager.STATUS_PENDING) {
            persistedId
        } else {
            // Round 33 Area A F3: snapshot-fenced
            // (also safe inside downloadApk's mutex —
            // no lock is taken here).
            clearPendingDownloadIdIfMatches(
                context, persistedId
            )
            -1L
        }
    }

    fun downloadApk(
        context: Context,
        update: AppUpdateInfo,
        generation: Long = beginDownloadGeneration()
    ): Flow<ApkDownloadState> = flow {
        // Round 32 Area A F1: cancelled before it even
        // started (cancel tapped during the pre-download
        // sync) — never enqueue, never emit Ready.
        if (isDownloadGenerationCancelled(generation)) {
            emit(ApkDownloadState.Failed("Download was cancelled."))
            return@flow
        }
        // Round 36 Area A F3: bounded too — an
        // over-cap URL fails here with the same
        // message instead of dying in enqueue.
        // Round 53 Area A (F3): enqueue the
        // normalized form (lowercase scheme,
        // percent-encoded suffix), never the raw
        // spelling the judge merely accepted.
        val downloadUrl = DriveVersionJsonUpdateSource
            .boundedTrimmedDownloadUrl(update.downloadUrl)
        if (downloadUrl == null) {
            emit(ApkDownloadState.Failed("Invalid APK download link."))
            return@flow
        }

        val appContext = context.applicationContext
        val downloadsDir = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        if (downloadsDir == null) {
            emit(ApkDownloadState.Failed("Storage is unavailable for downloading updates."))
            return@flow
        }
        if (!downloadsDir.exists()) {
            downloadsDir.mkdirs()
        }

        val fileName = "1crore-update-${update.versionCode}.apk"
        val destFile = File(downloadsDir, fileName)
        val completedDownload = findCompletedDownload(appContext, update.versionCode, expected = update)
        if (completedDownload != null) {
            // Round 32 Area A F1: a cancel landing during
            // the completed-file check must not resurrect
            // the install offer.
            if (isDownloadGenerationCancelled(generation)) {
                emit(ApkDownloadState.Failed("Download was cancelled."))
                return@flow
            }
            val (_, existingFile) = completedDownload
            if (canInstallPackages(appContext)) {
                emit(ApkDownloadState.ReadyToInstall(existingFile))
            } else {
                emit(ApkDownloadState.NeedsInstallPermission(existingFile))
            }
            return@flow
        }

        val dm = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        if (dm == null) {
            emit(ApkDownloadState.Failed("DownloadManager is unavailable on this device."))
            return@flow
        }

        // Round 32 Area A F1: resume-check + enqueue +
        // persist under the same mutex clearPendingDownload
        // holds for read+remove, with the generation mark
        // re-checked inside. A cancel that landed while
        // this flow was still preparing (no Downloading
        // emission yet, so the VM had no active id) now
        // removes the just-enqueued / re-attached row
        // itself instead of letting it run to a 7001 post.
        val downloadId = downloadStateMutex.withLock {
            val resumedId = findResumableDownloadId(appContext)
            if (resumedId < 0L && destFile.exists()) {
                destFile.delete()
            }
            val id = if (resumedId > 0L) resumedId else try {
                val request = DownloadManager.Request(Uri.parse(downloadUrl)).apply {
                    setTitle("1 Crore ${update.versionName}")
                    setDescription("Downloading app update")
                    setMimeType("application/vnd.android.package-archive")
                    setNotificationVisibility(UPDATE_DOWNLOAD_VISIBILITY)
                    setDestinationInExternalFilesDir(appContext, Environment.DIRECTORY_DOWNLOADS, fileName)
                    setAllowedOverMetered(true)
                    setAllowedOverRoaming(false)
                }
                val enqueuedId = dm.enqueue(request)
                afterEnqueueHookForTest?.invoke(enqueuedId)
                enqueuedId
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Round 37 Area A F1: capped at emission
                // — the raw provider message was rendered
                // whole (assertive live region) above the
                // update dialog's buttons. Blank/absent
                // keeps the plain fallback wording.
                emit(
                    ApkDownloadState.Failed(
                        capErrorDetailTextOrNull(
                            e.localizedMessage
                        ) ?: "Could not start APK download."
                    )
                )
                return@flow
            }
            if (resumedId < 0L) {
                // Round 34 Area A F1: a corrupt store
                // must not crash "Update now" after
                // enqueue (orphan DM row, no observer).
                // The download continues observed; only
                // resume-after-kill loses the id.
                guardUpdatePrefsEdit {
                    appContext.updatePrefs.edit {
                        it[KEY_PENDING_DOWNLOAD_ID] = id
                    }
                }
            }
            if (isDownloadGenerationCancelled(generation)) {
                runCatching { dm.remove(id) }
                runCatching { if (destFile.exists()) destFile.delete() }
                guardUpdatePrefsEdit {
                    appContext.updatePrefs.edit {
                        if (it[KEY_PENDING_DOWNLOAD_ID] == id) {
                            it.remove(KEY_PENDING_DOWNLOAD_ID)
                        }
                    }
                }
                emit(ApkDownloadState.Failed("Download was cancelled."))
                return@flow
            }
            id
        }
emit(ApkDownloadState.Downloading(downloadId, bytesDownloaded = 0L, totalBytes = -1L))

        val query = DownloadManager.Query().setFilterById(downloadId)
        var lastProgressBytes = 0L
        var lastProgressAtMillis = System.currentTimeMillis()
        // Fix 122 (Round 7 U-P2-2): last emitted download progress percent,
        // for the >=1% emission throttle below.
        var lastEmittedProgressPct = -1
        try {
            while (true) {
                var status = -1
                var bytesDownloaded = 0L
                var totalBytes = -1L
                var reason = 0
                var hasRow = false

                dm.query(query)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        hasRow = true
                        status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                        bytesDownloaded = cursor.getLong(
                            cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                        )
                        totalBytes = cursor.getLong(
                            cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                        )
                        reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    }
                }

                if (!hasRow) {
                    runCatching { if (destFile.exists()) destFile.delete() }
                    // Round 35 Area A F4: the row is
                    // gone, so the persisted id is
                    // dead too — leaving it made the
                    // next check chase a vanished
                    // download. Snapshot-fenced
                    // (Round 33 F3) so a newer
                    // download's id is never cleared.
                    clearPendingDownloadIdIfMatches(
                        appContext, downloadId
                    )
                    emit(ApkDownloadState.Failed("Download was cancelled."))
                    break
                }

                when (status) {
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        // Round 1 U-P2-3: a fresh download is also checked
                        // against the release fingerprint from version.json
                        // (size + SHA-256) before the install is offered.
                        if (!destFile.exists() || destFile.length() == 0L || !isValidApkFile(appContext, destFile) || !matchesExpectedRelease(destFile, update, appContext)) {
                            runCatching { destFile.delete() }
                            runCatching { dm.remove(downloadId) }
                            // Round 33 Area A F3:
                            // snapshot-fenced.
                            clearPendingDownloadIdIfMatches(
                                appContext, downloadId
                            )
                            emit(
                                ApkDownloadState.Failed(
                                    "Downloaded file is not a valid APK package. Check the release APK URL."
                                )
                            )
                        } else if (canInstallPackages(appContext)) {
                            emit(ApkDownloadState.ReadyToInstall(destFile))
                        } else {
                            emit(ApkDownloadState.NeedsInstallPermission(destFile))
                        }
                        break
                    }

                    DownloadManager.STATUS_FAILED -> {
                        runCatching { dm.remove(downloadId) }
                        runCatching { if (destFile.exists()) destFile.delete() }
                        // Round 35 Area A F4: row + file
                        // removed but the persisted id
                        // stayed, unlike the invalid-APK
                        // path. Clear it snapshot-fenced
                        // (Round 33 F3) so a newer
                        // download's id survives.
                        clearPendingDownloadIdIfMatches(
                            appContext, downloadId
                        )
                        emit(ApkDownloadState.Failed(mapFailureReason(reason)))
                        break
                    }

                    else -> {
                        if (bytesDownloaded > lastProgressBytes) {
                        lastProgressBytes = bytesDownloaded
                        lastProgressAtMillis = System.currentTimeMillis()
                    // Round 1 U-P2-4: the stall timeout used to cover only
                    // STATUS_RUNNING, so a PAUSED (e.g. waiting for network)
                    // or PENDING download sat on "Downloading..." forever with
                    // no progress and no error. No bytes for 60s in ANY
                    // non-terminal state now fails with a clear message.
                    } else if (System.currentTimeMillis() - lastProgressAtMillis > 60_000L) {
                        // U-P3-1: a stalled download used to be destroyed here
                        // (DM row removed, partial file deleted, persisted id
                        // cleared) — so retrying re-downloaded the full ~27 MB
                        // from zero. DownloadManager keeps a stalled download
                        // alive and resumes it on its own when the network
                        // returns, so leave the row, the partial file and the
                        // persisted id in place: the next downloadApk call
                        // re-attaches to this same id via
                        // findResumableDownloadId and continues from the bytes
                        // already fetched. Only the observation ends here.
                        emit(ApkDownloadState.Failed("Download paused — check your connection and tap to resume.", resumable = true))
                        break
                    }
                    // Fix 122 (Round 7 U-P2-2): progress used to emit ~3x/sec
                    // into the shared uiState, recomposing the whole tree
                    // for minutes while the user counts. Emit only on a
                    // >=1% change (or completion) — the progress bar cannot
                    // show finer steps anyway.
                    val progressPct =
                        if (totalBytes > 0) (bytesDownloaded * 100 / totalBytes).toInt() else 0
                    // Fix 129 (Round 8 P3-3): when the size is unknown
                    // (totalBytes == -1) the second clause was always true,
                    // so every poll emitted — guard it on a known size.
                    if (progressPct != lastEmittedProgressPct || (totalBytes > 0 && bytesDownloaded >= totalBytes)) {
                        lastEmittedProgressPct = progressPct
                        emit(ApkDownloadState.Downloading(downloadId, bytesDownloaded, totalBytes))
                    }
                    }
                }

                delay(350L)
            }
        } catch (e: CancellationException) {
            // Fix 175 (Round 10 L5-P3-3b): the old handler deleted the
            // DownloadManager row + partial file on cancellation, while the
            // stall path preserves them for resume — so a cancelled
            // observation re-downloaded the full ~27 MB from zero. Preserve
            // the row, the partial file and the persisted id like the stall
            // path: the next downloadApk call re-attaches via
            // findResumableDownloadId and continues from the bytes already
            // fetched. Only the observation ends here. (A deliberate user
            // cancel still cleans up through cancelDownload, not here.)
            throw e
        }
    }.flowOn(Dispatchers.IO)

    /**
     * U-P3-4: a superseded or rolled-back release left its ~27 MB APK and its
     * persisted DownloadManager id behind — orphans that piled up in
     * storage. Whenever a fresh version.json is read, forget the persisted
     * download unless its row still points at the kept version's file, and
     * delete every 1crore-update-*.apk except the kept one. The DM row is
     * removed BEFORE the files, so a superseded in-flight download is
     * stopped before its partial file is deleted. An in-flight download
     * for the kept version is never touched.
     */
    suspend fun cleanupStaleUpdateDownloads(context: Context, keepVersionCode: Int?) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val keepName = keepVersionCode?.let { "1crore-update-$it.apk" }
        val dm = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        // Round 34 Area A F1: a corrupt store read
        // as "no persisted id" — the stale-file
        // sweep below still runs, and applyFetched-
        // Release still surfaces the newer remote
        // instead of throwing out of the check.
        val persistedId = guardUpdatePrefsRead<Long?>(null) {
            appContext.updatePrefs.data.first()[KEY_PENDING_DOWNLOAD_ID]
        }
        if (dm != null && persistedId != null && persistedId > 0L) {
            var keepRow = false
            dm.query(DownloadManager.Query().setFilterById(persistedId))?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val uriIndex = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
                    val localUri = if (uriIndex >= 0) cursor.getString(uriIndex) else null
                    val fileName = localUri?.substringAfterLast('/')
                    keepRow = keepName != null && fileName == keepName
                }
            }
            if (!keepRow) {
                runCatching { dm.remove(persistedId) }
                // Round 33 Area A F3: snapshot-fenced.
                clearPendingDownloadIdIfMatches(
                    appContext, persistedId
                )
            }
        }
        val downloadsDir = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return@withContext
        downloadsDir.listFiles()?.forEach { file ->
            if (file.name.startsWith("1crore-update-") && file.name.endsWith(".apk") && file.name != keepName) {
                runCatching { file.delete() }
            }
        }
    }

    /**
     * U-P3-3: forget a persisted download id (damaged
     * file, superseded version) so the next attempt
     * re-downloads fresh.
     *
     * Round 31 Area A F2: also remove the
     * DownloadManager ROW. Clearing only the pref
     * left the row (and its tray/Downloads entry)
     * behind on the damaged-APK and cancel paths —
     * the file was deleted under a live DM entry.
     * [expectedDownloadId] is the id the caller knows
     * it is abandoning: if a newer download has
     * already persisted a different id, nothing is
     * touched, so a late cleanup can never kill the
     * fresh download. The pref is likewise only
     * cleared when it still holds the snapshot id.
     */
    suspend fun clearPendingDownload(
        context: Context,
        expectedDownloadId: Long? = null,
        expectedGeneration: Long? = null
    ) {
        val appContext = context.applicationContext
        // Round 32 Area A F1: serialized against
        // downloadApk's enqueue+persist, and fenced by
        // the generation captured at cancel intent — a
        // fresh download begun after the intent (newer
        // generation) is never removed, however late
        // this clear runs.
        downloadStateMutex.withLock {
            var readFailed = false
            val persistedId = try {
                appContext.updatePrefs.data.first()[KEY_PENDING_DOWNLOAD_ID]
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                readFailed = true
                null
            }
            val decision = clearPendingDecision(
                generationStale = expectedGeneration != null &&
                    currentDownloadGeneration() > expectedGeneration,
                readFailed = readFailed,
                persistedId = persistedId,
                expectedDownloadId = expectedDownloadId
            )
            if (decision != ClearPendingDecision.REMOVE_AND_CLEAR) {
                return@withLock
            }
            // The row to remove: the persisted one, or —
            // when nothing is persisted / the read failed
            // — the known expected id (Round 32: the old
            // read-failed + expected-id path returned
            // early and removed nothing).
            val rowId = persistedId ?: expectedDownloadId
            if (rowId != null && rowId > 0L) {
                removeDownloadManagerRow(appContext, rowId)
            }
            guardUpdatePrefsEdit {
                appContext.updatePrefs.edit {
                    // Clear only our snapshot; a failed
                    // snapshot read clears unconditionally
                    // — safe under the generation fence (no
                    // fresh download began after intent).
                    if (readFailed ||
                        it[KEY_PENDING_DOWNLOAD_ID] == persistedId
                    ) {
                        it.remove(KEY_PENDING_DOWNLOAD_ID)
                    }
                }
            }
        }
    }

    /**
     * Round 31 Area A F2: remove one DownloadManager
     * row (stops the download, deletes its file and
     * its tray/Downloads entry). Returns how many
     * rows were removed. Never throws.
     */
    internal fun removeDownloadManagerRow(
        context: Context,
        downloadId: Long?
    ): Int {
        if (downloadId == null || downloadId <= 0L) return 0
        return try {
            val dm = context.applicationContext
                .getSystemService(Context.DOWNLOAD_SERVICE)
                as? DownloadManager ?: return 0
            dm.remove(downloadId)
        } catch (_: Exception) {
            0
        }
    }

    fun cancelDownload(context: Context, downloadId: Long?, versionCode: Int? = null) {
        // Round 31 Area A F2: when the caller has no
        // active id (download finished / restored),
        // the persisted row is removed by the caller's
        // clearPendingDownload — this synchronous half
        // cannot read the DataStore.
        removeDownloadManagerRow(context, downloadId)
        cleanupPartialApkFiles(context, versionCode)
    }

    fun cleanupPartialApkFiles(context: Context, versionCode: Int? = null) {
        try {
            val downloadsDir = context.applicationContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return
            if (!downloadsDir.exists()) return
            if (versionCode != null) {
                val target = File(downloadsDir, "1crore-update-$versionCode.apk")
                if (target.exists()) target.delete()
            } else {
                downloadsDir.listFiles()?.forEach { file ->
                    if (file.name.startsWith("1crore-update-") && file.name.endsWith(".apk")) {
                        file.delete()
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallUnknownAppsSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return try {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File): Boolean {
        // U-P3-3: exists()/length alone is not enough — a file corrupted
        // after restore (partial write, storage glitch) used to reach the
        // system installer, which only showed a parse error. Re-validate
        // structure + package + signature here so every launch path is
        // covered, including the ones that already validated at restore.
        if (!apkFile.exists() || apkFile.length() == 0L || !isValidApkFile(context, apkFile)) return false
        return try {
            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun formatDownloadProgressText(bytesDownloaded: Long, totalBytes: Long): String {
        // Round 54 Area A (F4): a negative byte
        // count (DownloadManager's -1 unknown
        // sentinel reaching the formatter) read
        // "-1.0 MB" / "-0.0 MB" while the percent
        // already clamped to 0. Clamp the count
        // itself at format; legit counts are
        // byte-identical.
        val safeDownloaded = bytesDownloaded.coerceAtLeast(0L)
        val downloadedMb = String.format(Locale.US, "%.1f MB", safeDownloaded / (1024.0 * 1024.0))
        return if (totalBytes > 0L) {
            val totalMb = String.format(Locale.US, "%.1f MB", totalBytes / (1024.0 * 1024.0))
            val pct = ((safeDownloaded.toDouble() / totalBytes.toDouble()) * 100.0)
                .toInt()
                .coerceIn(0, 100)
            "Downloading $downloadedMb / $totalMb ($pct%)"
        } else {
            "Downloading update ($downloadedMb)..."
        }
    }

    internal fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    // Round 1 U-P2-3: the SHA-256 digests of the APK's signing certificates.
    // API 28+ reads apkContentsSigners; older APIs fall back to signatures.
    // Null when the certificates cannot be read at all.
    private fun signingDigests(packageInfo: PackageInfo?): Set<String>? {
        if (packageInfo == null) return null
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            packageInfo.signatures
        } ?: return null
        if (signatures.isEmpty()) return null
        return signatures.map { sha256Hex(it.toByteArray()) }.toSet()
    }

    // Round 1 U-P2-3: the downloaded APK must be signed with the SAME key as
    // the installed app. A same-package APK signed by anyone else can never
    // install as an update anyway — Android rejects it — so failing here
    // turns a confusing installer failure into a clean "not valid" message.
    internal fun hasMatchingSignature(context: Context, archiveInfo: PackageInfo?): Boolean {
        return try {
            val installed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNATURES
                )
            }
            val installedDigests = signingDigests(installed) ?: return false
            val archiveDigests = signingDigests(archiveInfo) ?: return false
            installedDigests == archiveDigests
        } catch (_: Exception) {
            false
        }
    }

    // Round 1 U-P2-3: size + SHA-256 against the release fingerprint from
    // version.json. Null expectations are skipped, so older version.json
    // files (no sha256/sizeBytes) still validate by package + signature.
    internal fun matchesExpectedRelease(file: File, expected: AppUpdateInfo?, context: Context? = null): Boolean {
        if (expected == null) return true
        // Fix 157: archive ka asal versionCode expected se match lazmi —
        // warna purana signed APK naye version ke naam par install offer
        // ho sakta tha (downgrade loop / ghalat version).
        if (context != null) {
            val archiveVersion = runCatching {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)?.longVersionCode
            }.getOrNull() ?: return false
            if (archiveVersion != expected.versionCode.toLong()) return false
        }
        if (expected.sizeBytes != null && file.length() != expected.sizeBytes) return false
        if (expected.sha256 != null) {
            val actual = runCatching {
                FileInputStream(file).use { input ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(8192)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        digest.update(buffer, 0, read)
                    }
                    digest.digest().joinToString("") { "%02x".format(it) }
                }
            }.getOrNull() ?: return false
            if (actual != expected.sha256) return false
        }
        return true
    }

    internal fun isValidApkFile(context: Context, file: File): Boolean {
        return try {
            if (!file.exists() || file.length() < 4L) return false
            val hasValidManifestZip = FileInputStream(file).use { input ->
                val header = ByteArray(2)
                input.read(header) == 2 &&
                    header[0] == 0x50.toByte() &&
                    header[1] == 0x4B.toByte() &&
                    java.util.zip.ZipFile(file).use { it.getEntry("AndroidManifest.xml") != null }
            }
            if (!hasValidManifestZip) return false
            val signingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_SIGNATURES
            }
            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    file.absolutePath,
                    PackageManager.PackageInfoFlags.of(signingFlags.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(file.absolutePath, signingFlags)
            }
            // R4-D-U1 (full) + Round 1 U-P2-3: a parseable APK is not enough —
            // the file must be OUR app's APK, signed with OUR key. Without the
            // package-name and signature match, any valid APK (wrong app,
            // tampered or re-signed file) passed validation.
            packageInfo != null &&
                packageInfo.packageName == context.packageName &&
                hasMatchingSignature(context, packageInfo)
        } catch (_: Exception) {
            false
        }
    }

    internal fun mapFailureReason(reason: Int): String {
        return when (reason) {
            DownloadManager.ERROR_INSUFFICIENT_SPACE -> "Not enough storage space to download update."
            DownloadManager.ERROR_CANNOT_RESUME -> "Download could not be resumed. Please try again."
            DownloadManager.ERROR_HTTP_DATA_ERROR,
            DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "Network error while downloading APK. Please try again."
            else -> "Could not download the update APK. Please check your connection and try again."
        }
    }
}
