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

// Fix R3-U-P3-1 (Round 3): the old red-theme constants below were dead
// code since Fix 43 removed the theme — only CharcoalDivider is used
// (MonochromeComponents.kt). Deleted: CharcoalBlack, BoneWhite,
// BarberRed, BoneWhiteSubtle, BoneWhiteHairline, BoneWhiteTrack,
// BoneWhiteMutedInk, CharcoalGridHairline, CharcoalSubtext.
// ErrorRed stays: it is the functional error colour (error text and
// borders), not a theme — errors in plain black would be unreadable.
val CharcoalDivider = Color(0xFF303030)
