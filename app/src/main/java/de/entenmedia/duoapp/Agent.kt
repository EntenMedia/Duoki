package de.entenmedia.duoapp

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

fun extractJson(s: String): JSONObject {
    val a = s.indexOf('{')
    val b = s.lastIndexOf('}')
    if (a < 0 || b <= a) throw JSONException("Keine gültige JSON-Antwort: ${s.take(200)}")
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

class AgentHooks(
    val log: (String) -> Unit,
    /** Wartet, solange pausiert ist. */
    val gate: suspend () -> Unit,
    /** Sichert Dateien und Fortschritt sofort (Wiederaufnahme nach Unterbrechung). */
    val save: suspend (List<PFile>, JSONObject) -> Unit
)

/**
 * Schrittweise Arbeitsteilung:
 * - Gemini bekommt nur kleine Häppchen (Kurzfassung, dann je Modul nur dessen Dateien) und höchstens
 *   wenige Anfragen pro Minute.
 * - Nemotron schreibt allen Code (höchstens 38 Anfragen/Minute) und bekommt die volle Beschreibung.
 */
class Agent(private val s: Prefs, private val h: AgentHooks) {
    private val nv = Nemotron(s) { t -> h.log(t) }
    private val gm = Gemini(s)
    private var warnedGemini = false

    init {
        Limits.nv.max = s.rpm.coerceIn(1, 38)
        Limits.gm.max = s.gmRpm.coerceIn(1, 15)
    }

    private val supervisor = "Du bist der Supervisor in der App DuoApp. Du planst und prüfst nur; die gesamte " +
        "Programmierarbeit macht ein anderes Modell (Nemotron). Antworte ausschließlich mit gültigem JSON ohne Markdown."

    private val coder = "Du bist ein erfahrener Android-Entwickler. Gib ausschließlich den vollständigen Inhalt der " +
        "angeforderten Datei aus – ohne Erklärung und ohne Markdown-Zäune. Der Code muss kompilieren, vollständig sein, " +
        "ohne Platzhalter und ohne TODOs; jede geplante Funktion muss wirklich implementiert sein und funktionieren. " +
        "Die App muss auf Handy, Tablet und Android TV laufen (TV: Leanback-Launcher, Fokus-Bedienung per Fernbedienung). " +
        "Bei Web-Technik (Capacitor): alle Web-Dateien liegen in www/ (index.html als Einstieg), nur HTML, CSS und " +
        "JavaScript ohne Build-Werkzeuge, Tailwind CSS über das Script https://cdn.tailwindcss.com, Stil wie shadcn/ui, " +
        "relative Pfade, keine Module von fremden Servern außer Tailwind. " +
        "Halte jede Datei kompakt (höchstens etwa 200 Zeilen) und schreibe sie immer bis zum Ende. Platzhalter wie " +
        "TODO, „...“ oder „Rest wie oben“ sind verboten; leere Dateien ebenfalls."

    private fun log(t: String) = h.log(t)

    private val saveLock = Mutex()

    /** Speichern immer nacheinander, auch wenn mehrere Dateien gleichzeitig fertig werden. */
    private suspend fun save(fs: List<PFile>, plan: JSONObject) {
        saveLock.withLock { h.save(fs, plan) }
    }

    private suspend fun nvChat(system: String, user: String): String {
        h.gate()
        return nv.chat(system, user)
    }

    private suspend fun nvChatFull(system: String, user: String): ChatResult {
        h.gate()
        return nv.chatFull(system, user)
    }

    private suspend fun gmAsk(user: String): String {
        h.gate()
        return gm.ask(supervisor, user, json = true)
    }

    /** Nemotron beantwortet eine Gemini-Aufgabe, mit einer Wiederholung bei ungültigem JSON. */
    private suspend fun workerJson(user: String): JSONObject {
        var last: JSONException? = null
        for (attempt in 1..2) {
            try {
                return extractJson(nvChat(supervisor, user))
            } catch (e: JSONException) {
                last = e
            }
        }
        throw IOException("Nemotron lieferte kein gültiges JSON: ${last?.message?.take(120)}")
    }

    /** Gemini-Aufgabe; ist Gemini am Limit, ausgefallen oder ohne Schlüssel, übernimmt Nemotron automatisch. */
    private suspend fun geminiJson(user: String): JSONObject {
        h.gate()
        try {
            return extractJson(gm.ask(supervisor, user, json = true))
        } catch (e: IOException) {
            if (!warnedGemini) {
                warnedGemini = true
                log("Gemini ist nicht verfügbar (${e.message?.take(90)}) – Nemotron übernimmt diese Aufgaben.")
            }
        } catch (e: JSONException) {
            log("Gemini lieferte kein gültiges JSON – Nemotron übernimmt diese Aufgabe.")
        }
        return workerJson(user)
    }

    /**
     * Anfrage an die Chef-KI (Gemini oder ein NVIDIA-Modell, einstellbar). Liefert der NVIDIA-Chef kein gültiges
     * JSON, übernimmt Gemini diese eine Aufgabe; ist Gemini am Limit, übernimmt Nemotron.
     */
    private suspend fun chefJson(user: String): JSONObject {
        h.gate()
        if (s.chefMode == "nvidia") {
            try {
                return extractJson(nvChat(supervisor, user))
            } catch (e: JSONException) {
                log("Der NVIDIA-Chef lieferte kein gültiges JSON – Gemini übernimmt diese Aufgabe.")
            }
        }
        return geminiJson(user)
    }

    // ---------- Hauptablauf ----------

    suspend fun generate(prompt: String, saved: JSONObject?, existing: List<PFile>): GenResult {
        val files = existing.map { PFile(it.path, it.content) }.toMutableList()
        val plan: JSONObject
        if (saved != null && saved.optJSONArray("module") != null) {
            plan = saved
            log("Fortsetzen mit dem gesicherten Plan.")
        } else {
            plan = makePlan(prompt)
            save(emptyList(), plan)
        }
        val done = plan.optJSONArray("fertig") ?: JSONArray().also { plan.put("fertig", it) }
        val modules = plan.getJSONArray("module")
        Progress.startRun(modules.length(), done.length())
        for (i in 0 until modules.length()) {
            val m = modules.getJSONObject(i)
            val name = m.optString("name")
            if (contains(done, name)) {
                log("Modul ${i + 1}/${modules.length()} „$name“ ist schon fertig.")
                continue
            }
            log("Modul ${i + 1}/${modules.length()}: $name")
            Progress.phase = "Modul ${i + 1} von ${modules.length()}: $name"
            Progress.detail = "Dateiliste wird geplant"
            val mine = buildModule(prompt, plan, m, files, i == 0)
            for (f in mine) {
                files.removeAll { it.path == f.path }
                files.add(f)
            }
            done.put(name)
            plan.remove("aktuell")
            Progress.modulesDone = done.length()
            Progress.filesTotal = 0
            Progress.filesDone = 0
            save(mine, plan)
        }
        Progress.phase = "Abschlussprüfung"
        Progress.detail = "Gemini prüft, ob alle Module zusammenpassen"

        Progress.phase = "Verweisprüfung"
        Progress.detail = "Prüft ohne KI, ob alle verwendeten Dateien und Ressourcen vorhanden und nicht leer sind"
        val refChanged = refCheck(plan, files)
        if (refChanged.isNotEmpty()) save(refChanged, plan)
        val changed = endControl(plan, files)
        if (changed.isNotEmpty()) save(changed, plan)

        if (files.none { it.path.startsWith(".github/workflows/") }) {
            val st = plan.optString("stack")
            val yml = when {
                st.contains("flutter", ignoreCase = true) -> Templates.flutter
                st.contains("capacitor", ignoreCase = true) -> Templates.capacitor
                else -> Templates.gradle
            }
            val wf = PFile(".github/workflows/build.yml", yml)
            files.add(wf)
            save(listOf(wf), plan)
        }
        plan.put("komplett", true)
        save(emptyList(), plan)
        return GenResult(files, plan)
    }

    /** Wertet ein fehlgeschlagenes CI-Log aus und liefert nur geänderte/neue Dateien zurück. */
    suspend fun fixFromBuildLog(files: List<PFile>, buildLog: String, plan: JSONObject): List<PFile> {
        val work = files.map { PFile(it.path, it.content) }.toMutableList()
        val rel = relevant(work, buildLog)
        val q = "Der Android-Build auf GitHub ist fehlgeschlagen. Ende des Logs:\n${buildLog.takeLast(8000)}\n\n" +
            "Alle Dateien im Projekt:\n${work.joinToString("\n") { "- ${it.path}" }.take(6000)}\n\n" +
            "Betroffene Dateien:\n${dump(rel)}\n\n" +
            "Finde die konkreten Ursachen (fehlende Importe, falsche Versionen, fehlende Dateien/Ressourcen, Syntaxfehler) " +
            "und nenne für jede Datei das Problem und die Lösung. " +
            "JSON: {\"probleme\":[{\"pfad\":\"...\",\"problem\":\"...\",\"loesung\":\"...\"}]}"
        val probs = chefJson(q).optJSONArray("probleme") ?: JSONArray()
        if (probs.length() == 0) throw IOException("Gemini fand im Build-Log keine behebbare Ursache")
        val changed = applyProblems(work, probs, plan)
        return work.filter { it.path in changed }
    }

    // ---------- Bestehende Projekte ----------

    private val existingPlan = JSONObject().put("stack", "(bestehendes Projekt)").put("kurzfassung", "")

    /** Gemini prüft ein bestehendes Projekt in kleinen Häppchen und liefert die gefundenen Probleme. */
    suspend fun checkProject(files: List<PFile>): JSONArray {
        val m = JSONObject().put("name", "Gesamtprojekt").put("ziel", "Bestehendes Projekt auf Fehler prüfen")
        Progress.phase = "Prüfung des Projekts"
        Progress.detail = "Gemini prüft ${files.size} Dateien in Häppchen"
        return review(existingPlan, m, files, files)
    }

    /** Nemotron behebt die gespeicherten Probleme; zurück kommen nur geänderte oder neue Dateien. */
    suspend fun fixProblems(files: List<PFile>, probs: JSONArray): List<PFile> {
        val work = files.map { PFile(it.path, it.content) }.toMutableList()
        Progress.phase = "Probleme beheben"
        val changed = applyProblems(work, probs, existingPlan)
        return work.filter { it.path in changed }
    }

    /** Gemini bestimmt, welche Dateien für den Änderungswunsch angefasst werden, Nemotron schreibt sie um. */
    suspend fun editByInstruction(files: List<PFile>, instruction: String): List<PFile> {
        val work = files.map { PFile(it.path, it.content) }.toMutableList()
        Progress.phase = "Änderung per KI"
        Progress.detail = "Gemini bestimmt die betroffenen Dateien"
        val overview = work.joinToString("\n") { "=== ${it.path} ===\n${it.content.take(2500)}" }.take(60_000)
        val q = "Änderungswunsch des Nutzers: $instruction\n\nDateien des Projekts (gekürzt):\n$overview\n\n" +
            "Bestimme, welche Dateien geändert oder neu angelegt werden müssen, und beschreibe pro Datei genau, was zu tun ist. " +
            "JSON: {\"probleme\":[{\"pfad\":\"...\",\"problem\":\"was geändert werden soll\",\"loesung\":\"wie\"}]}"
        val probs = chefJson(q).optJSONArray("probleme") ?: JSONArray()
        if (probs.length() == 0) throw IOException("Gemini fand keine Datei, die dafür geändert werden müsste")
        Progress.detail = "Nemotron schreibt ${probs.length()} Datei(en) um"
        val changed = applyProblems(work, probs, existingPlan)
        return work.filter { it.path in changed }
    }

    // ---------- Planung ----------

    private suspend fun compress(prompt: String): String {
        log("Die Beschreibung ist lang – Nemotron erstellt eine Kurzfassung für Gemini …")
        val r = nvChat(
            "Du fasst Projektbeschreibungen knapp zusammen. Gib nur den Text aus.",
            "Fasse diese App-Beschreibung auf höchstens 1200 Zeichen zusammen: Zweck, Plattformen, Sprache/Technik " +
                "falls genannt und ALLE Funktionen als kurze Stichpunkte. Keine Details, nichts weglassen.\n\n$prompt"
        )
        return stripFence(r).take(1500)
    }

    private suspend fun makePlan(prompt: String): JSONObject {
        val brief = if (prompt.length > 1500) compress(prompt) else prompt
        log("Gemini erhält nur die Kurzfassung (${brief.length} Zeichen) und wählt Sprache/Framework …")
        val plan = chefJson(
            (
                "Kurzfassung der gewünschten App:\n$brief\n\n" +
                    "Baue eine ECHTE Android-App (APK) für Handy, Tablet und Android TV. Nimm STANDARDMÄSSIG Web-Technik " +
                    "(HTML, CSS, JavaScript) verpackt mit Capacitor 6, weil der Nutzer das Ergebnis dann sofort in einer " +
                    "Vorschau sehen und testen kann (Stack-Name: \"Capacitor\"). Nur wenn die App zwingend Gerätefunktionen " +
                    "braucht, die Web nicht kann, wähle natives Kotlin mit Jetpack Compose (dann Stack-Name \"Kotlin\") " +
                    "oder Flutter. Begründe kurz. Teile die App in 4 bis 12 Module (Arbeitspakete). Das erste Modul ist " +
                    "immer das Grundgerüst; bei Capacitor: package.json (Abhängigkeiten @capacitor/core und " +
                    "@capacitor/android in Version ^6.2.0, @capacitor/cli ^6.2.0 als devDependency), capacitor.config.json " +
                    "(appId, appName, webDir \"www\") und www/index.html; bei Kotlin: Gradle-Dateien, Manifest, " +
                    "Ressourcen, Theme. Pro Modul nur Name und ein Satz Ziel; keine Dateien aufzählen. Halte die Module klein, damit später jede Datei unter etwa 200 Zeilen bleibt.\n" +
                    "JSON: {\"stack\":\"...\",\"grund\":\"...\",\"module\":[{\"name\":\"...\",\"ziel\":\"...\"}]}"
            )
        )
        if ((plan.optJSONArray("module")?.length() ?: 0) == 0) throw IOException("Der Plan enthält keine Module")
        plan.put("kurzfassung", brief)
        plan.put("fertig", JSONArray())
        plan.put("komplett", false)
        log("Gewählt: ${plan.optString("stack")} – ${plan.optString("grund")}")
        return plan
    }

    // ---------- Module ----------

    private fun contains(arr: JSONArray, v: String): Boolean {
        for (i in 0 until arr.length()) if (arr.optString(i) == v) return true
        return false
    }

    private suspend fun buildModule(prompt: String, plan: JSONObject, m: JSONObject, all: List<PFile>, first: Boolean): List<PFile> {
        val name = m.optString("name")
        val list = stepList(prompt, plan, m, all)
        val mine = mutableListOf<PFile>()
        Progress.filesTotal = list.size
        Progress.filesDone = 0
        val parallel = if (first) 1 else s.nvParallel.coerceIn(1, 4)
        if (first) log("Das Grundgerüst wird Datei für Datei nacheinander geschrieben.")
        else if (parallel > 1) log("Nemotron schreibt bis zu $parallel Dateien gleichzeitig.")
        val siblings = list.joinToString("\n") { "- ${it.first}: ${it.second}" }
        val results = arrayOfNulls<PFile>(list.size)
        val sem = Semaphore(parallel)
        val lock = Mutex()
        var doneCount = 0
        var started = 0
        coroutineScope {
            for ((i, pz) in list.withIndex()) {
                val path = pz.first
                val have = all.firstOrNull { it.path == path }
                if (have != null) {
                    // beim Fortsetzen: Datei ist schon gesichert
                    lock.withLock {
                        results[i] = have
                        doneCount++
                        started++
                        Progress.filesDone = doneCount
                    }
                    continue
                }
                launch {
                    sem.withPermit {
                        val ctxFiles = lock.withLock {
                            started++
                            log("Nemotron schreibt ${started}/${list.size}: $path")
                            Progress.detail = "Datei $started von ${list.size}: $path"
                            all + results.filterNotNull()
                        }
                        val f = PFile(path, writeValidated(prompt, plan, m, ctxFiles, path, pz.second, siblings))
                        lock.withLock {
                            results[i] = f
                            doneCount++
                            plan.optJSONObject("aktuell")?.put("geschrieben", doneCount)
                            Progress.filesDone = doneCount
                        }
                        save(listOf(f), plan)
                    }
                }
            }
        }
        mine.addAll(results.filterNotNull())
        var toCheck: List<PFile> = mine
        for (round in 1..3) {
            log("Gemini prüft Modul „$name“ (Runde $round) …")
            Progress.detail = "Gemini prüft das Modul (Runde $round)"
            val probs = review(plan, m, toCheck, all + mine)
            if (probs.length() == 0) {
                log("Gemini: keine Probleme.")
                break
            }
            log("Gemini fand ${probs.length()} Problem(e) – Nemotron korrigiert.")
            val work = (all + mine).toMutableList()
            val changed = applyProblems(work, probs, plan)
            for (p in changed) {
                val f = work.first { it.path == p }
                if (mine.none { it.path == p }) mine.add(f)
            }
            toCheck = mine.filter { it.path in changed }
        }
        return mine
    }

    /** Dateiliste des Moduls: beim Fortsetzen die gesicherte, sonst neu von Nemotron geplant und sofort gesichert. */
    private suspend fun stepList(prompt: String, plan: JSONObject, m: JSONObject, all: List<PFile>): List<Pair<String, String>> {
        val name = m.optString("name")
        val cur = plan.optJSONObject("aktuell")
        if (cur != null && cur.optString("modul") == name) {
            val arr = cur.optJSONArray("dateien")
            if (arr != null && arr.length() > 0) {
                val out = mutableListOf<Pair<String, String>>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    out.add(Pair(o.optString("pfad"), o.optString("zweck")))
                }
                log("Die gesicherte Dateiliste des Moduls wird fortgesetzt.")
                return out
            }
        }
        val list = listFiles(prompt, plan, m, all)
        val arr = JSONArray()
        for (p in list) arr.put(JSONObject().put("pfad", p.first).put("zweck", p.second))
        plan.put("aktuell", JSONObject().put("modul", name).put("dateien", arr).put("geschrieben", 0))
        save(emptyList(), plan)
        return list
    }

    private suspend fun listFiles(prompt: String, plan: JSONObject, m: JSONObject, all: List<PFile>): List<Pair<String, String>> {
        val modules = plan.getJSONArray("module")
        val overview = (0 until modules.length()).joinToString("\n") {
            "- ${modules.getJSONObject(it).optString("name")}: ${modules.getJSONObject(it).optString("ziel")}"
        }
        val known = all.joinToString("\n") { "- ${it.path}" }
        val user = "Vollständige Projektbeschreibung:\n${prompt.take(30000)}\n\nStack: ${plan.optString("stack")}\n" +
            "Module:\n$overview\n\nBereits vorhandene Dateien:\n$known\n\n" +
            "Liste ALLE Dateien auf, die für das Modul „${m.optString("name")}“ (${m.optString("ziel")}) neu erstellt " +
            "werden müssen, damit es vollständig funktioniert und mit den anderen Modulen zusammenpasst. Keine " +
            "Binärdateien, keine bereits vorhandenen Dateien. Bei Capacitor keinen android/-Ordner und keine " +
            "Workflow-Datei anlegen (beides entsteht automatisch im Build). Plane die Dateien so, dass jede höchstens " +
            "etwa 200 Zeilen lang wird; teile größere Bereiche in mehrere Dateien. " +
            "Nur JSON: {\"dateien\":[{\"pfad\":\"...\",\"zweck\":\"...\"}]}"
        var lastErr = ""
        for (attempt in 1..2) {
            try {
                val arr = extractJson(nvChat("Du planst Projektdateien. Antworte ausschließlich mit gültigem JSON.", user))
                    .optJSONArray("dateien") ?: JSONArray()
                val out = mutableListOf<Pair<String, String>>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val p = cleanPath(o.optString("pfad")) ?: continue
                    if (all.none { it.path == p }) out.add(Pair(p, o.optString("zweck")))
                }
                if (out.isNotEmpty()) return out
                lastErr = "leere Dateiliste"
            } catch (e: JSONException) {
                lastErr = e.message ?: "JSON"
            }
        }
        throw IOException("Nemotron lieferte keine brauchbare Dateiliste für „${m.optString("name")}“: $lastErr")
    }

    private suspend fun writeFile(
        prompt: String, plan: JSONObject, m: JSONObject, done: List<PFile>, path: String, purpose: String,
        siblings: String, hint: String
    ): Pair<String, Boolean> {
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
        val user = "Gesamtbeschreibung der App:\n${prompt.take(30000)}\n\nStack: ${plan.optString("stack")}\n" +
            "Aktuelles Modul: ${m.optString("name")} – ${m.optString("ziel")}\n\n" +
            "Alle geplanten Dateien dieses Moduls (einige werden gleichzeitig geschrieben; verwende exakt diese Namen " +
            "und Pfade für Verweise):\n$siblings\n\n" +
            "Bereits geschriebene Dateien:\n$ctx\n" +
            "Schreibe jetzt vollständig die Datei: $path\nZweck: $purpose" +
            (if (hint.isNotBlank()) "\n\n$hint" else "")
        val r = nvChatFull(coder, user)
        return Pair(stripFence(r.text), r.truncated)
    }

    /** Schreibt eine Datei und prüft sie sofort; fehlerhafte Dateien werden bis zu zweimal neu geschrieben. */
    private suspend fun writeValidated(
        prompt: String, plan: JSONObject, m: JSONObject, done: List<PFile>, path: String, purpose: String,
        siblings: String
    ): String {
        var hint = ""
        var last = ""
        for (attempt in 0..2) {
            val r = writeFile(prompt, plan, m, done, path, purpose, siblings, hint)
            last = r.first
            val problem = Validator.check(path, last, r.second) ?: return last
            log("Qualitätskontrolle: $path – $problem (Versuch ${attempt + 1} von 3)")
            hint = "ACHTUNG: Deine letzte Fassung war fehlerhaft: $problem. Schreibe die Datei jetzt NEU, vollständig und " +
                "bis zum Ende. Halte sie unter etwa 200 Zeilen und schreibe nur das Nötige."
        }
        log("Warnung: $path bleibt auffällig – die Prüfung durch den Chef kümmert sich darum.")
        return last
    }

    // ---------- Prüfung in kleinen Häppchen ----------

    private fun dump(files: List<PFile>): String =
        files.joinToString("\n") {
            "=== ${it.path} ===\n" + (if (it.content.length > 40000) it.content.take(40000) + "\n[... Anzeige gekürzt, die Datei ist vollständig ...]" else it.content)
        }.take(120_000)

    private fun chunks(files: List<PFile>, limit: Int): List<List<PFile>> {
        val out = mutableListOf<List<PFile>>()
        var cur = mutableListOf<PFile>()
        var size = 0
        for (f in files) {
            val n = minOf(f.content.length, 40000)
            if (size + n > limit && cur.isNotEmpty()) {
                out.add(cur)
                cur = mutableListOf()
                size = 0
            }
            cur.add(f)
            size += n
        }
        if (cur.isNotEmpty()) out.add(cur)
        return out
    }

    private suspend fun review(
        plan: JSONObject, m: JSONObject, check: List<PFile>, all: List<PFile>, byGemini: Boolean = false
    ): JSONArray {
        val head = "Stack: ${plan.optString("stack")}\n" +
            "Gesamtziel (Kurzfassung): ${plan.optString("kurzfassung").take(1500)}\n" +
            "Modul: ${m.optString("name")} – ${m.optString("ziel")}\n" +
            "Alle Dateien im Projekt:\n${all.joinToString("\n") { "- ${it.path}" }.take(8000)}\n\n"
        val out = JSONArray()
        val parts = chunks(check, 50_000)
        for ((ci, chunk) in parts.withIndex()) {
            if (byGemini) Progress.detail = "Gemini prüft Teil ${ci + 1} von ${parts.size}"
            val q = head + "Zu prüfende Dateien:\n${dump(chunk)}\n\n" +
                "Prüfe streng: Fehlt eine Funktion des Moduls? Gibt es Compile-Fehler, fehlende Importe, Dateien oder " +
                "Ressourcen, falsche Manifest-Einträge, Platzhalter/TODOs oder tatsächlich abgeschnittene Dateien " +
                "(Hinweis: Eine Anzeige mit dem Vermerk „gekürzt“ ist nur verkürzt dargestellt, die Datei ist vollständig)? " +
                "JSON: {\"probleme\":[{\"pfad\":\"...\",\"problem\":\"...\",\"loesung\":\"...\"}]} – leeres Array, wenn alles korrekt ist."
            val obj = if (byGemini) geminiJson(q) else chefJson(q)
            val arr = obj.optJSONArray("probleme") ?: JSONArray()
            for (k in 0 until arr.length()) out.put(arr.getJSONObject(k))
        }
        return out
    }

    /** Endkontrolle: Gemini geht den gesamten fertigen Code in Häppchen durch, der Arbeiter korrigiert. */
    private suspend fun endControl(plan: JSONObject, files: MutableList<PFile>): List<PFile> {
        if (!s.endControl) return finalCheck(plan, files)
        Progress.phase = "Endkontrolle durch Gemini"
        log("Gemini macht die Endkontrolle des gesamten Codes …")
        val m = JSONObject().put("name", "Gesamtprojekt (Endkontrolle)").put("ziel", plan.optString("kurzfassung").take(400))
        val probs = review(plan, m, files, files, byGemini = true)
        if (probs.length() == 0) {
            log("Gemini: Endkontrolle ohne Beanstandung.")
            return emptyList()
        }
        log("Gemini fand ${probs.length()} Problem(e) – Nemotron korrigiert.")
        Progress.detail = "Korrektur nach der Endkontrolle"
        val changed = applyProblems(files, probs, plan)
        return files.filter { it.path in changed }
    }

    /** Verweise ohne KI prüfen; fehlende oder leere Dateien werden von Nemotron nachgeschrieben. */
    private suspend fun refCheck(plan: JSONObject, files: MutableList<PFile>): List<PFile> {
        val changedAll = mutableSetOf<String>()
        for (round in 1..2) {
            val arr = Refs.check(files)
            if (arr.length() == 0) break
            log("Verweisprüfung: ${arr.length()} fehlende oder leere Datei(en) werden nachgeschrieben.")
            changedAll.addAll(applyProblems(files, arr, plan))
        }
        return files.filter { it.path in changedAll }
    }

    private suspend fun finalCheck(plan: JSONObject, files: MutableList<PFile>): List<PFile> {
        val key = files.filter {
            it.path.endsWith("build.gradle.kts") || it.path.endsWith("build.gradle") ||
                it.path.startsWith("settings.gradle") || it.path.endsWith("AndroidManifest.xml") ||
                it.path == "pubspec.yaml" || it.path == "package.json"
        }
        val q = "Stack: ${plan.optString("stack")}\nKurzfassung: ${plan.optString("kurzfassung").take(1500)}\n\n" +
            "Alle Dateien:\n${files.joinToString("\n") { "- ${it.path}" }.take(12000)}\n\n" +
            "Wichtige Konfigurationsdateien (gekürzt):\n" +
            key.joinToString("\n") { "=== ${it.path} ===\n${it.content.take(5000)}" }.take(40_000) + "\n\n" +
            "Passen die Module zusammen? Prüfe fehlende Dateien, fehlende Abhängigkeiten, nicht deklarierte Activities/" +
            "Berechtigungen und Verweise auf nicht vorhandene Klassen oder Ressourcen. " +
            "JSON: {\"probleme\":[{\"pfad\":\"...\",\"problem\":\"...\",\"loesung\":\"...\"}]} – leeres Array, wenn alles passt."
        val probs = chefJson(q).optJSONArray("probleme") ?: JSONArray()
        if (probs.length() == 0) {
            log("Gemini: alles passt zusammen.")
            return emptyList()
        }
        log("Gemini fand ${probs.length()} Problem(e) – Nemotron korrigiert.")
        val changed = applyProblems(files, probs, plan)
        return files.filter { it.path in changed }
    }

    private fun relevant(files: List<PFile>, buildLog: String): List<PFile> {
        val names = Regex("""[\w./\\-]+\.(?:kt|java|xml|kts|gradle|dart|json|yaml|yml)""")
            .findAll(buildLog).map { it.value.replace('\\', '/').substringAfterLast('/') }.toSet()
        val hit = files.filter {
            it.path.substringAfterLast('/') in names ||
                it.path.endsWith("build.gradle.kts") || it.path.endsWith("AndroidManifest.xml")
        }
        return if (hit.isEmpty()) files.take(10) else hit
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
            val user = "Stack: ${plan.optString("stack")}\nKurzfassung: ${plan.optString("kurzfassung").take(1500)}\n" +
                "Alle Dateien: ${files.joinToString { it.path }.take(6000)}\n\n" +
                "Aktuelle Datei $p:\n${existing?.content ?: "(Datei existiert noch nicht)"}\n\n" +
                "Behebe diese Probleme und gib die komplette korrigierte Datei aus:\n${issues.joinToString("\n")}"
            var fixed = ""
            var hint = ""
            for (attempt in 0..2) {
                val r = nvChatFull(coder, user + hint)
                fixed = stripFence(r.text)
                val prob = Validator.check(p, fixed, r.truncated) ?: break
                log("Qualitätskontrolle: $p – $prob (Versuch ${attempt + 1} von 3)")
                hint = "\n\nACHTUNG: Deine letzte Fassung war fehlerhaft: $prob. Schreibe die Datei NEU, vollständig und bis zum Ende, unter etwa 200 Zeilen."
            }
            if (existing != null) existing.content = fixed else files.add(PFile(p, fixed))
            changed.add(p)
        }
        return changed
    }
}
