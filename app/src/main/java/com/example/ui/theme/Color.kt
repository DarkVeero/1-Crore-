package com.example.ui.theme

import androidx.compose.ui.graphics.Color

val PureWhite = Color(0xFFFFFFFF)
val PureBlack = Color(0xFF000000)
val OffWhite = Color(0xFFFAFAFA)
val SubtextGrey = Color(0xFF6B6B6B)
val HairlineGrey = Color(0xFFDADADA)
val FaintGridGrey = Color(0xFFF0F0F0)
val CleanerGridHairline = Color(0xFFF5F5F5)
val TrackGrey = Color(0xFFE6E6E6)
val ErrorRed = Color(0xFFD32F2F)

// Fix 323 Item F (9 Dec 2026, owner order): strict inverted B&W for
// the system-dark theme — phone dark → app dark, automatic. No new
// palette, just the light values inverted. Subtext is 0xFFB0B0B0, NOT
// the light 0xFF6B6B6B — that grey is unreadable on black.
val DarkCardGrey = Color(0xFF111111)
val DarkSubtleGrey = Color(0xFF1A1A1A)
val DarkGridHairline = Color(0xFF1A1A1A)
val DarkSubtextGrey = Color(0xFFB0B0B0)
val DarkHairlineGrey = Color(0xFF2A2A2A)
val DarkTrackGrey = Color(0xFF333333)
val DarkNavIndicatorGrey = Color(0xFF222222)
val DarkErrorRed = Color(0xFFEF5350)

// Fix R3-U-P3-1 (Round 3): the old red-theme constants below were dead
// code since Fix 43 removed the theme — only CharcoalDivider is used
// (MonochromeComponents.kt). Deleted: CharcoalBlack, BoneWhite,
// BarberRed, BoneWhiteSubtle, BoneWhiteHairline, BoneWhiteTrack,
// BoneWhiteMutedInk, CharcoalGridHairline, CharcoalSubtext.
// ErrorRed stays: it is the functional error colour (error text and
// borders), not a theme — errors in plain black would be unreadable.
val CharcoalDivider = Color(0xFF303030)
