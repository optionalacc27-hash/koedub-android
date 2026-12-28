package com.koedub.player

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class HindiTranslator {

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val mlkitTranslator: Translator by lazy {
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.HINDI)
            .build()
        Translation.getClient(options)
    }

    @Volatile
    var mlkitReady: Boolean = false
        private set

    suspend fun ensureMlKitModel(): Boolean = suspendCancellableCoroutine { cont ->
        val conditions = DownloadConditions.Builder().build()
        mlkitTranslator.downloadModelIfNeeded(conditions)
            .addOnSuccessListener {
                mlkitReady = true
                if (cont.isActive) cont.resume(true)
            }
            .addOnFailureListener {
                if (cont.isActive) cont.resume(false)
            }
    }

    suspend fun translate(text: String, settings: AppSettings): String {
        val clean = text.trim()
        if (clean.isEmpty()) return ""
        return when (settings.provider) {
            TranslationProvider.MLKIT -> translateMlKit(clean)
            TranslationProvider.MYMEMORY -> translateMyMemory(clean)
            TranslationProvider.GEMINI -> translateGemini(clean, settings)
        }
    }

    private suspend fun translateMlKit(text: String): String {
        if (!mlkitReady) {
            val ok = ensureMlKitModel()
            if (!ok) return translateMyMemory(text)
        }
        return suspendCancellableCoroutine { cont ->
            mlkitTranslator.translate(text)
                .addOnSuccessListener { res ->
                    if (cont.isActive) cont.resume(res.trim())
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume(text)
                }
        }
    }

    private suspend fun translateMyMemory(text: String): String = withContext(Dispatchers.IO) {
        try {
            val enc = URLEncoder.encode(text, "UTF-8")
            val req = Request.Builder()
                .url("https://api.mymemory.translated.net/get?q=$enc&langpair=en|hi")
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext text
                val body = resp.body?.string() ?: return@withContext text
                val json = JSONObject(body)
                json.optJSONObject("responseData")?.optString("translatedText")?.trim()?.ifEmpty { text } ?: text
            }
        } catch (_: Throwable) {
            text
        }
    }

    private suspend fun translateGemini(text: String, settings: AppSettings): String = withContext(Dispatchers.IO) {
        val key = settings.geminiKey.trim()
        if (key.isEmpty()) return@withContext translateMlKit(text)
        try {
            val toneDesc = when (settings.tone) {
                HindiTone.CONVERSATIONAL -> "natural, concise spoken Hindi in Devanagari (anime dubbing style matching short lip duration)"
                HindiTone.HINGLISH -> "natural casual Hinglish in Roman script"
                HindiTone.PURE -> "clean expressive Hindi in Devanagari"
            }
            val prompt = "Translate this anime subtitle line into $toneDesc. Return ONLY the translated line with no quotes or notes.\nLine: \"$text\""
            val payload = JSONObject().put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", prompt))
                    )
                )
            )
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent?key=$key")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext translateMlKit(text)
                val body = resp.body?.string() ?: return@withContext translateMlKit(text)
                val out = JSONObject(body)
                    .optJSONArray("candidates")?.optJSONObject(0)
                    ?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)
                    ?.optString("text")?.trim()?.trim('"', '\'')
                if (!out.isNullOrEmpty()) out else translateMlKit(text)
            }
        } catch (_: Throwable) {
            translateMlKit(text)
        }
    }

    fun close() {
        try {
            mlkitTranslator.close()
        } catch (_: Throwable) {
        }
    }
}
