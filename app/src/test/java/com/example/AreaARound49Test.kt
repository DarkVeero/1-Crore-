package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.qa.LocalDataSync
import com.example.qa.MAX_CONFIG_LANGUAGE_LENGTH
import com.example.qa.parseConfigLanguages
import com.example.update.DriveVersionJsonUpdateSource
import com.example.widget.WidgetAndFloatingBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 49 Area A regression tests (written, not
// run here — Gradle blocked in this cell).
//
// F1: boundedUidOrNull judged only raw length +
// non-blank, so a separator / NUL / control value
// ("a|b", "a/b") passed as a phantom counting
// identity — widget taps counted under a uid no
// account owns and were lost, and setActiveUserId
// took its signed-in branch for it. The trimmed
// value must now be the uid shape itself
// (1..128 of [A-Za-z0-9_-]).
//
// F2: parseVersionJson truncated / saturated its
// numbers — versionCode 149.9 read as 149 and
// 1e20 as Int.MAX; sizeBytes 1.9 read as 1 and
// 1e20 as Long.MAX, so release validation could
// never pass and looped. Both fields now go
// through the BackupCodec exact-integral sibling
// judges: fractional / saturating / wrapping
// values are rejected (versionCode fails the
// parse, the optional sizeBytes drops to null).
//
// F3: parseConfigLanguages span-capped entries
// at 16 before the Round 48 first-token alias
// judge, dropping "English (United States)" (23)
// and "Arabic (Saudi Arabia)" (21) — as the sole
// entry the picker was empty, while the import
// side (span 512) accepted both. The cap is 64.
@RunWith(RobolectricTestRunner::class)
class AreaARound49Test {

    // F1: real uid shapes pass, trimmed as before.
    @Test
    fun boundedUidAcceptsRealShapes() {
        for ((raw, expected) in listOf(
            "uid123" to "uid123",
            " uid123 " to "uid123",
            "a" to "a",
            "A" to "A",
            "0" to "0",
            "_" to "_",
            "-" to "-",
            "AbC-123_xYz" to "AbC-123_xYz",
            WidgetAndFloatingBridge.FALLBACK_USER_ID to
                WidgetAndFloatingBridge.FALLBACK_USER_ID,
            "a".repeat(128) to "a".repeat(128)
        )) {
            assertEquals(
                raw, expected,
                WidgetAndFloatingBridge
                    .boundedUidOrNull(raw)
            )
        }
    }

    // F1: separator / NUL / control / non-ASCII
    // values are absent, never a phantom uid.
    @Test
    fun boundedUidRejectsNonShapes() {
        for (raw in listOf(
            "a|b", "a/b", "a.b", "a@b", "a b", "a\tb",
            "a\nb", "a\u0000b", "a\u0001b", "a\u001Fb",
            "a\u007Fb", "a+b", "a=b", "a:b", "a#b",
            " a|b ", "\u00E9", "\u0627\u0631\u062F\u0648",
            "", "   ", "a".repeat(129),
            "x".repeat(100_000)
        )) {
            assertNull(
                raw,
                WidgetAndFloatingBridge
                    .boundedUidOrNull(raw)
            )
        }
        assertNull(
            WidgetAndFloatingBridge.boundedUidOrNull(null)
        )
    }

    // F1: a phantom override/stored/auth uid never
    // becomes the counting identity.
    @Test
    fun verifiedUserIdRejectsPhantom() {
        val noAuth = WidgetAndFloatingBridge
            .FirebaseIdentity(false, null)
        assertEquals(
            WidgetAndFloatingBridge.FALLBACK_USER_ID,
            WidgetAndFloatingBridge.verifiedUserId(
                "a|b", "a/b", noAuth, false
            )
        )
        // Phantom override reads absent: the real
        // stored uid counts, not the phantom.
        assertEquals(
            "uid_a",
            WidgetAndFloatingBridge.verifiedUserId(
                "a|b", "uid_a", noAuth, false
            )
        )
        val phantomAuth = WidgetAndFloatingBridge
            .FirebaseIdentity(true, "a\u0000b")
        assertEquals(
            WidgetAndFloatingBridge.FALLBACK_USER_ID,
            WidgetAndFloatingBridge.verifiedUserId(
                null, "uid_a", phantomAuth, false
            )
        )
        assertFalse(
            WidgetAndFloatingBridge
                .widgetTapIdentityStillValid(
                    "a|b", noAuth, false, "a|b"
                )
        )
        assertTrue(
            WidgetAndFloatingBridge
                .widgetTapIdentityStillValid(
                    "uid_a", noAuth, false, "uid_a"
                )
        )
    }

    // F1: setActiveUserId takes the signed-out
    // branch for a phantom uid (stored uid removed,
    // signed-out marker set), and the signed-in
    // branch again for a real uid.
    @Test
    fun setActiveUserIdPhantomSignsOut() {
        val context = ApplicationProvider
            .getApplicationContext<Context>()
        WidgetAndFloatingBridge.setActiveUserId(
            context, "uid_real"
        )
        assertEquals(
            "uid_real",
            WidgetAndFloatingBridge
                .getStoredActiveUserId(context)
        )
        assertFalse(
            WidgetAndFloatingBridge.isSignedOut(context)
        )
        WidgetAndFloatingBridge.setActiveUserId(
            context, "a|b"
        )
        assertNull(
            WidgetAndFloatingBridge
                .getStoredActiveUserId(context)
        )
        assertTrue(
            WidgetAndFloatingBridge.isSignedOut(context)
        )
        WidgetAndFloatingBridge.setActiveUserId(
            context, "uid_real"
        )
        assertEquals(
            "uid_real",
            WidgetAndFloatingBridge
                .getStoredActiveUserId(context)
        )
        assertFalse(
            WidgetAndFloatingBridge.isSignedOut(context)
        )
        WidgetAndFloatingBridge.setActiveUserId(
            context, null
        )
    }

    private fun versionJson(
        versionCode: String,
        extra: String = ""
    ): String =
        """{"versionCode":$versionCode,""" +
            """"versionName":"2.0",""" +
            """"apkUrl":"https://example.com/a.apk"""" +
            extra + "}"

    // F2: exact integral versionCodes parse as
    // before, in every exact form.
    @Test
    fun versionCodeExactIntegralParses() {
        for ((raw, expected) in listOf(
            "149" to 149,
            "149.0" to 149,
            "1.49e2" to 149,
            "\"149\"" to 149,
            "2147483647" to Int.MAX_VALUE
        )) {
            assertEquals(
                raw, expected,
                DriveVersionJsonUpdateSource
                    .parseVersionJson(versionJson(raw))
                    ?.versionCode
            )
        }
    }

    // F2: fractional / saturating / wrapping
    // versionCodes fail the parse whole — never
    // truncated to a published-looking code and
    // never saturated to an unreachable one.
    @Test
    fun versionCodeFractionalOrSaturatingRejected() {
        for (raw in listOf(
            "149.9", "149.5", "0.5", "1e20",
            "2147483648", "4294967297", "0", "-1",
            "-149.9", "\"149.9\"", "\"1e20\"",
            "true", "null"
        )) {
            assertNull(
                raw,
                DriveVersionJsonUpdateSource
                    .parseVersionJson(versionJson(raw))
            )
        }
    }

    // F2: exact sizeBytes is kept (both keys, the
    // fallback only when sizeBytes is absent/null).
    @Test
    fun sizeBytesExactIntegralKept() {
        assertEquals(
            12_345_678L,
            DriveVersionJsonUpdateSource.parseVersionJson(
                versionJson(
                    "149", ""","sizeBytes":12345678"""
                )
            )?.sizeBytes
        )
        assertEquals(
            12_345_678L,
            DriveVersionJsonUpdateSource.parseVersionJson(
                versionJson(
                    "149",
                    ""","sizeBytes":"12345678""""
                )
            )?.sizeBytes
        )
        assertEquals(
            999L,
            DriveVersionJsonUpdateSource.parseVersionJson(
                versionJson(
                    "149", ""","apkSizeBytes":999"""
                )
            )?.sizeBytes
        )
        assertEquals(
            999L,
            DriveVersionJsonUpdateSource.parseVersionJson(
                versionJson(
                    "149",
                    ""","sizeBytes":null,""" +
                        """"apkSizeBytes":999"""
                )
            )?.sizeBytes
        )
        // Serialize round-trip keeps the size.
        val parsed = DriveVersionJsonUpdateSource
            .parseVersionJson(
                versionJson(
                    "149", ""","sizeBytes":12345678"""
                )
            )!!
        assertEquals(
            parsed,
            DriveVersionJsonUpdateSource.parseVersionJson(
                DriveVersionJsonUpdateSource
                    .serialize(parsed)
            )
        )
    }

    // F2: a fractional / saturating size drops to
    // null (validation falls back, never loops on
    // a size no file can match); the update itself
    // still parses. Round 54 Area A (F2): a
    // present-but-malformed sizeBytes now falls
    // back to a valid apkSizeBytes (first-valid
    // alias, like apkUrl/sha256).
    @Test
    fun sizeBytesFractionalOrSaturatingDropped() {
        for (extra in listOf(
            ""","sizeBytes":1.9""",
            ""","sizeBytes":1e20""",
            ""","sizeBytes":9223372036854775807""",
            ""","sizeBytes":"1.9"""",
            ""","sizeBytes":0""",
            ""","sizeBytes":-5""",
            ""","apkSizeBytes":1.9"""
        )) {
            val parsed = DriveVersionJsonUpdateSource
                .parseVersionJson(
                    versionJson("149", extra)
                )
            assertEquals(extra, 149, parsed?.versionCode)
            assertNull(extra, parsed?.sizeBytes)
        }
        assertEquals(
            999L,
            DriveVersionJsonUpdateSource.parseVersionJson(
                versionJson(
                    "149",
                    ""","sizeBytes":1.9,"apkSizeBytes":999"""
                )
            )?.sizeBytes
        )
    }

    // F3: full region names reach the alias judge
    // — sole entries no longer empty the picker,
    // and config agrees with the import side.
    @Test
    fun configLanguagesFullRegionNames() {
        assertEquals(64, MAX_CONFIG_LANGUAGE_LENGTH)
        assertEquals(
            listOf("en"),
            parseConfigLanguages(
                mapOf(
                    "languages" to listOf(
                        "English (United States)"
                    )
                )
            )
        )
        assertEquals(
            listOf("ar"),
            parseConfigLanguages(
                mapOf(
                    "languages" to listOf(
                        "Arabic (Saudi Arabia)"
                    )
                )
            )
        )
        assertEquals(
            listOf("en", "ar", "ur"),
            parseConfigLanguages(
                mapOf(
                    "languages" to listOf(
                        "English (United States)",
                        "Arabic (Saudi Arabia)",
                        "Urdu (Pakistan)"
                    )
                )
            )
        )
        // Padded span is judged trimmed, as before.
        assertEquals(
            listOf("en"),
            parseConfigLanguages(
                mapOf(
                    "languages" to listOf(
                        "  English (United States)  "
                    )
                )
            )
        )
        for ((raw, expected) in listOf(
            "English (United States)" to "en",
            "Arabic (Saudi Arabia)" to "ar"
        )) {
            assertEquals(
                raw, expected,
                LocalDataSync
                    .canonicalImportLanguage(raw)
            )
        }
    }

    // F3: the 64 cap is the boundary — at cap the
    // name still canonicalises by first token,
    // past cap / mega / unknown sole entries still
    // fail closed (empty), and absent/empty still
    // defaults.
    @Test
    fun configLanguagesCapBoundaryFailClosed() {
        val atCap = "English (" + "x".repeat(54) + ")"
        assertEquals(64, atCap.length)
        assertEquals(
            listOf("en"),
            parseConfigLanguages(
                mapOf("languages" to listOf(atCap))
            )
        )
        val overCap = "English (" + "x".repeat(55) + ")"
        assertEquals(65, overCap.length)
        assertTrue(
            parseConfigLanguages(
                mapOf("languages" to listOf(overCap))
            ).isEmpty()
        )
        assertTrue(
            parseConfigLanguages(
                mapOf(
                    "languages" to listOf(
                        "English " + "x".repeat(100_000)
                    )
                )
            ).isEmpty()
        )
        assertTrue(
            parseConfigLanguages(
                mapOf(
                    "languages" to listOf(
                        "Spanish (Spain)"
                    )
                )
            ).isEmpty()
        )
        assertEquals(
            listOf("ur", "en", "ar"),
            parseConfigLanguages(emptyMap())
        )
        assertEquals(
            listOf("ur", "en", "ar"),
            parseConfigLanguages(
                mapOf(
                    "languages" to emptyList<String>()
                )
            )
        )
    }
}
