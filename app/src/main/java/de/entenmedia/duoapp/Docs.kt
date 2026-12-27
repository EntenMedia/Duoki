package de.entenmedia.duoapp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/** Aktuelle Dokumentation von Bibliotheken über die Schnittstelle von Context7 (kein MCP nötig). */
object Docs {
    private val cache = ConcurrentHashMap<String, String>()
    private val idRx = Regex("\"id\"\\s*:\\s*\"(/[^\"]+)\"")

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun get(url: String, key: String): Pair<Int, String> {
        val b = Request.Builder().url(url).get()
        if (key.isNotBlank()) b.header("Authorization", "Bearer $key")
        return Http.call(b.build())
    }

    /** Liefert höchstens ~6000 Zeichen Dokumentation zu [library] passend zu [query], oder "" bei Problemen. */
    suspend fun fetch(s: Prefs, library: String, query: String, log: (String) -> Unit): String =
        withContext(Dispatchers.IO) {
            val ck = "$library|$query"
            val hit = cache[ck]
            if (hit != null) return@withContext hit
            try {
                val (c1, b1) = get("https://context7.com/api/v2/libs/search?libraryName=${enc(library)}&query=${enc(query)}", s.c7Key)
                if (c1 != 200) {
                    log("Doku-Abfrage („$library“): HTTP $c1")
                    return@withContext ""
                }
                val id = idRx.find(b1)?.groupValues?.get(1) ?: return@withContext ""
                val (c2, b2) = get("https://context7.com/api/v2/context?libraryId=${enc(id)}&query=${enc(query)}", s.c7Key)
                if (c2 != 200) {
                    log("Doku-Abfrage („$library“): HTTP $c2")
                    return@withContext ""
                }
                val out = b2.take(6000)
                cache[ck] = out
                out
            } catch (e: IOException) {
                log("Doku-Abfrage („$library“) nicht möglich: ${e.message?.take(80)}")
                ""
            }
        }
}
