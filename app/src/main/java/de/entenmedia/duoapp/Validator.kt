package de.entenmedia.duoapp

import org.json.JSONArray
import org.json.JSONObject
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/** Sofort-Prüfung jeder geschriebenen Datei – ohne KI und ohne Anfrage-Limit. */
object Validator {
    private val codeExt = setOf("kt", "kts", "java", "js", "jsx", "mjs", "ts", "tsx", "css", "gradle", "dart", "swift")

    private val placeholders = listOf(
        Regex("""\bTODO\b"""),
        Regex("""\bFIXME\b"""),
        Regex("""rest of (the )?(code|file)""", RegexOption.IGNORE_CASE),
        Regex("""same as (above|before)""", RegexOption.IGNORE_CASE),
        Regex("""(code|implementation|logic) (goes )?here""", RegexOption.IGNORE_CASE),
        Regex("""(rest|remaining|weitere)[^\n]{0,20}(unchanged|wie oben|bleibt gleich)""", RegexOption.IGNORE_CASE),
        Regex("""^\s*(//|#|/\*|<!--)?\s*\.\.\.\s*(\*/|-->)?\s*$""", RegexOption.MULTILINE)
    )

    /** Gibt eine Beschreibung des Problems zurück, oder null, wenn die Datei in Ordnung aussieht. */
    fun check(path: String, content: String, truncated: Boolean): String? {
        val ext = path.substringAfterLast('.', "").lowercase()
        if (content.isBlank()) return "Die Datei ist leer"
        if (truncated) return "Die Antwort wurde mitten im Text abgeschnitten (Längenlimit)"
        if (content.lines().any { it.trimStart().startsWith("```") }) return "Die Datei enthält Markdown-Zäune (```)"
        if (ext == "md" || ext == "txt") return null
        for (r in placeholders) {
            val mt = r.find(content)
            if (mt != null) return "enthält Platzhalter („${mt.value.trim().take(40)}“) statt echtem Code"
        }
        when (ext) {
            "json" -> {
                try {
                    val t = content.trim()
                    if (t.startsWith("[")) JSONArray(t) else JSONObject(t)
                } catch (e: Exception) {
                    return "ungültiges JSON (${e.message?.take(60)})"
                }
            }
            "xml" -> {
                try {
                    DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(InputSource(StringReader(content)))
                } catch (e: Exception) {
                    return "ungültiges XML (${e.message?.take(60)})"
                }
            }
            "html", "htm" -> {
                val low = content.lowercase()
                if (low.contains("<html") && !low.contains("</html>")) return "HTML ist nicht zu Ende geschrieben („</html>“ fehlt)"
                if (low.contains("<body") && !low.contains("</body>")) return "HTML ist nicht zu Ende geschrieben („</body>“ fehlt)"
            }
        }
        if (ext in codeExt) {
            val clean = strip(content, ext)
            val pairs = listOf('{' to '}', '(' to ')', '[' to ']')
            for (p in pairs) {
                val d = clean.count { it == p.first } - clean.count { it == p.second }
                if (d != 0) return "Klammern ${p.first}${p.second} passen nicht zusammen (Differenz $d) – die Datei ist vermutlich unvollständig"
            }
            val last = content.trimEnd().lastOrNull()
            if (last != null && ",(+=.&|:\\".indexOf(last) >= 0) return "Die Datei endet mitten im Ausdruck (letztes Zeichen „$last“)"
        }
        return null
    }

    /** Entfernt Kommentare und Zeichenketten, damit nur die Struktur gezählt wird. */
    private fun strip(src: String, ext: String): String {
        val out = StringBuilder()
        var i = 0
        val n = src.length
        while (i < n) {
            val c = src[i]
            val nx = if (i + 1 < n) src[i + 1] else ' '
            if (c == '/' && nx == '*') {
                val e = src.indexOf("*/", i + 2)
                i = if (e < 0) n else e + 2
            } else if (c == '/' && nx == '/' && ext != "css" && (i == 0 || src[i - 1] != ':')) {
                val e = src.indexOf('\n', i)
                i = if (e < 0) n else e
            } else if (src.startsWith("\"\"\"", i)) {
                val e = src.indexOf("\"\"\"", i + 3)
                i = if (e < 0) n else e + 3
            } else if (c == '"' || c == '\'' || c == '`') {
                i = skipString(src, i, c)
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    private fun skipString(src: String, start: Int, q: Char): Int {
        var i = start + 1
        while (i < src.length) {
            val c = src[i]
            if (c == '\\') {
                i += 2
                continue
            }
            if ((q == '"' || q == '`') && c == '$' && i + 1 < src.length && src[i + 1] == '{') {
                var depth = 1
                i += 2
                while (i < src.length && depth > 0) {
                    val d = src[i]
                    if (d == '"') {
                        i = skipString(src, i, '"')
                        continue
                    }
                    if (d == '{') depth++
                    if (d == '}') depth--
                    i++
                }
                continue
            }
            if (c == q) return i + 1
            if (c == '\n' && q != '`') return i
            i++
        }
        return src.length
    }
}
