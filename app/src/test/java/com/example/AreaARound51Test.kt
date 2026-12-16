package com.example

import com.example.qa.boundedWebsiteButtonText
import org.junit.Assert.assertEquals
import org.junit.Test

// Round 51 Area A regression tests (written, not run here).
class AreaARound51Test {

    // P4: the AK Qurbat pill text was the one cloud
    // display string bypassing the boundedConfigString
    // format/bidi strip — an RLO in websiteButtonText
    // rendered spoofed and reached TalkBack through
    // the pill contentDescription.
    @Test
    fun websiteButtonTextStripsBidiAndFormatControls() {
        assertEquals(
            "Visit moc.elpmaxe",
            boundedWebsiteButtonText(
                "Visit\u202E moc.elpmaxe"
            )
        )
        assertEquals(
            "Visit akqurbat.com",
            boundedWebsiteButtonText(
                "\u2066Visit\u200E akqurbat.com\u2069"
            )
        )
        assertEquals(
            "Share",
            boundedWebsiteButtonText("Sh\u200Bare")
        )
        // Padding shielded by stripped controls at the
        // edges is trimmed like ordinary padding.
        assertEquals(
            "Visit",
            boundedWebsiteButtonText(
                "\u202E Visit \u202C"
            )
        )
    }

    // P4: a punctuation-only value left the clickable
    // pill with an empty spoken name (HomeScreen
    // trims trailing dots for TalkBack). Nothing
    // speakable — no letter or digit in any script —
    // falls back to the built-in default.
    @Test
    fun websiteButtonTextUnspeakableFallsBack() {
        assertEquals(
            "Coming Soon", boundedWebsiteButtonText("...")
        )
        assertEquals(
            "Coming Soon", boundedWebsiteButtonText(". . .")
        )
        assertEquals(
            "Coming Soon", boundedWebsiteButtonText("!!!")
        )
        assertEquals(
            "Coming Soon",
            boundedWebsiteButtonText("\u202E\u202C")
        )
        assertEquals(
            "Coming Soon",
            boundedWebsiteButtonText("\u064B\u064C")
        )
        assertEquals(
            "Coming Soon", boundedWebsiteButtonText(null)
        )
        assertEquals(
            "Coming Soon", boundedWebsiteButtonText("   ")
        )
    }

    // Legit pill text is preserved exactly: Urdu /
    // Arabic script (airaab included), digits, and a
    // trailing period (HomeScreen owns the spoken
    // dot-trimming, display keeps the period).
    @Test
    fun websiteButtonTextLegitPreserved() {
        assertEquals(
            "Visit akqurbat.com",
            boundedWebsiteButtonText(
                "  Visit akqurbat.com  "
            )
        )
        assertEquals(
            "Visit.",
            boundedWebsiteButtonText("Visit.")
        )
        assertEquals(
            "\u0648\u06CC\u0628 \u0633\u0627\u0626\u0679 " +
                "\u062F\u06CC\u06A9\u06BE\u06CC\u06BA",
            boundedWebsiteButtonText(
                "\u0648\u06CC\u0628 \u0633\u0627\u0626\u0679 " +
                    "\u062F\u06CC\u06A9\u06BE\u06CC\u06BA"
            )
        )
        assertEquals(
            "\u0632\u064F\u0631 \u0627\u0644\u0645\u0648\u0642\u0639",
            boundedWebsiteButtonText(
                "\u0632\u064F\u0631 \u0627\u0644\u0645\u0648\u0642\u0639"
            )
        )
        // Arabic-Indic digits alone are speakable.
        assertEquals(
            "\u0663\u0661\u0663",
            boundedWebsiteButtonText("\u0663\u0661\u0663")
        )
        // Supplementary-plane letters are speakable
        // (code-point judge, not Char-wise).
        assertEquals(
            "\uD835\uDD4D\uD835\uDD5A\uD835\uDD64\uD835\uDD5A\uD835\uDD65",
            boundedWebsiteButtonText(
                "\uD835\uDD4D\uD835\uDD5A\uD835\uDD64\uD835\uDD5A\uD835\uDD65"
            )
        )
        // Span cap unchanged: past 40 reads absent.
        assertEquals(
            "Coming Soon",
            boundedWebsiteButtonText("x".repeat(41))
        )
    }
}
