package de.entenmedia.duoapp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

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

/** Netzwerkaufruf, der beim Stopp (Abbruch der Coroutine) sofort abgebrochen wird. */
suspend fun Call.awaitResult(): Pair<Int, String> = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { this@awaitResult.cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            try {
                val r = response.use { it.code to (it.body?.string() ?: "") }
                if (cont.isActive) cont.resume(r)
            } catch (e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }
        }
    })
}

/** Gleitendes Zeitfenster: nie mehr als [max] Anfragen in beliebigen 60 Sekunden. */
class RateLimiter(@Volatile var max: Int, private val windowMs: Long = 60_000L) {
    private val stamps = ArrayDeque<Long>()
    private val lock = Any()

    private fun prune(now: Long) {
        while (stamps.isNotEmpty() && now - stamps.first() >= windowMs) stamps.removeFirst()
    }

    suspend fun acquire() {
        while (true) {
            val wait = synchronized(lock) {
                val now = System.currentTimeMillis()
                prune(now)
                if (stamps.size < max) {
                    stamps.addLast(now)
                    0L
                } else {
                    windowMs - (now - stamps.first()) + 100
                }
            }
            if (wait == 0L) return
            delay(wait)
        }
    }

    fun used(): Int = synchronized(lock) {
        prune(System.currentTimeMillis())
        stamps.size
    }
}

object Limits {
    /** Nemotron: hart auf höchstens 38 Anfragen/Minute begrenzt (Wiederholungen zählen mit). */
    val nv = RateLimiter(38)
    /** Gemini: bewusst sparsam, damit nichts überlastet wird. */
    val gm = RateLimiter(6)
}

private fun stripThink(t: String) = t.replace(Regex("(?s)<think>.*?</think>"), "")

class ChatResult(val text: String, val truncated: Boolean)

class Nemotron(private val s: Prefs, private val note: (String) -> Unit = {}) {
    private val client = Http.client.newBuilder().readTimeout(150, TimeUnit.SECONDS).build()

    suspend fun chat(system: String, user: String, maxTokens: Int = 16000, think: Boolean? = null): String =
        chatFull(system, user, maxTokens, think).text

    /**
     * think: true = Denkphase an, false = aus, null = Standard des Modells. Die empfohlenen Werte von NVIDIA
     * (temperature 1,0, top_p 0,95) werden gesendet. Lehnt der Zugang Zusatzparameter oder die Länge ab,
     * wird ohne sie wiederholt.
     */
    suspend fun chatFull(system: String, user: String, maxTokens: Int = 16000, think: Boolean? = null): ChatResult =
        withContext(Dispatchers.IO) {
            if (s.nvidiaKey.isBlank()) throw IOException("Kein NVIDIA-Schlüssel eingetragen")
            val chain = Catalog.chain(s)
            var idx = chain.indexOf(Catalog.active(s)).coerceAtLeast(0)
            var lastErr = "unbekannt"
            var mt = maxTokens
            var thinkNow = if (System.currentTimeMillis() < Catalog.thinkOffUntil) false else think
            for (attempt in 0..11) {
                Limits.nv.acquire()
                val model = chain[idx]
                val body = JSONObject()
                    .put("model", model)
                    .put("temperature", 1.0)
                    .put("top_p", 0.95)
                    .put("max_tokens", mt)
                    .put(
                        "messages", JSONArray()
                            .put(JSONObject().put("role", "system").put("content", system))
                            .put(JSONObject().put("role", "user").put("content", user))
                    )
                if (thinkNow != null && !Catalog.noExtras) {
                    body.put("chat_template_kwargs", JSONObject().put("enable_thinking", thinkNow))
                }
                val req = Request.Builder()
                    .url("https://integrate.api.nvidia.com/v1/chat/completions")
                    .header("Authorization", "Bearer ${s.nvidiaKey}")
                    .post(body.toString().toRequestBody(Http.JSON))
                    .build()
                val result = try {
                    client.newCall(req).awaitResult()
                } catch (e: IOException) {
                    lastErr = e.message ?: "Netzwerkfehler"
                    Health.nvidia = Status(3, "Netzwerk/Zeitüberschreitung – wiederholt")
                    if (e is java.net.SocketTimeoutException && thinkNow == true) {
                        thinkNow = false
                        Catalog.thinkOffUntil = System.currentTimeMillis() + 20 * 60_000L
                        note("NVIDIA antwortet nicht – die Denkphase bleibt 20 Minuten aus.")
                    }
                    delay(minOf(60_000L, 4_000L shl attempt))
                    null
                }
                if (result == null) continue
                val (code, text) = result
                if (code == 200) {
                    Health.nvidia = Status(1, "online")
                    val choice = JSONObject(text).getJSONArray("choices").getJSONObject(0)
                    val msg = choice.getJSONObject("message")
                    val cut = choice.optString("finish_reason") == "length"
                    return@withContext ChatResult(stripThink(if (msg.isNull("content")) "" else msg.getString("content")), cut)
                }
                lastErr = "HTTP $code ($model): ${text.take(300)}"
                Health.nvidia = statusForCode(code)
                if (code == 400 && thinkNow != null && !Catalog.noExtras &&
                    (text.contains("chat_template", true) || text.contains("enable_thinking", true) ||
                        text.contains("extra_forbidden", true) || text.contains("Extra inputs", true))
                ) {
                    Catalog.noExtras = true
                    note("Der NVIDIA-Zugang kennt die Denk-Option nicht – es geht ohne sie weiter.")
                    continue
                }
                if (code == 400 && mt > 8192 &&
                    (text.contains("max_tokens", true) || text.contains("max_completion_tokens", true) || text.contains("context", true))
                ) {
                    mt = 8192
                    continue
                }
                val unusable = code == 404 || (code == 400 && (
                    text.contains("DEGRADED", true) || text.contains("cannot be invoked", true) ||
                        text.contains("not found", true)))
                if (unusable && s.nvAuto && idx + 1 < chain.size) {
                    idx++
                    Catalog.sticky = chain[idx]
                    Catalog.stickyAt = System.currentTimeMillis()
                    note("NVIDIA-Modell ${chain[idx - 1]} ist gerade nicht nutzbar – wechsle zu ${chain[idx]}.")
                    continue
                }
                if (code == 429 || code >= 500) {
                    delay(minOf(60_000L, 5_000L shl attempt))
                    continue
                }
                break
            }
            throw IOException("NVIDIA: $lastErr")
        }
}

/** Gemini-Schlüssel, deren Tageslimit erreicht ist (für eine Stunde gesperrt). */
object GeminiBlock {
    val until = ConcurrentHashMap<String, Long>()
}

class Gemini(private val s: Prefs) {
    private var idx = 0
    private val client = Http.client.newBuilder().readTimeout(150, TimeUnit.SECONDS).build()

    suspend fun ask(system: String, user: String, json: Boolean = false): String =
        withContext(Dispatchers.IO) {
            val keys = listOf(s.geminiKey1, s.geminiKey2).filter { it.isNotBlank() }
            if (keys.isEmpty()) throw IOException("Kein Gemini-Schlüssel eingetragen")
            var lastErr = "unbekannt"
            val text = user.take(120_000)
            for (attempt in 0 until 6) {
                Limits.gm.acquire()
                val now = System.currentTimeMillis()
                val active = keys.filter { (GeminiBlock.until[it] ?: 0L) < now }
                if (active.isEmpty()) {
                    Health.gemini = Status(3, "Tageslimit erreicht")
                    throw IOException("Gemini: Tageslimit erreicht")
                }
                val key = active[(idx + attempt) % active.size]
                val body = JSONObject()
                    .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
                    .put(
                        "contents", JSONArray().put(
                            JSONObject().put("role", "user")
                                .put("parts", JSONArray().put(JSONObject().put("text", text)))
                        )
                    )
                if (json) body.put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
                val req = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/${s.geminiModel}:generateContent")
                    .header("x-goog-api-key", key)
                    .post(body.toString().toRequestBody(Http.JSON))
                    .build()
                val result = try {
                    client.newCall(req).awaitResult()
                } catch (e: IOException) {
                    lastErr = e.message ?: "Netzwerkfehler"
                    Health.gemini = Status(2, "Zeitüberschreitung – wiederholt")
                    delay(minOf(60_000L, 5_000L shl attempt))
                    null
                }
                if (result == null) continue
                val (code, resp) = result
                if (code == 200) {
                    val cands = JSONObject(resp).optJSONArray("candidates")
                    if (cands == null || cands.length() == 0) throw IOException("Gemini: leere Antwort (${resp.take(200)})")
                    val parts = cands.getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                    idx = (idx + attempt + 1) % keys.size
                    Health.gemini = Status(1, "online")
                    return@withContext buildString { for (i in 0 until parts.length()) append(parts.getJSONObject(i).optString("text")) }
                }
                lastErr = "HTTP $code: ${resp.take(300)}"
                Health.gemini = statusForCode(code)
                if (code == 429 && (resp.contains("PerDay", true) || resp.contains("per day", true))) {
                    GeminiBlock.until[key] = System.currentTimeMillis() + 60 * 60_000L
                    Health.gemini = Status(3, "Tageslimit erreicht")
                    continue
                }
                if (code == 429 || code == 403 || code >= 500) {
                    delay(minOf(60_000L, 5_000L shl attempt))
                    continue
                }
                break
            }
            throw IOException("Gemini: $lastErr")
        }
}

/** true, wenn der Wert in der Liste steht – oder wenn die Liste nicht auswertbar ist (kein Fehlalarm). */
private fun listContains(body: String, arrayKey: String, field: String, wanted: String): Boolean {
    return try {
        val arr = JSONObject(body).optJSONArray(arrayKey)
        if (arr == null || arr.length() == 0) {
            true
        } else {
            var found = false
            for (i in 0 until arr.length()) {
                if (arr.getJSONObject(i).optString(field) == wanted) found = true
            }
            found
        }
    } catch (e: Exception) {
        true
    }
}

private fun parseIds(body: String): List<String> {
    return try {
        val arr = JSONObject(body).optJSONArray("data") ?: JSONArray()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val id = arr.getJSONObject(i).optString("id")
            if (id.isNotBlank()) out.add(id)
        }
        out
    } catch (e: Exception) {
        emptyList()
    }
}

/** Leichte Verfügbarkeitsprüfung (Modellliste), wird alle ~45 s ausgeführt, solange nichts gebaut wird. */
suspend fun pingGemini(s: Prefs) {
    withContext(Dispatchers.IO) {
        val key = listOf(s.geminiKey1, s.geminiKey2).firstOrNull { it.isNotBlank() }
        if (key == null) {
            Health.gemini = Status(0, "kein Schlüssel")
            return@withContext
        }
        Limits.gm.acquire()
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000")
            .header("x-goog-api-key", key).get().build()
        Health.gemini = try {
            val (code, body) = Http.call(req)
            if (code == 200 && !listContains(body, "models", "name", "models/${s.geminiModel}")) {
                Status(2, "Modell „${s.geminiModel}“ nicht gefunden – prüfen")
            } else {
                statusForCode(code)
            }
        } catch (e: IOException) {
            Status(3, "offline")
        }
    }
}

suspend fun pingNvidia(s: Prefs) {
    withContext(Dispatchers.IO) {
        if (s.nvidiaKey.isBlank()) {
            Health.nvidia = Status(0, "kein Schlüssel")
            return@withContext
        }
        Limits.nv.acquire()
        val req = Request.Builder()
            .url("https://integrate.api.nvidia.com/v1/models")
            .header("Authorization", "Bearer ${s.nvidiaKey}").get().build()
        Health.nvidia = try {
            val (code, body) = Http.call(req)
            if (code == 200) Catalog.nvIds = parseIds(body)
            if (code == 200 && !listContains(body, "data", "id", s.nvidiaModel)) {
                Status(2, "Modell-ID „${s.nvidiaModel}“ nicht im Katalog – prüfen")
            } else {
                statusForCode(code)
            }
        } catch (e: IOException) {
            Status(3, "offline")
        }
    }
}

