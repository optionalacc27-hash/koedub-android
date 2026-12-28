package com.koedub.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Lookahead hard-subtitle scanner for MP4 files whose English subtitles
 * are burned directly into the bottom pixels of the video frame.
 *
 * Uses MediaMetadataRetriever to peek ahead of playback time, crops only
 * the bottom ROI band, skips unchanged frames via luminance diffing, and
 * runs on-device ML Kit Text Recognition completely offline.
 */
class HardSubOcrScanner(private val ctx: Context) {

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var retriever: MediaMetadataRetriever? = null
    private var activeUri: Uri? = null
    private var lastLumaSig: IntArray? = null
    private var lastText: String = ""
    private var lastCueRef: SubtitleCue? = null

    fun prepare(uri: Uri) {
        release()
        try {
            retriever = MediaMetadataRetriever().apply {
                setDataSource(ctx, uri)
            }
            activeUri = uri
            lastLumaSig = null
            lastText = ""
            lastCueRef = null
        } catch (_: Throwable) {
            retriever = null
        }
    }

    fun resetTracking() {
        lastLumaSig = null
        lastText = ""
        lastCueRef = null
    }

    /**
     * Scans one frame at [timeMs] ahead of the playhead.
     * Returns a newly created [SubtitleCue] when a fresh burned-in line is found,
     * or null if the subtitle stayed identical or blank.
     */
    suspend fun scanAt(timeMs: Long, settings: AppSettings): SubtitleCue? {
        val mmr = retriever ?: return null
        val fullFrame = try {
            mmr.getFrameAtTime(timeMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.getFrameAtTime(timeMs * 1000L)
        } catch (_: Throwable) {
            null
        } ?: return null

        val roiBitmap = cropBottomRoi(fullFrame, settings.roiTopPct, settings.roiHeightPct)
        if (roiBitmap !== fullFrame) fullFrame.recycle()

        // Fast luminance frame-diff check to skip OCR on unchanged bottom bands
        val sig = computeLumaSignature(roiBitmap)
        val prev = lastLumaSig
        lastLumaSig = sig
        if (prev != null && averageDiff(prev, sig) < 8) {
            lastCueRef?.let { if (timeMs > it.endMs) it.endMs = (timeMs + settings.scanIntervalMs).coerceAtMost(it.startMs + 6000L) }
            roiBitmap.recycle()
            return null
        }

        val detected = recognizeText(roiBitmap)
        roiBitmap.recycle()

        val cleaned = normalizeOcrSubtitle(detected)
        if (cleaned.length < 2) {
            lastText = ""
            lastCueRef = null
            return null
        }

        // Deduplicate near-identical subtitle reads (e.g. slight compression flicker)
        if (isSimilar(cleaned, lastText)) {
            lastCueRef?.let { it.endMs = (timeMs + settings.scanIntervalMs).coerceAtMost(it.startMs + 7000L) }
            return null
        }

        lastText = cleaned
        val cue = SubtitleCue(
            id = "ocr_${timeMs}",
            startMs = timeMs,
            endMs = timeMs + 3200L,
            enText = cleaned,
            source = "ocr"
        )
        lastCueRef = cue
        return cue
    }

    private fun cropBottomRoi(src: Bitmap, topPct: Int, heightPct: Int): Bitmap {
        val w = src.width
        val h = src.height
        val x = (w * 0.05f).toInt().coerceIn(0, w - 1)
        val cropW = (w * 0.90f).toInt().coerceIn(1, w - x)
        val y = (h * (topPct / 100f)).toInt().coerceIn(0, h - 16)
        val cropH = (h * (heightPct / 100f)).toInt().coerceIn(16, h - y)
        return Bitmap.createBitmap(src, x, y, cropW, cropH)
    }

    private fun computeLumaSignature(bmp: Bitmap): IntArray {
        val cols = 32
        val rows = 8
        val small = Bitmap.createScaledBitmap(bmp, cols, rows, false)
        val out = IntArray(cols * rows)
        var idx = 0
        for (y in 0 until rows) {
            for (x in 0 until cols) {
                val c = small.getPixel(x, y)
                out[idx++] = (Color.red(c) * 30 + Color.green(c) * 59 + Color.blue(c) * 11) / 100
            }
        }
        if (small !== bmp) small.recycle()
        return out
    }

    private fun averageDiff(a: IntArray, b: IntArray): Int {
        if (a.size != b.size || a.isEmpty()) return 255
        var sum = 0
        for (i in a.indices) sum += abs(a[i] - b[i])
        return sum / a.size
    }

    private suspend fun recognizeText(bmp: Bitmap): String = suspendCancellableCoroutine { cont ->
        val img = InputImage.fromBitmap(bmp, 0)
        recognizer.process(img)
            .addOnSuccessListener { result ->
                if (cont.isActive) cont.resume(result.text ?: "")
            }
            .addOnFailureListener {
                if (cont.isActive) cont.resume("")
            }
    }

    private fun normalizeOcrSubtitle(raw: String): String {
        return raw.lines()
            .map { it.trim() }
            .filter { it.length >= 2 && it.any { ch -> ch.isLetter() } }
            .joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun isSimilar(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        val na = a.lowercase().replace(Regex("[^a-z0-9 ]"), "")
        val nb = b.lowercase().replace(Regex("[^a-z0-9 ]"), "")
        if (na == nb) return true
        val wordsA = na.split(" ").filter { it.isNotBlank() }.toSet()
        val wordsB = nb.split(" ").filter { it.isNotBlank() }.toSet()
        if (wordsA.isEmpty() || wordsB.isEmpty()) return false
        val overlap = wordsA.intersect(wordsB).size.toFloat()
        val denom = maxOf(wordsA.size, wordsB.size).toFloat()
        return (overlap / denom) >= 0.78f
    }

    fun release() {
        try {
            retriever?.release()
        } catch (_: Throwable) {
        }
        retriever = null
        activeUri = null
    }
}
