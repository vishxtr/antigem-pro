package ai.antigem.data.voice

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Zero-beep OpenAI-compatible STT uploader (`/audio/transcriptions`) designed to pair
 * directly with [BeepFreeVoicePipeline]'s 16 kHz mono WAV chunks.
 * Works with Groq (`whisper-large-v3-turbo`), OpenAI (`whisper-1`), or any custom server.
 */
object SttUploadClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    fun buildEndpoint(baseUrl: String): String {
        val clean = baseUrl.trim().trimEnd('/')
        return when {
            clean.endsWith("/audio/transcriptions") -> clean
            clean.endsWith("/v1") -> "$clean/audio/transcriptions"
            else -> "$clean/v1/audio/transcriptions"
        }
    }

    fun transcribeWav(
        baseUrl: String,
        apiKey: String,
        wavBytes: ByteArray,
        model: String = "whisper-large-v3-turbo",
        language: String = ""
    ): Result<String> = runCatching {
        require(apiKey.isNotBlank()) { "STT API key is missing" }
        require(wavBytes.size > 44) { "WAV buffer is empty" }

        val form = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "speech.wav",
                wavBytes.toRequestBody("audio/wav".toMediaType())
            )
            .addFormDataPart("model", model)
            .apply {
                if (language.isNotBlank()) addFormDataPart("language", language.take(5))
            }
            .build()

        val req = Request.Builder()
            .url(buildEndpoint(baseUrl))
            .header("Authorization", "Bearer $apiKey")
            .post(form)
            .build()

        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("STT HTTP ${resp.code}: ${body.take(180)}")
            }
            JSONObject(body).optString("text", "").trim()
        }
    }
}
