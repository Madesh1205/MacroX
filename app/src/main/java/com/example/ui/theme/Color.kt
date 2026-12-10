package com.example.ui.theme

import androidx.compose.ui.graphics.Color

// Modern Dark — Black & Electric Purple Design System
val ObsidianBg = Color(0xFF09090D)
val SurfacePrimary = Color(0xFF121118)
val SurfaceSecondary = Color(0xFF191622)
val SurfaceElevated = Color(0xFF211B2C)
val SurfaceDivider = Color(0xFF292431)

// Electric Purple Accent Scale
val ElectricPurple = Color(0xFF9B5CFF)
val BrightPurple = Color(0xFFB47AFF)
val MutedPurple = Color(0xFF7651B5)
val PurpleSubtle = Color(0xFF261C38)

// Text Hierarchy
val TextPrimary = Color(0xFFF5F2FA)
val TextSecondary = Color(0xFFA6A0B2)
val TextMuted = Color(0xFF706A7C)

// Semantic Status Colours
val StatusSuccess = Color(0xFF55D995)
val StatusError = Color(0xFFFF5C78)
val StatusWarning = Color(0xFFE8A849)
val StatusInfo = Color(0xFF64B5F6)

// Restrained Finger Track Colours (Timeline & Preview)
val FingerTrackColors = listOf(
    ElectricPurple,
    StatusSuccess,
    StatusInfo,
    StatusWarning,
    StatusError,
    BrightPurple
)

// Floating Macro Button Swatch Presets
val ButtonColorPresets = listOf(
    0xFF9B5CFFL to "Electric Purple",
    0xFFB47AFFL to "Bright Purple",
    0xFF55D995L to "Emerald",
    0xFF64B5F6L to "Cobalt",
    0xFFE8A849L to "Amber",
    0xFFFF5C78L to "Crimson"
)
