package com.koedub.player

import android.content.Context

enum class CueStatus {
    PENDING,
    TRANSLATING,
    SYNTHESIZING,
    READY
}

enum class TranslationProvider(val label: String) {
    MLKIT("ML Kit Offline (EN → HI)"),
    MYMEMORY("MyMemory Free API"),
    GEMINI("Gemini API (Dub-Style)")
}

enum class HindiTone(val label: String) {
    CONVERSATIONAL("Conversational"),
    HINGLISH("Hinglish (Anime)"),
    PURE("Shuddh Hindi")
}

data class SubtitleCue(
    val id: String,
    val startMs: Long,
    var endMs: Long,
    val enText: String,
    var hiText: String = "",
    var wavPath: String? = null,
    var status: CueStatus = CueStatus.PENDING,
    var fitRate: Float = 1.05f,
    val source: String = "mp4"
)

data class AppSettings(
    var provider: TranslationProvider = TranslationProvider.MLKIT,
    var tone: HindiTone = HindiTone.CONVERSATIONAL,
    var geminiKey: String = "",
    var duckLevelPct: Int = 18,
    var hindiBoostPct: Int = 115,
    var lookaheadSec: Int = 12,
    var syncOffsetMs: Int = 0,
    var roiTopPct: Int = 78,
    var roiHeightPct: Int = 16,
    var scanIntervalMs: Long = 900L,
    var baseSpeechRate: Float = 1.05f,
    var showHindiText: Boolean = true,
    var dubEnabled: Boolean = true
) {
    companion object {
        private const val PREF = "koedub_prefs"

        fun load(ctx: Context): AppSettings {
            val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            val providerName = sp.getString("provider", TranslationProvider.MLKIT.name) ?: TranslationProvider.MLKIT.name
            val toneName = sp.getString("tone", HindiTone.CONVERSATIONAL.name) ?: HindiTone.CONVERSATIONAL.name
            return AppSettings(
                provider = runCatching { TranslationProvider.valueOf(providerName) }.getOrDefault(TranslationProvider.MLKIT),
                tone = runCatching { HindiTone.valueOf(toneName) }.getOrDefault(HindiTone.CONVERSATIONAL),
                geminiKey = sp.getString("gemini_key", "") ?: "",
                duckLevelPct = sp.getInt("duck_pct", 18),
                hindiBoostPct = sp.getInt("hindi_boost", 115),
                lookaheadSec = sp.getInt("lookahead_sec", 12),
                syncOffsetMs = sp.getInt("sync_offset_ms", 0),
                roiTopPct = sp.getInt("roi_top", 78),
                roiHeightPct = sp.getInt("roi_height", 16),
                scanIntervalMs = sp.getLong("scan_interval_ms", 900L),
                baseSpeechRate = sp.getFloat("base_rate", 1.05f),
                showHindiText = sp.getBoolean("show_hindi_text", true),
                dubEnabled = sp.getBoolean("dub_enabled", true)
            )
        }
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("provider", provider.name)
            .putString("tone", tone.name)
            .putString("gemini_key", geminiKey)
            .putInt("duck_pct", duckLevelPct)
            .putInt("hindi_boost", hindiBoostPct)
            .putInt("lookahead_sec", lookaheadSec)
            .putInt("sync_offset_ms", syncOffsetMs)
            .putInt("roi_top", roiTopPct)
            .putInt("roi_height", roiHeightPct)
            .putLong("scan_interval_ms", scanIntervalMs)
            .putFloat("base_rate", baseSpeechRate)
            .putBoolean("show_hindi_text", showHindiText)
            .putBoolean("dub_enabled", dubEnabled)
            .apply()
    }
}

fun formatTimeMs(ms: Long): String {
    val safe = ms.coerceAtLeast(0L)
    val totalSec = safe / 1000L
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    val hrs = mins / 60L
    return if (hrs > 0) {
        "%d:%02d:%02d".format(hrs, mins % 60L, secs)
    } else {
        "%02d:%02d".format(mins, secs)
    }
}
