package de.entenmedia.duoapp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
    val JSON = "application/json; charset=utf-8".toMediaType()

    /** Blockierender Aufruf – nur aus Dispatchers.IO verwenden. */
    fun call(req: Request): Pair<Int, String> =
        client.newCall(req).execute().use { it.code to (it.body?.string() ?: "") }
}

/** Gleitendes Zeitfenster: nie mehr als [max] Anfragen in beliebigen 60 Sekunden. */
class RateLimiter(@Volatile var max: Int, private val windowMs: Long = 60_000L) {
    private val stamps = ArrayDeque<Long>()
    private val mutex = Mutex()

    suspend fun acquire() {
        while (true) {
            var wait = 0L
            mutex.withLock {
                val now = System.currentTimeMillis()
                while (stamps.isNotEmpty() && now - stamps.first() >= windowMs) stamps.removeFirst()
                if (stamps.size < max) stamps.addLast(now)
                else wait = windowMs - (now - stamps.first()) + 100
            }
            if (wait == 0L) return
            delay(wait)
        }
    }
}

object Limits {
    /** Gemeinsames Limit für alle Nemotron-Anfragen (inkl. Wiederholungen). */
    val nv = RateLimiter(38)
}

class Nemotron(private val s: Prefs) {
    suspend fun chat(system: String, user: String, maxTokens: Int = 12000): String =
        withContext(Dispatchers.IO) {
            if (s.nvidiaKey.isBlank()) throw IOException("Kein NVIDIA-Schlüssel eingetragen")
            var lastErr = "unbekannt"
            for (attempt in 0..4) {
                Limits.nv.acquire()
                val body = JSONObject()
                    .put("model", s.nvidiaModel)
                    .put("temperature", 0.2)
                    .put("max_tokens", maxTokens)
                    .put(
                        "messages", JSONArray()
                            .put(JSONObject().put("role", "system").put("content", system))
                            .put(JSONObject().put("role", "user").put("content", user))
                    )
                val req = Request.Builder()
                    .url("https://integrate.api.nvidia.com/v1/chat/completions")
                    .header("Authorization", "Bearer ${s.nvidiaKey}")
                    .post(body.toString().toRequestBody(Http.JSON))
                    .build()
                val result = try {
                    Http.call(req)
                } catch (e: IOException) {
                    lastErr = e.message ?: "Netzwerkfehler"
                    delay(3000L * (attempt + 1))
                    null
                }
                if (result == null) continue
                val (code, text) = result
                if (code == 200) {
                    val msg = JSONObject(text).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                    return@withContext if (msg.isNull("content")) "" else msg.getString("content")
                }
                lastErr = "HTTP $code: ${text.take(300)}"
                if (code == 429 || code >= 500) {
                    delay(5000L * (attempt + 1))
                    continue
                }
                break
            }
            throw IOException("NVIDIA: $lastErr")
        }
}

class Gemini(private val s: Prefs) {
    private var idx = 0
    private val limiter = RateLimiter(10)

    suspend fun ask(system: String, user: String, json: Boolean = false): String =
        withContext(Dispatchers.IO) {
            val keys = listOf(s.geminiKey1, s.geminiKey2).filter { it.isNotBlank() }
            if (keys.isEmpty()) throw IOException("Kein Gemini-Schlüssel eingetragen")
            var lastErr = "unbekannt"
            for (attempt in 0 until keys.size * 3) {
                limiter.acquire()
                val key = keys[(idx + attempt) % keys.size]
                val body = JSONObject()
                    .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
                    .put(
                        "contents", JSONArray().put(
                            JSONObject().put("role", "user")
                                .put("parts", JSONArray().put(JSONObject().put("text", user)))
                        )
                    )
                if (json) body.put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
                val req = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/${s.geminiModel}:generateContent")
                    .header("x-goog-api-key", key)
                    .post(body.toString().toRequestBody(Http.JSON))
                    .build()
                val result = try {
                    Http.call(req)
                } catch (e: IOException) {
                    lastErr = e.message ?: "Netzwerkfehler"
                    delay(3000)
                    null
                }
                if (result == null) continue
                val (code, text) = result
                if (code == 200) {
                    val cands = JSONObject(text).optJSONArray("candidates")
                    if (cands == null || cands.length() == 0) throw IOException("Gemini: leere Antwort (${text.take(200)})")
                    val parts = cands.getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                    idx = (idx + attempt + 1) % keys.size
                    return@withContext buildString { for (i in 0 until parts.length()) append(parts.getJSONObject(i).optString("text")) }
                }
                lastErr = "HTTP $code: ${text.take(300)}"
                if (code == 429 || code == 403 || code >= 500) {
                    delay(4000)
                    continue
                }
                break
            }
            throw IOException("Gemini: $lastErr")
        }
}
