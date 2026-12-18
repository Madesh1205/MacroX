package com.example.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Single source of truth for user-facing formatting across Home, Library, Editor,
 * Floating Dock, Button Customization, and Diagnostics screens.
 */
object MacroFormatters {

    fun formatMacroCount(count: Int): String =
        if (count == 1) "1 macro" else "$count macros"

    fun formatActionCount(count: Int): String =
        if (count == 1) "1 action" else "$count actions"

    fun formatDuration(durationMs: Long): String {
        val safeMs = durationMs.coerceAtLeast(0L)
        return when {
            safeMs < 1_000L -> "${safeMs}ms"
            safeMs < 60_000L -> String.format(Locale.US, "%.1fs", safeMs / 1000.0)
            else -> {
                val totalSec = safeMs / 1000L
                val minutes = totalSec / 60L
                val seconds = totalSec % 60L
                if (minutes < 60L) {
                    String.format(Locale.US, "%dm %02ds", minutes, seconds)
                } else {
                    val hours = minutes / 60L
                    val remMinutes = minutes % 60L
                    String.format(Locale.US, "%dh %02dm", hours, remMinutes)
                }
            }
        }
    }

    fun formatSpeed(speed: Float): String {
        val safe = if (speed.isFinite()) speed.coerceIn(0.25f, 20f) else 1.0f
        return if (safe >= 10f && safe == safe.toInt().toFloat()) {
            "${safe.toInt()}x"
        } else {
            String.format(Locale.US, "%.1fx", safe)
        }
    }

    fun formatModifiedDate(timestampMs: Long): String {
        if (timestampMs <= 0L) return "Unknown"
        val formatter = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())
        return formatter.format(Date(timestampMs))
    }

    fun formatShortDateTime(timestampMs: Long): String {
        if (timestampMs <= 0L) return "Never"
        val formatter = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
        return formatter.format(Date(timestampMs))
    }

    /**
     * Prevents duplicated brand names such as "Samsung Samsung Galaxy S24" when
     * `Build.MODEL` already starts with `Build.MANUFACTURER`.
     */
    fun formatDeviceModel(manufacturer: String, model: String): String {
        val cleanMfg = manufacturer.trim()
        val cleanModel = model.trim()
        if (cleanModel.isEmpty()) {
            return cleanMfg.replaceFirstChar { it.uppercase(Locale.getDefault()) }.ifEmpty { "Android Device" }
        }
        if (cleanMfg.isEmpty()) return cleanModel

        val normalizedMfg = cleanMfg.replaceFirstChar { it.uppercase(Locale.getDefault()) }
        val normalizedModel = if (cleanModel.startsWith(cleanMfg, ignoreCase = true)) {
            val rest = cleanModel.substring(cleanMfg.length).trimStart()
            if (rest.isEmpty()) normalizedMfg else "$normalizedMfg $rest"
        } else {
            "$normalizedMfg $cleanModel"
        }
        return normalizedModel.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Removes potential tokens, keys, IPv4/IPv6 hosts, pairing payloads, local paths,
     * or query parameters before logging or displaying error summaries in Diagnostics.
     */
    fun scrubDiagnosticsText(raw: String?, maxLength: Int = 220): String? {
        if (raw.isNullOrBlank()) return null
        val scrubbed = raw
            .replace(Regex("(?i)WIFI:T:ADB;[^\\s]+"), "[redacted-adb-pairing]")
            .replace(Regex("adb-[A-Za-z0-9._-]+(?:\\._adb-tls-(?:pairing|connect)|-adb-tls-(?:pairing|connect))\\._tcp(?:\\.local\\.?)?"), "[redacted-adb-service]")
            .replace(Regex("(?i)(authorization\\s*[:=]\\s*(?:bearer|basic|token)\\s+)[^\\s,;]+"), "$1[redacted]")
            .replace(Regex("(?i)(\"(?:access_?token|refresh_?token|id_?token|token|secret|password|passwd|api_?key|auth_?token|pairing_?code|key)\"\\s*:\\s*)\"[^\"]+\""), "$1\"[redacted]\"")
            .replace(Regex("(?i)([?&](?:token|access_token|refresh_token|key|api_key|code|secret|auth|password|sig|signature)=)[^&\\s]+"), "$1[redacted]")
            .replace(Regex("(?i)(bearer\\s+|(?:access_?token|refresh_?token|id_?token|token|secret|password|passwd|api_?key|auth_?key|auth_?token|pairing[_ ]?code|key)\\s*[=:]\\s*)[\"']?[A-Za-z0-9._~+/=-]{4,}[\"']?"), "$1[redacted]")
            .replace(Regex("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{6,}\\b"), "[redacted-jwt]")
            .replace(Regex("\\b(?:AIza[0-9A-Za-z_-]{20,}|sk-[0-9A-Za-z_-]{12,}|gh[pousr]_[0-9A-Za-z]{20,}|github_pat_[0-9A-Za-z_]{20,})\\b"), "[redacted-key]")
            .replace(Regex("\\[[0-9a-fA-F:]+(?:%[A-Za-z0-9_.-]+)?](?::\\d{1,5})?"), "[redacted-host]")
            .replace(Regex("\\b\\d{1,3}(?:\\.\\d{1,3}){3}(?::\\d{1,5})?\\b"), "[redacted-host]")
            .replace(Regex("(?<![\\w:])(?:[0-9a-fA-F]{1,4}:){2,7}[0-9a-fA-F]{0,4}(?:%[A-Za-z0-9_.-]+)?(?::\\d{1,5})?|::(?:[0-9a-fA-F]{1,4}:){0,6}[0-9a-fA-F]{1,4}(?:%[A-Za-z0-9_.-]+)?|(?<![\\w:])::1(?::\\d{1,5})?"), "[redacted-host]")
            .replace(Regex("\\b[0-9a-fA-F]{24,}\\b"), "[redacted-id]")
            .replace(Regex("/data/(?:user|user_de|data)/[^\\s,;)\"']+"), "[app-storage]")
            .replace(Regex("/(?:storage/emulated/\\d+|sdcard|mnt/[^/\\s]+|data/local/tmp|home|Users|tmp|var)/[^\\s,;)\"']*"), "[redacted-path]")
            .replace(Regex("(?i)(?:[a-z]:\\\\|\\\\\\\\[a-z0-9_.-]+\\\\)[^\\s,;)\"']+"), "[redacted-path]")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (scrubbed.isEmpty()) return null
        return if (scrubbed.length > maxLength) {
            scrubbed.take(maxLength - 1).trimEnd() + "…"
        } else {
            scrubbed
        }
    }
}
