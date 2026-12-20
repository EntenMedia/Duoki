package de.entenmedia.duoapp

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

fun extractJson(s: String): JSONObject {
    val a = s.indexOf('{')
    val b = s.lastIndexOf('}')
    if (a < 0 || b <= a) throw IOException("Keine gültige JSON-Antwort: ${s.take(200)}")
    return JSONObject(s.substring(a, b + 1))
}

fun stripFence(t0: String): String {
    var t = t0.replace(Regex("(?s)<think>.*?</think>"), "").trim()
    if (t.startsWith("```")) {
        t = t.substringAfter("\n", "")
        val e = t.trimEnd()
        if (e.endsWith("```")) t = e.removeSuffix("```")
    }
    return t.trim('\n') + "\n"
}

data class GenResult(val files: List<PFile>, val plan: JSONObject)

/**
 * Arbeitsteilung: Gemini (Supervisor) plant und prüft mit möglichst wenigen Anfragen,
 * Nemotron schreibt und korrigiert den gesamten Code (hart auf max. 38 Anfragen/Minute begrenzt).
 */
class Agent(private val s: Prefs, private val log: (String) -> Unit) {
    private val nv = Nemotron(s)
    private val gm = Gemini(s)

    init { Limits.nv.max = s.rpm.coerceIn(1, 38) }

    private val supervisor = "Du bist der Supervisor in der App DuoApp. Du planst und prüfst nur; die gesamte " +
        "Programmierarbeit macht ein anderes Modell (Nemotron). Antworte ausschließlich mit gültigem JSON ohne Markdown."

    private val coder = "Du bist ein erfahrener Android-Entwickler. Gib ausschließlich den vollständigen Inhalt der " +
        "angeforderten Datei aus – ohne Erklärung und ohne Markdown-Zäune. Der Code muss kompilieren, vollständig sein, " +
        "ohne Platzhalter und ohne TODOs; jede geplante Funktion muss wirklich implementiert sein und funktionieren. " +
        "Die App muss auf Handy, Tablet und Android TV laufen (TV: Leanback-Launcher, Fokus-Bedienung per Fernbedienung)."

    suspend fun generate(prompt: String): GenResult {
        log("Gemini plant das Projekt und wählt Sprache/Framework …")
        val plan = extractJson(
            gm.ask(
                supervisor,
                "Aufgabe des Nutzers (jede genannte Funktion muss enthalten sein, nichts weglassen):\n$prompt\n\n" +
                    "Wähle selbst die passende Programmiersprache bzw. das passende Framework für eine ECHTE Android-App " +
                    "(APK) für Handy, Tablet und Android TV (z. B. natives Kotlin mit Jetpack Compose, Java, Flutter, " +
                    "React Native, Capacitor) und begründe die Wahl. Bei Web-Technik: Tailwind CSS und shadcn/ui-Stil. " +
                    "Plane ALLE Dateien für einen fehlerfreien Build (settings.gradle.kts, build.gradle.kts, " +
                    "app/build.gradle.kts, AndroidManifest.xml, Ressourcen, Quellcode). Keine Binärdateien. " +
                    "Die CI-Workflow-Datei für Gradle und Flutter wird automatisch ergänzt; bei jedem anderen Stack " +
                    "plane .github/workflows/build.yml mit ein (Artefakt-Name 'apk').\n" +
                    "JSON: {\"stack\":\"...\",\"grund\":\"...\",\"anforderungen\":[\"jede einzelne Funktion\"]," +
                    "\"dateien\":[{\"pfad\":\"...\",\"zweck\":\"...\"}]}",
                json = true
            )
        )
        log("Gewählt: ${plan.optString("stack")} – ${plan.optString("grund")}")
        val list = plan.optJSONArray("dateien") ?: throw IOException("Der Plan enthält keine Dateien")
        val files = mutableListOf<PFile>()
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i)
            val path = cleanPath(o.optString("pfad")) ?: continue
            log("Nemotron schreibt ${i + 1}/${list.length()}: $path")
            files += PFile(path, writeFile(plan, files, path, o.optString("zweck")))
        }
        addWorkflow(files, plan.optString("stack"))

        for (round in 1..3) {
            log("Gemini prüft den Code (Runde $round) …")
            val probs = review(plan, files)
            if (probs.length() == 0) {
                log("Gemini: keine Probleme gefunden.")
                break
            }
            log("Gemini fand ${probs.length()} Problem(e) – Nemotron korrigiert.")
            applyProblems(files, probs, plan)
        }
        return GenResult(files, plan)
    }

    /** Wertet ein fehlgeschlagenes CI-Log aus und liefert nur die geänderten/neuen Dateien zurück. */
    suspend fun fixFromBuildLog(files: List<PFile>, buildLog: String, plan: JSONObject): List<PFile> {
        val work = files.map { PFile(it.path, it.content) }.toMutableList()
        val q = "Der Android-Build auf GitHub ist fehlgeschlagen. Ende des Logs:\n$buildLog\n\nDateien:\n${dump(work)}\n\n" +
            "Finde die konkreten Ursachen (fehlende Importe, falsche Versionen, fehlende Dateien/Ressourcen, Syntaxfehler) " +
            "und nenne für jede Datei das Problem und die Lösung. " +
            "JSON: {\"probleme\":[{\"pfad\":\"...\",\"problem\":\"...\",\"loesung\":\"...\"}]}"
        val probs = extractJson(gm.ask(supervisor, q, json = true)).optJSONArray("probleme") ?: JSONArray()
        if (probs.length() == 0) throw IOException("Gemini fand im Build-Log keine behebbare Ursache")
        val changed = applyProblems(work, probs, plan)
        return work.filter { it.path in changed }
    }

    // ---------- intern ----------

    private fun addWorkflow(files: MutableList<PFile>, stack: String) {
        if (files.any { it.path.startsWith(".github/workflows/") }) return
        val yml = if (stack.contains("flutter", ignoreCase = true)) Templates.flutter else Templates.gradle
        files += PFile(".github/workflows/build.yml", yml)
    }

    private fun dump(files: List<PFile>): String =
        files.joinToString("\n") { "=== ${it.path} ===\n${it.content.take(12000)}" }.take(400_000)

    private suspend fun writeFile(plan: JSONObject, done: List<PFile>, path: String, purpose: String): String {
        val ctx = buildString {
            var total = 0
            for (f in done) {
                if (total + f.content.length > 40_000) {
                    append("(weitere Datei: ${f.path})\n")
                    continue
                }
                append("=== ${f.path} ===\n${f.content}\n")
                total += f.content.length
            }
        }
        val user = "Projektplan:\n$plan\n\nBereits geschriebene Dateien:\n$ctx\n" +
            "Schreibe jetzt vollständig die Datei: $path\nZweck: $purpose"
        return stripFence(nv.chat(coder, user))
    }

    private suspend fun review(plan: JSONObject, files: List<PFile>): JSONArray {
        val q = "Stack: ${plan.optString("stack")}\nAnforderungen: ${plan.optJSONArray("anforderungen")}\n\n" +
            "Dateien:\n${dump(files)}\n\n" +
            "Prüfe streng: Fehlt eine geforderte Funktion? Gibt es Compile-Fehler, fehlende Importe, Dateien oder " +
            "Ressourcen, falsche Manifest-Einträge, fehlende TV-Tauglichkeit, Platzhalter/TODOs oder abgeschnittene Dateien? " +
            "JSON: {\"probleme\":[{\"pfad\":\"...\",\"problem\":\"...\",\"loesung\":\"...\"}]} – leeres Array, wenn alles korrekt ist."
        return extractJson(gm.ask(supervisor, q, json = true)).optJSONArray("probleme") ?: JSONArray()
    }

    private suspend fun applyProblems(files: MutableList<PFile>, probs: JSONArray, plan: JSONObject): Set<String> {
        val byPath = LinkedHashMap<String, MutableList<String>>()
        for (i in 0 until probs.length()) {
            val o = probs.getJSONObject(i)
            val p = cleanPath(o.optString("pfad")) ?: continue
            byPath.getOrPut(p) { mutableListOf() }.add("- ${o.optString("problem")} → ${o.optString("loesung")}")
        }
        val changed = mutableSetOf<String>()
        for ((p, issues) in byPath) {
            log("Nemotron korrigiert $p")
            val existing = files.find { it.path == p }
            val user = "Projektplan:\n$plan\nAlle Dateien: ${files.joinToString { it.path }}\n\n" +
                "Aktuelle Datei $p:\n${existing?.content ?: "(Datei existiert noch nicht)"}\n\n" +
                "Behebe diese Probleme und gib die komplette korrigierte Datei aus:\n${issues.joinToString("\n")}"
            val fixed = stripFence(nv.chat(coder, user))
            if (existing != null) existing.content = fixed else files += PFile(p, fixed)
            changed += p
        }
        return changed
    }
}
