package com.koedub.player

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min

/**
 * Zero-lag Hindi speech synthesizer & player.
 * Pre-renders upcoming Hindi lines into cached WAV files ahead of playback
 * via TextToSpeech.synthesizeToFile(), then plays them at ~0 ms delay with
 * automatic speed-fit and optional LoudnessEnhancer gain boost.
 */
class HindiDubEngine(private val ctx: Context, private val onReady: (Boolean, String) -> Unit) :
    TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    private val cacheDir = File(ctx.cacheDir, "koedub_wavs").apply { mkdirs() }
    private var activePlayer: MediaPlayer? = null
    private var enhancer: LoudnessEnhancer? = null
    private val readyFlag = AtomicBoolean(false)
    private val pendingSynth = mutableMapOf<String, (Boolean) -> Unit>()

    @Volatile
    var isSpeaking: Boolean = false
        private set

    init {
        tts = TextToSpeech(ctx.applicationContext, this)
    }

    override fun onInit(status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) {
            onReady(false, "Text-to-Speech unavailable on this device")
            return
        }
        val hindiLocale = Locale("hi", "IN")
        val langResult = engine.setLanguage(hindiLocale)
        val hasHindi = langResult != TextToSpeech.LANG_MISSING_DATA &&
            langResult != TextToSpeech.LANG_NOT_SUPPORTED

        if (hasHindi) {
            // Prefer a local hi-IN voice if available for lowest synthesis time
            engine.voices?.firstOrNull { it.locale.language == "hi" && !it.isNetworkConnectionRequired }?.let {
                engine.voice = it
            }
        }

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId?.startsWith("live_") == true) isSpeaking = true
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId?.startsWith("live_") == true) isSpeaking = false
                pendingSynth.remove(utteranceId)?.invoke(true)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId?.startsWith("live_") == true) isSpeaking = false
                pendingSynth.remove(utteranceId)?.invoke(false)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId?.startsWith("live_") == true) isSpeaking = false
                pendingSynth.remove(utteranceId)?.invoke(false)
            }
        })

        readyFlag.set(true)
        val voiceLabel = engine.voice?.name ?: if (hasHindi) "Hindi (hi-IN)" else "Default voice (install Hindi pack)"
        onReady(hasHindi, voiceLabel)
    }

    fun computeFitRate(hiText: String, cueDurationMs: Long, baseRate: Float): Float {
        val words = hiText.trim().split(Regex("\\s+")).count { it.isNotEmpty() }
        val estSec = max(0.7f, max(words / 2.6f, hiText.replace(" ", "").length / 13.0f)) / max(0.6f, baseRate)
        val availSec = max(0.8f, (cueDurationMs - 100L) / 1000f)
        if (estSec <= availSec) return baseRate
        return min(1.38f, baseRate * (estSec / availSec))
    }

    /**
     * Synthesizes [cue.hiText] into a local WAV file ahead of the playback timestamp.
     */
    suspend fun preSynthesize(cue: SubtitleCue, baseRate: Float): String? {
        if (!readyFlag.get() || cue.hiText.isBlank()) return null
        val safeName = cue.id.replace(Regex("[^a-zA-Z0-9_]"), "_")
        val outFile = File(cacheDir, "$safeName.wav")
        if (outFile.exists() && outFile.length() > 1000L) {
            return outFile.absolutePath
        }
        val engine = tts ?: return null
        val rate = computeFitRate(cue.hiText, cue.endMs - cue.startMs, baseRate)
        cue.fitRate = rate
        engine.setSpeechRate(rate)

        val uttId = "synth_$safeName"
        val ok = suspendCancellableCoroutine<Boolean> { cont ->
            pendingSynth[uttId] = { success ->
                if (cont.isActive) cont.resume(success)
            }
            val code = engine.synthesizeToFile(cue.hiText, null, outFile, uttId)
            if (code != TextToSpeech.SUCCESS) {
                pendingSynth.remove(uttId)
                if (cont.isActive) cont.resume(false)
            }
            cont.invokeOnCancellation { pendingSynth.remove(uttId) }
        }
        return if (ok && outFile.exists() && outFile.length() > 256L) outFile.absolutePath else null
    }

    /**
     * Plays a pre-cached WAV at near-zero latency, falling back to live TTS if not yet cached.
     */
    fun playCue(cue: SubtitleCue, boostPct: Int, videoSpeed: Float) {
        stopPlayback()
        val wav = cue.wavPath
        if (wav != null && File(wav).exists()) {
            try {
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(wav)
                    prepare()
                    val vol = (boostPct / 100f).coerceIn(0f, 1.0f)
                    setVolume(vol, vol)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && videoSpeed != 1.0f) {
                        playbackParams = PlaybackParams().setSpeed(videoSpeed.coerceIn(0.75f, 1.6f))
                    }
                    setOnCompletionListener {
                        isSpeaking = false
                    }
                    setOnErrorListener { _, _, _ ->
                        isSpeaking = false
                        true
                    }
                }
                if (boostPct > 100) {
                    try {
                        enhancer = LoudnessEnhancer(mp.audioSessionId).apply {
                            val mbGain = ((boostPct - 100) * 14).coerceIn(0, 700)
                            setTargetGain(mbGain)
                            enabled = true
                        }
                    } catch (_: Throwable) {
                    }
                }
                activePlayer = mp
                isSpeaking = true
                mp.start()
                return
            } catch (_: Throwable) {
                isSpeaking = false
            }
        }

        // Graceful fallback if line wasn't cached yet
        speakLive(cue.hiText, cue.fitRate * videoSpeed)
    }

    fun speakLive(text: String, rate: Float = 1.05f) {
        if (!readyFlag.get() || text.isBlank()) return
        tts?.setSpeechRate(rate.coerceIn(0.7f, 1.6f))
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "live_${System.currentTimeMillis()}")
    }

    fun stopPlayback() {
        isSpeaking = false
        try {
            enhancer?.release()
        } catch (_: Throwable) {
        }
        enhancer = null
        try {
            activePlayer?.stop()
            activePlayer?.release()
        } catch (_: Throwable) {
        }
        activePlayer = null
        try {
            tts?.stop()
        } catch (_: Throwable) {
        }
    }

    fun clearWavCache() {
        cacheDir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    fun release() {
        stopPlayback()
        try {
            tts?.shutdown()
        } catch (_: Throwable) {
        }
        tts = null
        clearWavCache()
    }
}
