package de.entenmedia.duoapp

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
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

/** Eine geplante Datei eines Moduls mit geschätzter Zeilenzahl. */
class Item(val path: String, val purpose: String, val lines: Int)

class AgentHooks(
    val log: (String) -> Unit,
    /** Wartet, solange pausiert ist. */
    val gate: suspend () -> Unit,
    /** Sichert Dateien und Fortschritt sofort (Wiederaufnahme nach Unterbrechung). */
    val save: suspend (List<PFile>, JSONObject) -> Unit,
    /** Lädt die gespeicherte Web-App unsichtbar und liefert die Konsolenfehler. */
    val selfTest: suspend () -> List<String> = { emptyList() }
)

/** Ein Modul, dessen Prüfung im Hintergrund läuft, während das nächste Modul geschrieben wird. */
private class Pend(val m: JSONObject, val mine: List<PFile>, val probs: Deferred<JSONArray>)

/** Ein offener Punkt der Mängelliste. */
class Mangel(val path: String, val problem: String, val art: String)

/**
 * Ablauf:
 * - Der Chef bekommt die ganze Beschreibung, zerlegt sie in nummerierte Anforderungen, plant Module und legt
 *   einen Schnittstellen-Vertrag fest. Der Projektrahmen kommt aus einer geprüften Vorlage.
 * - Nemotron schreibt den Code (Sofort-Prüfung jeder Datei), der Chef kontrolliert jedes Modul.
 * - Am Ende: Verweisprüfung, Selbsttest (Web), Endkontrolle durch Gemini mit Anforderungsabgleich und Nachbesserung
 *   aller offenen Punkte.
 */
class Agent(private val s: Prefs, private val h: AgentHooks) {
    private val nv = Nemotron(s) { t -> h.log(t) }
    private val gm = Gemini(s)
    private var warnedGemini = false
    private val offen = mutableListOf<Mangel>()
    private var planRef: JSONObject? = null

    init {
        Limits.nv.max = s.rpm.coerceIn(1, 38)
        Limits.gm.max = s.gmRpm.coerceIn(1, 15)
    }

    private val supervisor = "Du bist der Supervisor in der App DuoApp. Du planst und prüfst nur; die gesamte " +
        "Programmierarbeit macht ein anderes Modell (Nemotron). Antworte ausschließlich mit gültigem JSON ohne Markdown."

    private val coder = "Du bist ein erfahrener Android-Entwickler. Gib ausschließlich den vollständigen Inhalt der " +
        "angeforderten Datei aus – ohne Erklärung und ohne Markdown-Zäune. Der Code muss kompilieren, vollständig sein, " +
        "ohne Platzhalter und ohne TODOs; jede geplante Funktion muss wirklich implementiert sein und funktionieren. " +
        "Die App muss auf Handy, Tablet und Android TV laufen (TV: Fokus-Bedienung per Fernbedienung). " +
        "Bei Web-Technik (Capacitor): alle Web-Dateien liegen in www/ (index.html als Einstieg), nur HTML, CSS und " +
        "JavaScript ohne Build-Werkzeuge, Tailwind CSS über das Script https://cdn.tailwindcss.com, Stil wie shadcn/ui, " +
        "relative Pfade, keine Module von fremden Servern außer Tailwind. " +
        "Halte jede Datei kompakt (höchstens etwa 200 Zeilen) und schreibe sie immer bis zum Ende. Platzhalter wie " +
        "TODO, „...“ oder „Rest wie oben“ sind verboten; leere Dateien ebenfalls. Halte dich exakt an den " +
        "Schnittstellen-Vertrag und die Namen im Symbolindex; erfinde keine Namen, die dort fehlen."

    private fun log(t: String) = h.log(t)

    private val saveLock = Mutex()

    /** Speichern immer nacheinander, auch wenn mehrere Dateien gleichzeitig fertig werden. */
    private suspend fun save(fs: List<PFile>, plan: JSONObject) {
        saveLock.withLock { h.save(fs, plan) }
    }

    /** Planungs- und JSON-Aufgaben: Denkphase an (außer im Modus „aus“). */
    private suspend fun nvChat(system: String, user: String): String {
        h.gate()
        return nv.chat(system, user, think = s.thinkMode != "off")
    }

    private suspend fun nvChatFull(system: String, user: String, think: Boolean? = null): ChatResult {
        h.gate()
        return nv.chatFull(system, user, think = think)
    }

    private fun isUiFile(path: String): Boolean {
        val p = path.lowercase()
        return p.endsWith(".html") || p.endsWith(".css") || p.contains("/layout/") || p.contains("/ui/") ||
            p.contains("screen") || p.contains("theme") || p.endsWith("tvapp.kt")
    }

    private var moduleDocs = ""

    /** Holt über Context7 die aktuelle Dokumentation der Bibliotheken, die der Chef für das Modul genannt hat. */
    private suspend fun docsFor(m: JSONObject): String {
        val libs = m.optJSONArray("bibliotheken") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until minOf(libs.length(), 3)) {
            val lib = libs.optString(i).trim()
            if (lib.isEmpty()) continue
            Progress.detail = "Hole aktuelle Dokumentation: $lib"
            val d = Docs.fetch(s, lib, m.optString("ziel")) { t -> log(t) }
            if (d.isNotBlank()) sb.append("### ").append(lib).append("\n").append(d).append("\n\n")
        }
        return sb.toString().take(5000)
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

    // ---------- Mängelliste ----------

    private fun addOpen(path: String, problem: String, art: String) {
        if (offen.none { it.path == path && it.problem == problem }) offen.add(Mangel(path, problem, art))
        syncOpen()
    }

    private fun syncOpen() {
        Progress.openItems.clear()
        for (m in offen) Progress.openItems.add("${m.path}: ${m.problem.take(140)}")
        val arr = JSONArray()
        for (m in offen) arr.put(JSONObject().put("pfad", m.path).put("problem", m.problem).put("art", m.art))
        planRef?.put("offen", arr)
    }

    private fun loadOpen(plan: JSONObject) {
        offen.clear()
        val a = plan.optJSONArray("offen") ?: return
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            offen.add(Mangel(o.optString("pfad"), o.optString("problem"), o.optString("art")))
        }
        syncOpen()
    }

    // ---------- Hauptablauf ----------

    suspend fun generate(prompt: String, saved: JSONObject?, existing: List<PFile>, tech: String, projectName: String): GenResult {
        val files = existing.map { PFile(it.path, it.content) }.toMutableList()
        val t = when (tech) {
            "hybrid" -> "hybrid"
            "native", "kotlin" -> "native"
            else -> "web"
        }
        val plan: JSONObject
        if (saved != null && saved.optJSONArray("module") != null) {
            plan = saved
            planRef = plan
            loadOpen(plan)
            log("Fortsetzen mit dem gesicherten Plan.")
        } else {
            plan = makePlan(prompt, t, projectName)
            planRef = plan
            val scaffold = Scaffold.files(plan.optString("tech"), plan.optString("variante"), projectName, plan.optString("paket"))
            files.addAll(scaffold)
            log("Der Projektrahmen (Build-Dateien, Manifest, Workflow) wurde aus der geprüften Vorlage angelegt.")
            save(scaffold, plan)
            makeFilePlan(plan, scaffold)
            save(emptyList(), plan)
        }
        Progress.reqTotal = plan.optJSONArray("anforderungen")?.length() ?: 0
        val done = plan.optJSONArray("fertig") ?: JSONArray().also { plan.put("fertig", it) }
        val modules = plan.getJSONArray("module")
        Progress.startRun(modules.length(), done.length())
        coroutineScope {
            var pend: Pend? = null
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
                // Die Prüfung des vorigen Moduls abschließen; die des aktuellen läuft im Hintergrund weiter,
                // während das nächste Modul geschrieben wird.
                val prev = pend
                if (prev != null) applyReview(plan, prev, files)
                val snapshot = files.toList()
                pend = Pend(m, mine, async { safeReview(plan, m, mine, snapshot) })
            }
            val last = pend
            if (last != null) applyReview(plan, last, files)
        }

        Progress.phase = "Verweisprüfung"
        Progress.detail = "Prüft ohne KI, ob alle verwendeten Dateien und Ressourcen vorhanden und nicht leer sind"
        val refChanged = refCheck(plan, files)
        if (refChanged.isNotEmpty()) save(refChanged, plan)

        val testChanged = selfTestWeb(plan, files)
        if (testChanged.isNotEmpty()) save(testChanged, plan)

        val changed = endControl(plan, files)
        if (changed.isNotEmpty()) save(changed, plan)

        val fixed = nachbessern(plan, files)
        if (fixed.isNotEmpty()) save(fixed, plan)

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
        if (offen.isEmpty()) {
            log("Alle Punkte der Mängelliste sind erledigt.")
        } else {
            log("Offene Punkte (${offen.size}), die die KI nicht lösen konnte:")
            for (m in offen) log("• ${m.path}: ${m.problem.take(200)}")
        }
        save(emptyList(), plan)
        return GenResult(files, plan)
    }

    // ---------- Build-Fehler beheben ----------

    private fun isBuildFile(p: String): Boolean =
        p.endsWith("build.gradle.kts") || p.endsWith("settings.gradle.kts") || p.endsWith("AndroidManifest.xml") ||
            p == "package.json" || p == "capacitor.config.json" || p == "gradle.properties"

    /**
     * Behebt die echten Fehlerzeilen eines Builds. Die Originalzeilen gehen direkt an Nemotron; ein Gedächtnis
     * verhindert, dass dieselbe Reparatur immer wieder versucht wird.
     */
    suspend fun fixBuild(
        files: List<PFile>, errors: List<String>, history: MutableList<String>,
        attempts: MutableMap<String, Int>, plan: JSONObject
    ): List<PFile> {
        val work = files.map { PFile(it.path, it.content) }.toMutableList()
        val named = BuildErrors.fileNames(errors)
        var targets = work.filter { it.path.substringAfterLast('/') in named }
        if (targets.isEmpty()) targets = work.filter { isBuildFile(it.path) }
        if (targets.isEmpty()) throw IOException("Der Fehler nennt keine Datei des Projekts: ${errors.firstOrNull()?.take(200)}")
        val probs = JSONArray()
        for (t in targets.take(8)) {
            val n = (attempts[t.path] ?: 0) + 1
            attempts[t.path] = n
            if (n > 5) {
                val text = "${t.path}: Build-Fehler bleibt trotz 5 Reparaturen – ${errors.firstOrNull()?.take(160)}"
                if (!Progress.openItems.contains(text)) Progress.openItems.add(text)
                continue
            }
            val base = t.path.substringAfterLast('/')
            val own = errors.filter { it.contains(base) }.ifEmpty { errors }
            val strategy = if (n >= 3) {
                " Frühere Reparaturen dieser Datei haben nicht geholfen. Schreibe sie grundlegend neu, einfacher und " +
                    "robuster, und verwende nur die vorhandenen Bibliotheken."
            } else {
                ""
            }
            probs.put(
                JSONObject().put("pfad", t.path)
                    .put(
                        "problem",
                        "Build-Fehler (Originalzeilen):\n${own.joinToString("\n").take(3500)}\n\n" +
                            "Bisherige Versuche:\n${history.takeLast(6).joinToString("\n").ifEmpty { "(keine)" }}"
                    )
                    .put("loesung", "Ursache beheben.$strategy")
            )
        }
        if (probs.length() == 0) throw IOException("Alle betroffenen Dateien wurden schon mehrfach repariert – siehe offene Punkte.")
        val changed = applyProblems(work, probs, plan)
        history.add("Fehler: ${errors.firstOrNull()?.take(150)} → geändert: ${changed.joinToString()}")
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

    private fun splitText(t: String, size: Int): List<String> {
        val out = mutableListOf<String>()
        var start = 0
        while (start < t.length) {
            var end = minOf(t.length, start + size)
            if (end < t.length) {
                val nl = t.lastIndexOf('\n', end)
                if (nl > start + size / 2) end = nl
            }
            out.add(t.substring(start, end))
            start = end
        }
        return out
    }

    /** Zerlegt die ganze Beschreibung in nummerierte Anforderungen im Wortlaut des Nutzers – nichts wird weggelassen. */
    private suspend fun extractRequirements(prompt: String): JSONArray {
        val parts = if (prompt.length <= 60_000) listOf(prompt) else splitText(prompt, 55_000)
        val out = JSONArray()
        var n = 0
        for ((pi, part) in parts.withIndex()) {
            Progress.detail = "Anforderungen aus der Beschreibung ziehen (Teil ${pi + 1} von ${parts.size})"
            val obj = chefJson(
                "Zerlege die folgende Projektbeschreibung in einzelne, genau formulierte Anforderungen. Jede genannte " +
                    "Funktion, jeder Design- oder Bedienwunsch und jede Randbedingung ist eine eigene Anforderung. " +
                    "Übernimm den Wortlaut des Nutzers so genau wie möglich (nur Wiederholungen darfst du zusammenfassen). " +
                    "Lasse NICHTS weg. Das ist Teil ${pi + 1} von ${parts.size}.\n\nBeschreibung:\n$part\n\n" +
                    "JSON: {\"anforderungen\":[{\"id\":\"A1\",\"text\":\"...\"}]}"
            )
            val arr = obj.optJSONArray("anforderungen") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val t = arr.getJSONObject(i).optString("text").trim()
                if (t.isNotEmpty()) {
                    n++
                    out.put(JSONObject().put("id", "A$n").put("text", t))
                }
            }
        }
        if (out.length() == 0) out.put(JSONObject().put("id", "A1").put("text", prompt.take(2000)))
        return out
    }

    private suspend fun makePlan(prompt: String, tech: String, name: String): JSONObject {
        Progress.phase = "Planung"
        log("Der Chef zerlegt deine Beschreibung in einzelne Anforderungen …")
        val reqs = extractRequirements(prompt)
        log("Der Chef hat ${reqs.length()} Anforderungen erfasst.")
        val pkg = Scaffold.pkg(name)
        val reqText = (0 until reqs.length()).joinToString("\n") {
            val o = reqs.getJSONObject(it)
            "${o.optString("id")}: ${o.optString("text")}"
        }
        val chosen = if (tech == "native") chooseVariant(reqText) else ""
        val variant = Scaffold.variantFor(tech, chosen)
        val rahmen = Scaffold.rahmen(tech, variant, pkg)
        Progress.detail = "Der Chef plant die Module"
        val basis = if (prompt.length <= 100_000) "Vollständige Beschreibung des Nutzers:\n$prompt\n\n" else ""
        val plan = chefJson(
            basis + "Anforderungen (nummeriert, im Wortlaut des Nutzers):\n$reqText\n\n" +
                "Die Technik ist festgelegt: ${Scaffold.stackName(tech, variant)}. " +
                "Der Projektrahmen existiert bereits und wird nicht geplant:\n$rahmen\n\n" +
                "Teile die App in 4 bis 20 Module (Arbeitspakete) und ordne JEDE Anforderung mindestens einem Modul zu " +
                "(über die IDs). Das erste Modul enthält die Startseite bzw. MainActivity und die Grundstruktur der " +
                "Oberfläche. Pro Modul nur Name, ein Satz Ziel und die Anforderungs-IDs; keine Dateien aufzählen. Halte " +
                "die Module klein: höchstens 4 bis 5 Dateien pro Modul, jede Datei unter etwa 200 Zeilen. Nenne pro Modul bis zu drei " +
                "Bibliotheken oder Frameworks, deren aktuelle Dokumentation dafür hilfreich ist (zum Beispiel " +
                "\"Jetpack Compose\", \"Media3\", \"hls.js\"). Bei Hybrid: ein Modul für die TV-Oberfläche (TvApp) und ein " +
                "Modul für die Web-Oberfläche (index.html).\n" +
                "JSON: {\"module\":[{\"name\":\"...\",\"ziel\":\"...\",\"anforderungen\":[\"A1\",\"A2\"],\"bibliotheken\":[\"...\"]}]}"
        )
        val modules = plan.optJSONArray("module")
        if (modules == null || modules.length() == 0) throw IOException("Der Plan enthält keine Module")
        // jede Anforderung muss einem Modul zugeordnet sein
        val assigned = HashSet<String>()
        for (i in 0 until modules.length()) {
            val ids = modules.getJSONObject(i).optJSONArray("anforderungen") ?: continue
            for (k in 0 until ids.length()) assigned.add(ids.optString(k))
        }
        val last = modules.getJSONObject(modules.length() - 1)
        val lastIds = last.optJSONArray("anforderungen") ?: JSONArray().also { last.put("anforderungen", it) }
        for (i in 0 until reqs.length()) {
            val id = reqs.getJSONObject(i).optString("id")
            if (id !in assigned) lastIds.put(id)
        }
        plan.put("stack", Scaffold.stackName(tech, variant))
        plan.put("tech", tech)
        plan.put("variante", variant)
        plan.put("paket", pkg)
        plan.put("rahmen", rahmen)
        plan.put("anforderungen", reqs)
        plan.put("kurzfassung", prompt.take(1500))
        plan.put("fertig", JSONArray())
        plan.put("komplett", false)
        plan.put("vertrag", makeContract(plan, reqText))
        log("Technik: ${plan.optString("stack")} – ${modules.length()} Module.")
        return plan
    }

    /** Der Chef wählt innerhalb von „Natives Android“ die passende Sprache und Technik. */
    private suspend fun chooseVariant(reqText: String): String {
        Progress.detail = "Der Chef wählt die passende native Technik"
        val q = "Anforderungen einer nativen Android-App:\n$reqText\n\nWähle die passende native Technik: " +
            "\"kotlin-compose\" (modern, Kotlin mit Jetpack Compose, der Standard) oder \"java-views\" (klassisch mit " +
            "Java, XML-Layouts und Leanback für Android TV). Nimm java-views nur, wenn die Anforderungen klar dafür sprechen. " +
            "JSON: {\"variante\":\"kotlin-compose\"}"
        return try {
            chefJson(q).optString("variante")
        } catch (e: JSONException) {
            ""
        } catch (e: IOException) {
            ""
        }
    }

    /** Schnittstellen-Vertrag: gemeinsame Namen, an die sich alle Module (auch parallel geschriebene Dateien) halten. */
    private suspend fun makeContract(plan: JSONObject, reqText: String): String {
        Progress.detail = "Der Chef legt gemeinsame Namen und Schnittstellen fest"
        val modules = plan.getJSONArray("module")
        val overview = (0 until modules.length()).joinToString("\n") {
            "- ${modules.getJSONObject(it).optString("name")}: ${modules.getJSONObject(it).optString("ziel")}"
        }
        val q = "Anforderungen:\n$reqText\n\nModule:\n$overview\n\nProjektrahmen:\n${plan.optString("rahmen")}\n\n" +
            "Lege einen SCHNITTSTELLEN-VERTRAG fest, an den sich alle Module halten müssen, damit die Teile später " +
            "zusammenpassen: gemeinsame Datenstrukturen (Namen und Felder), Funktionen, die Module untereinander aufrufen " +
            "(Name, Parameter, Rückgabe), bei Web die Element-IDs, CSS-Klassen, Ereignisnamen und Speicher-Schlüssel " +
            "(localStorage), bei Kotlin die Klassen-, Funktions- und Routennamen. Höchstens etwa 5000 Zeichen, nur " +
            "Namen und Signaturen, kein Code. JSON: {\"vertrag\":\"...\"}"
        return try {
            chefJson(q).optString("vertrag").take(8000)
        } catch (e: JSONException) {
            ""
        } catch (e: IOException) {
            ""
        }
    }

    private fun modReq(plan: JSONObject, m: JSONObject): String {
        val ids = m.optJSONArray("anforderungen") ?: return ""
        val reqs = plan.optJSONArray("anforderungen") ?: return ""
        val map = HashMap<String, String>()
        for (i in 0 until reqs.length()) {
            val o = reqs.getJSONObject(i)
            map[o.optString("id")] = o.optString("text")
        }
        val sb = StringBuilder()
        for (i in 0 until ids.length()) {
            val id = ids.optString(i)
            val t = map[id]
            if (t != null) sb.append("- $id: $t\n")
        }
        return sb.toString()
    }

    // ---------- Module ----------

    private fun contains(arr: JSONArray, v: String): Boolean {
        for (i in 0 until arr.length()) if (arr.optString(i) == v) return true
        return false
    }

    /** Größe einer Schreib-Gruppe in Zeilen; wird kleiner, wenn Antworten abgeschnitten werden. */
    private var groupLines = 500

    private fun groupItems(items: List<Item>, maxLines: Int): List<List<Item>> {
        val out = mutableListOf<List<Item>>()
        var cur = mutableListOf<Item>()
        var sum = 0
        for (it in items) {
            val n = it.lines.coerceIn(10, 1000)
            if (cur.isNotEmpty() && sum + n > maxLines) {
                out.add(cur)
                cur = mutableListOf()
                sum = 0
            }
            cur.add(it)
            sum += n
        }
        if (cur.isNotEmpty()) out.add(cur)
        return out
    }

    private suspend fun buildModule(prompt: String, plan: JSONObject, m: JSONObject, all: List<PFile>, first: Boolean): List<PFile> {
        val name = m.optString("name")
        val list = stepList(prompt, plan, m, all)
        moduleDocs = docsFor(m)
        val mine = mutableListOf<PFile>()
        Progress.filesTotal = list.size
        val parallel = if (first) 1 else s.nvParallel.coerceIn(1, 4)
        val siblings = list.joinToString("\n") { "- ${it.path}: ${it.purpose}" }
        val resultMap = LinkedHashMap<String, PFile>()
        for (item in list) {
            val have = all.firstOrNull { it.path == item.path }
            if (have != null) resultMap[item.path] = have // beim Fortsetzen: schon gesichert
        }
        var doneCount = resultMap.size
        Progress.filesDone = doneCount
        val todo = list.filter { it.path !in resultMap }
        val groups = groupItems(todo, groupLines)
        if (groups.isNotEmpty()) {
            log("Nemotron schreibt ${todo.size} Datei(en) in ${groups.size} Auftrag/Aufträgen (je etwa $groupLines Zeilen).")
            if (parallel > 1) log("Bis zu $parallel Aufträge laufen gleichzeitig.")
        }
        val sem = Semaphore(parallel)
        val lock = Mutex()
        var started = 0
        coroutineScope {
            for (g in groups) {
                launch {
                    sem.withPermit {
                        val names = g.joinToString { it.path.substringAfterLast('/') }
                        val ctxFiles = lock.withLock {
                            started += g.size
                            log("Nemotron schreibt: $names ($started von ${todo.size})")
                            Progress.detail = "Dateien $started von ${todo.size}: $names"
                            all + resultMap.values
                        }
                        val written = writeGroupValidated(prompt, plan, m, ctxFiles, g, siblings)
                        for (item in g) {
                            val content = written[item.path] ?: continue
                            val f = PFile(item.path, content)
                            lock.withLock {
                                resultMap[item.path] = f
                                doneCount++
                                plan.optJSONObject("aktuell")?.put("geschrieben", doneCount)
                                Progress.filesDone = doneCount
                            }
                            save(listOf(f), plan)
                        }
                    }
                }
            }
        }
        mine.addAll(list.mapNotNull { resultMap[it.path] })
        return mine
    }

    private suspend fun safeReview(plan: JSONObject, m: JSONObject, mine: List<PFile>, snapshot: List<PFile>): JSONArray {
        val name = m.optString("name")
        return try {
            log("Der Chef prüft Modul „$name“ …")
            review(plan, m, mine, snapshot)
        } catch (e: JSONException) {
            log("Die Prüfung von „$name“ lieferte kein gültiges Ergebnis.")
            JSONArray()
        } catch (e: IOException) {
            log("Die Prüfung von „$name“ war nicht möglich: ${e.message?.take(100)}")
            JSONArray()
        }
    }

    /** Wendet die Prüfergebnisse an und prüft die geänderten Dateien noch einmal (höchstens 2 Runden). */
    private suspend fun applyReview(plan: JSONObject, p: Pend, files: MutableList<PFile>) {
        val name = p.m.optString("name")
        var probs = p.probs.await()
        for (round in 1..2) {
            if (probs.length() == 0) {
                if (round == 1) log("Chef: keine Probleme in „$name“.")
                break
            }
            log("Der Chef fand ${probs.length()} Problem(e) in „$name“ – Nemotron korrigiert.")
            val changed = applyProblems(files, probs, plan)
            save(files.filter { it.path in changed }, plan)
            if (round == 2) break
            probs = safeReview(plan, p.m, files.filter { it.path in changed }, files.toList())
        }
    }

    private fun reqTextOf(plan: JSONObject): String {
        val reqs = plan.optJSONArray("anforderungen") ?: return ""
        return (0 until reqs.length()).joinToString("\n") {
            "${reqs.getJSONObject(it).optString("id")}: ${reqs.getJSONObject(it).optString("text")}"
        }
    }

    /** Dateiplan für das GANZE Projekt mit den öffentlichen Namen jeder Datei, damit alle Module dieselben Namen kennen. */
    private suspend fun makeFilePlan(plan: JSONObject, scaffold: List<PFile>) {
        Progress.phase = "Planung"
        Progress.detail = "Der Chef plant alle Dateien des Projekts mit ihren Schnittstellen"
        val modules = plan.getJSONArray("module")
        val modText = (0 until modules.length()).joinToString("\n") {
            val o = modules.getJSONObject(it)
            "- ${o.optString("name")}: ${o.optString("ziel")} [Anforderungen: ${o.optJSONArray("anforderungen")}]"
        }
        val q = "Projektrahmen:\n${plan.optString("rahmen")}\n\nSchnittstellen-Vertrag:\n${plan.optString("vertrag").take(6000)}\n\n" +
            "Anforderungen (Wortlaut):\n${reqTextOf(plan).take(40_000)}\n\nModule:\n$modText\n\n" +
            "Bereits vorhanden (nicht planen):\n${scaffold.joinToString("\n") { "- ${it.path}" }}\n\n" +
            "Plane JETZT alle Dateien des GANZEN Projekts, modulweise. Pro Datei: modul (Name wie oben), pfad, zweck, " +
            "zeilen (geschätzt, höchstens etwa 200) und schnittstelle: die öffentlichen Namen mit Signaturen, die andere " +
            "Dateien verwenden dürfen (zum Beispiel \"class Movie(id: String, title: String); fun loadMovies(): List<Movie>\" " +
            "oder \"function renderList(items); Element #list\"). Höchstens 5 Dateien pro Modul, keine Binärdateien, keine " +
            "Build-Dateien, kein Manifest, keine Workflow-Datei. Alle Dateien müssen zusammenpassen: Wer etwas verwendet, " +
            "nutzt genau die hier genannten Namen. " +
            "JSON: {\"dateien\":[{\"modul\":\"...\",\"pfad\":\"...\",\"zweck\":\"...\",\"zeilen\":120,\"schnittstelle\":\"...\"}]}"
        val arr = try {
            chefJson(q).optJSONArray("dateien")
        } catch (e: JSONException) {
            null
        } catch (e: IOException) {
            null
        }
        if (arr == null || arr.length() == 0) {
            log("Der Chef lieferte keinen Dateiplan für das ganze Projekt – die Dateien werden je Modul geplant.")
            return
        }
        val valid = JSONArray()
        val taken = HashSet<String>()
        for (f in scaffold) taken.add(f.path)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val p = cleanPath(o.optString("pfad")) ?: continue
            if (!taken.add(p)) continue
            valid.put(
                JSONObject().put("modul", o.optString("modul")).put("pfad", p).put("zweck", o.optString("zweck"))
                    .put("zeilen", o.optInt("zeilen", 120)).put("schnittstelle", o.optString("schnittstelle").take(400))
            )
        }
        plan.put("dateiplan", valid)
        log("Dateiplan: ${valid.length()} Dateien für das ganze Projekt.")
    }

    private fun filePlanFor(plan: JSONObject, module: String, all: List<PFile>): List<Item> {
        val arr = plan.optJSONArray("dateiplan") ?: return emptyList()
        val out = mutableListOf<Item>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (!o.optString("modul").trim().equals(module.trim(), ignoreCase = true)) continue
            val p = o.optString("pfad")
            if (all.none { it.path == p }) out.add(Item(p, o.optString("zweck"), o.optInt("zeilen", 120)))
        }
        return out
    }

    /** Alle geplanten Dateien aller Module mit ihren öffentlichen Namen (für Schreiber und Prüfer). */
    private fun planOverview(plan: JSONObject, limit: Int): String {
        val arr = plan.optJSONArray("dateiplan") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            sb.append("- ${o.optString("pfad")} (${o.optString("modul")}): ${o.optString("zweck")}")
            val sch = o.optString("schnittstelle")
            if (sch.isNotBlank()) sb.append(" | Namen: ").append(sch)
            sb.append('\n')
            if (sb.length > limit) break
        }
        return sb.toString().take(limit)
    }


    /** Dateiliste des Moduls: beim Fortsetzen die gesicherte, sonst neu von Nemotron geplant und sofort gesichert. */
    private suspend fun stepList(prompt: String, plan: JSONObject, m: JSONObject, all: List<PFile>): List<Item> {
        val name = m.optString("name")
        val cur = plan.optJSONObject("aktuell")
        if (cur != null && cur.optString("modul") == name) {
            val arr = cur.optJSONArray("dateien")
            if (arr != null && arr.length() > 0) {
                val out = mutableListOf<Item>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    out.add(Item(o.optString("pfad"), o.optString("zweck"), o.optInt("zeilen", 120)))
                }
                log("Die gesicherte Dateiliste des Moduls wird fortgesetzt.")
                return out
            }
        }
        val planned = filePlanFor(plan, name, all)
        val list = if (planned.isNotEmpty()) planned else listFiles(prompt, plan, m, all)
        val arr = JSONArray()
        for (p in list) arr.put(JSONObject().put("pfad", p.path).put("zweck", p.purpose).put("zeilen", p.lines))
        plan.put("aktuell", JSONObject().put("modul", name).put("dateien", arr).put("geschrieben", 0))
        save(emptyList(), plan)
        return list
    }

    private suspend fun listFiles(prompt: String, plan: JSONObject, m: JSONObject, all: List<PFile>): List<Item> {
        val modules = plan.getJSONArray("module")
        val overview = (0 until modules.length()).joinToString("\n") {
            "- ${modules.getJSONObject(it).optString("name")}: ${modules.getJSONObject(it).optString("ziel")}"
        }
        val known = all.joinToString("\n") { "- ${it.path}" }
        val user = "Vollständige Projektbeschreibung:\n${prompt.take(8000)}\n\nProjektrahmen (fest, existiert bereits):\n" +
            "${plan.optString("rahmen")}\n\nSchnittstellen-Vertrag:\n${plan.optString("vertrag").take(6000)}\n\n" +
            "Module:\n$overview\n\nBereits vorhandene Dateien:\n$known\n\n" +
            "Anforderungen dieses Moduls (Wortlaut des Nutzers):\n${modReq(plan, m)}\n" +
            "Liste ALLE Dateien auf, die für das Modul „${m.optString("name")}“ (${m.optString("ziel")}) neu erstellt " +
            "werden müssen, damit jede dieser Anforderungen vollständig funktioniert und mit den anderen Modulen " +
            "zusammenpasst. Keine Binärdateien, keine bereits vorhandenen Dateien, keine Build-Dateien, kein Manifest " +
            "und keine Workflow-Datei (der Projektrahmen existiert bereits). Plane höchstens 5 Dateien pro Modul und " +
            "jede Datei so, dass sie höchstens etwa 200 Zeilen lang wird; teile größere Bereiche in mehrere Dateien. " +
            "Schätze für jede Datei die Zeilenzahl („zeilen“). " +
            "Nur JSON: {\"dateien\":[{\"pfad\":\"...\",\"zweck\":\"...\",\"zeilen\":120}]}"
        var lastErr = ""
        for (attempt in 1..2) {
            try {
                val arr = extractJson(nvChat("Du planst Projektdateien. Antworte ausschließlich mit gültigem JSON.", user))
                    .optJSONArray("dateien") ?: JSONArray()
                val out = mutableListOf<Item>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val p = cleanPath(o.optString("pfad")) ?: continue
                    if (all.none { it.path == p }) out.add(Item(p, o.optString("zweck"), o.optInt("zeilen", 120)))
                }
                if (out.isNotEmpty()) return out
                lastErr = "leere Dateiliste"
            } catch (e: JSONException) {
                lastErr = e.message ?: "JSON"
            }
        }
        throw IOException("Nemotron lieferte keine brauchbare Dateiliste für „${m.optString("name")}“: $lastErr")
    }

    // ---------- Gruppen schreiben ----------

    private val fileRx = Regex("""####\s*FILE:\s*(.+?)\s*\n(.*?)\n####\s*END FILE""", RegexOption.DOT_MATCHES_ALL)

    /** Liest die vollständigen Dateien aus einer Gruppen-Antwort; eine abgeschnittene letzte Datei fällt weg. */
    private fun parseFiles(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (mt in fileRx.findAll(text)) {
            val path = cleanPath(mt.groupValues[1].trim().trim('`', '*')) ?: continue
            val body = stripFence(mt.groupValues[2])
            if (body.isNotBlank()) out[path] = body
        }
        return out
    }

    private suspend fun writeGroup(
        prompt: String, plan: JSONObject, m: JSONObject, done: List<PFile>, group: List<Item>,
        siblings: String, hint: String
    ): ChatResult {
        val ctx = buildString {
            var total = 0
            for (f in done) {
                if (total + f.content.length > 25_000) {
                    append("(weitere Datei: ${f.path})\n")
                    continue
                }
                append("=== ${f.path} ===\n${f.content}\n")
                total += f.content.length
            }
        }
        val ui = group.any { isUiFile(it.path) }
        val skillsText = if (ui) Skills.textFor(s, Skills.WRITE, Skills.DESIGN, limit = 6000) else Skills.textFor(s, Skills.WRITE, limit = 6000)
        val user = "Gesamtbeschreibung der App:\n${prompt.take(8000)}\n\n" +
            "Projektrahmen (fest, nicht ändern):\n${plan.optString("rahmen")}\n\n" +
            "Schnittstellen-Vertrag (verbindlich):\n${plan.optString("vertrag").take(6000)}\n\n" +
            "Aktuelles Modul: ${m.optString("name")} – ${m.optString("ziel")}\n" +
            "Anforderungen dieses Moduls (Wortlaut des Nutzers):\n${modReq(plan, m)}\n" +
            "Alle geplanten Dateien dieses Moduls (verwende exakt diese Namen und Pfade für Verweise):\n$siblings\n\n" +
            (planOverview(plan, 10_000).let { if (it.isNotBlank()) "Projektweiter Dateiplan mit den öffentlichen Namen aller Module (nutze genau diese Namen):\n$it\n" else "" }) +
            "Vorhandene Namen im Projekt (Symbolindex):\n${Symbols.build(done, 6000)}\n\n" +
            (if (moduleDocs.isNotBlank()) "Aktuelle Dokumentation (Context7):\n$moduleDocs\n\n" else "") +
            skillsText +
            "Bereits geschriebene Dateien:\n$ctx\n" +
            "Schreibe jetzt vollständig diese Dateien, eine nach der anderen:\n" +
            group.joinToString("\n") { "- ${it.path}: ${it.purpose}" } +
            "\n\nFormat der Antwort (genau so, ohne Erklärungen und ohne Markdown-Zäune):\n" +
            "#### FILE: <pfad>\n<kompletter Dateiinhalt>\n#### END FILE\n" +
            (if (hint.isNotBlank()) "\n$hint" else "")
        return nvChatFull(coder, user, s.thinkMode == "always")
    }

    /**
     * Schreibt eine Gruppe von Dateien in einem Auftrag, prüft jede Datei sofort und wiederholt nur die fehlenden
     * oder fehlerhaften. Bleibt etwas übrig, wird es einzeln geschrieben.
     */
    private suspend fun writeGroupValidated(
        prompt: String, plan: JSONObject, m: JSONObject, done: List<PFile>, group: List<Item>, siblings: String
    ): Map<String, String> {
        val accepted = LinkedHashMap<String, String>()
        var pending: List<Item> = group
        var hint = ""
        var truncatedOnce = false
        var attemptsUsed = 0
        for (attempt in 0..1) {
            attemptsUsed++
            val r = writeGroup(prompt, plan, m, done, pending, siblings, hint)
            if (r.truncated) {
                truncatedOnce = true
                groupLines = maxOf(150, groupLines * 6 / 10)
                log("Die Antwort war zu lang und wurde abgeschnitten – die Gruppen werden kleiner (jetzt etwa $groupLines Zeilen).")
            }
            val parsed = parseFiles(r.text)
            val bad = mutableListOf<Item>()
            val reasons = mutableListOf<String>()
            for (item in pending) {
                val c = parsed[item.path]
                if (c == null) {
                    bad.add(item)
                    reasons.add("${item.path}: fehlt oder wurde abgeschnitten")
                    continue
                }
                val prob = Validator.check(item.path, c, false)
                if (prob == null) {
                    accepted[item.path] = c
                } else {
                    bad.add(item)
                    reasons.add("${item.path}: $prob")
                }
            }
            if (bad.isEmpty()) {
                pending = emptyList()
                break
            }
            Stats.rewrites += bad.size
            log("Qualitätskontrolle: ${bad.size} von ${pending.size} Datei(en) werden neu geschrieben (${reasons.joinToString("; ").take(300)}).")
            pending = bad
            hint = "ACHTUNG: Folgende Dateien fehlten oder waren fehlerhaft: ${reasons.joinToString("; ")}. Schreibe NUR diese " +
                "Dateien jetzt neu, vollständig und bis zum Ende; halte jede unter etwa 200 Zeilen."
        }
        if (!truncatedOnce && pending.isEmpty() && attemptsUsed == 1 && groupLines < 700) {
            groupLines = minOf(700, groupLines * 115 / 100)
        }
        for (item in pending) {
            val ctx = done + accepted.map { PFile(it.key, it.value) }
            accepted[item.path] = writeValidated(prompt, plan, m, ctx, item.path, item.purpose, siblings)
        }
        return accepted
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
        val skillsText = if (isUiFile(path)) Skills.textFor(s, Skills.WRITE, Skills.DESIGN, limit = 6000) else Skills.textFor(s, Skills.WRITE, limit = 6000)
        val user = "Gesamtbeschreibung der App:\n${prompt.take(8000)}\n\n" +
            "Projektrahmen (fest, nicht ändern):\n${plan.optString("rahmen")}\n\n" +
            "Schnittstellen-Vertrag (verbindlich):\n${plan.optString("vertrag").take(6000)}\n\n" +
            "Aktuelles Modul: ${m.optString("name")} – ${m.optString("ziel")}\n" +
            "Anforderungen dieses Moduls (Wortlaut des Nutzers):\n${modReq(plan, m)}\n" +
            "Alle geplanten Dateien dieses Moduls (einige werden gleichzeitig geschrieben; verwende exakt diese Namen " +
            "und Pfade für Verweise):\n$siblings\n\n" +
            (planOverview(plan, 10_000).let { if (it.isNotBlank()) "Projektweiter Dateiplan mit den öffentlichen Namen aller Module (nutze genau diese Namen):\n$it\n" else "" }) +
            "Vorhandene Namen im Projekt (Symbolindex):\n${Symbols.build(done, 8000)}\n\n" +
            (if (moduleDocs.isNotBlank()) "Aktuelle Dokumentation (Context7):\n$moduleDocs\n\n" else "") +
            skillsText +
            "Bereits geschriebene Dateien:\n$ctx\n" +
            "Schreibe jetzt vollständig die Datei: $path\nZweck: $purpose" +
            (if (hint.isNotBlank()) "\n\n$hint" else "")
        val r = nvChatFull(coder, user, s.thinkMode == "always")
        return Pair(stripFence(r.text), r.truncated)
    }

    /** Schreibt eine Datei und prüft sie sofort; fehlerhafte Dateien werden bis zu zweimal neu geschrieben. */
    private suspend fun writeValidated(
        prompt: String, plan: JSONObject, m: JSONObject, done: List<PFile>, path: String, purpose: String,
        siblings: String
    ): String {
        var hint = ""
        var last = ""
        var lastProblem = ""
        for (attempt in 0..2) {
            val r = writeFile(prompt, plan, m, done, path, purpose, siblings, hint)
            last = r.first
            val problem = Validator.check(path, last, r.second) ?: return last
            lastProblem = problem
            Stats.rewrites++
            log("Qualitätskontrolle: $path – $problem (Versuch ${attempt + 1} von 3)")
            hint = "ACHTUNG: Deine letzte Fassung war fehlerhaft: $problem. Schreibe die Datei jetzt NEU, vollständig und " +
                "bis zum Ende. Halte sie unter etwa 200 Zeilen und schreibe nur das Nötige."
        }
        log("Hinweis: $path bleibt auffällig – sie kommt auf die Mängelliste und wird am Ende nachgebessert.")
        addOpen(path, lastProblem, "validator")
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
        plan: JSONObject, m: JSONObject, check: List<PFile>, all: List<PFile>,
        byGemini: Boolean = false, covered: MutableSet<String>? = null
    ): JSONArray {
        val reqs = plan.optJSONArray("anforderungen")
        val reqLine = if (covered != null && reqs != null) {
            "Anforderungen des Nutzers:\n" + (0 until reqs.length()).joinToString("\n") {
                "- ${reqs.getJSONObject(it).optString("id")}: ${reqs.getJSONObject(it).optString("text")}".take(500)
            } + "\n\n"
        } else {
            ""
        }
        val head = "Stack: ${plan.optString("stack")}\n" +
            "Gesamtziel (Anfang der Beschreibung): ${plan.optString("kurzfassung").take(1500)}\n" +
            "Modul: ${m.optString("name")} – ${m.optString("ziel")}\n" +
            (modReq(plan, m).let { if (it.isNotBlank()) "Anforderungen dieses Moduls:\n$it" else "" }) +
            (plan.optString("vertrag").let { if (it.isNotBlank()) "Schnittstellen-Vertrag:\n${it.take(3000)}\n" else "" }) +
            "Alle Dateien im Projekt:\n${all.joinToString("\n") { "- ${it.path}" }.take(8000)}\n\n" +
            (planOverview(plan, 8_000).let { if (it.isNotBlank()) "Projektweiter Dateiplan mit den öffentlichen Namen aller Module:\n$it\n" else "" }) +
            "Namen im Projekt (Symbolindex; Querverweise müssen dazu passen):\n${Symbols.build(all, 10_000)}\n\n" + reqLine
        val out = JSONArray()
        val parts = chunks(check, 50_000)
        for ((ci, chunk) in parts.withIndex()) {
            if (byGemini) Progress.detail = "Gemini prüft Teil ${ci + 1} von ${parts.size}"
            val q = head + Skills.textFor(s, Skills.CHECK) + "Zu prüfende Dateien:\n${dump(chunk)}\n\n" +
                "Prüfe streng: Ist jede Anforderung des Moduls vollständig umgesetzt? Gibt es Compile-Fehler, fehlende " +
                "Importe, Dateien oder Ressourcen, Namen oder Aufrufe, die nicht zum Symbolindex passen, falsche " +
                "Manifest-Einträge, Platzhalter/TODOs oder tatsächlich abgeschnittene Dateien " +
                "(Hinweis: Eine Anzeige mit dem Vermerk „gekürzt“ ist nur verkürzt dargestellt, die Datei ist vollständig)? " +
                (if (covered != null) "Nenne außerdem in „umgesetzt“ die IDs der Anforderungen, die in DIESEN Dateien " +
                    "tatsächlich vollständig umgesetzt sind (nur sichere). " else "") +
                "JSON: {\"probleme\":[{\"pfad\":\"...\",\"problem\":\"...\",\"loesung\":\"...\"}]" +
                (if (covered != null) ",\"umgesetzt\":[\"A1\"]" else "") +
                "} – leeres Array bei „probleme“, wenn alles korrekt ist."
            val obj = if (byGemini) geminiJson(q) else chefJson(q)
            val arr = obj.optJSONArray("probleme") ?: JSONArray()
            for (k in 0 until arr.length()) out.put(arr.getJSONObject(k))
            if (covered != null) {
                val u = obj.optJSONArray("umgesetzt")
                if (u != null) for (k in 0 until u.length()) covered.add(u.optString(k))
            }
        }
        for (k in 0 until minOf(out.length(), 30)) {
            val o = out.getJSONObject(k)
            log("• ${o.optString("pfad")}: ${o.optString("problem").take(170)}")
        }
        return out
    }

    /** Endkontrolle: Gemini geht den gesamten fertigen Code durch und gleicht jede Anforderung ab, der Arbeiter korrigiert. */
    private suspend fun endControl(plan: JSONObject, files: MutableList<PFile>): List<PFile> {
        if (!s.endControl) return finalCheck(plan, files)
        Progress.phase = "Endkontrolle durch Gemini"
        log("Gemini macht die Endkontrolle des gesamten Codes und gleicht jede Anforderung ab …")
        val reqs = plan.optJSONArray("anforderungen") ?: JSONArray()
        val m = JSONObject().put("name", "Gesamtprojekt (Endkontrolle)").put("ziel", plan.optString("kurzfassung").take(400))
        val covered = mutableSetOf<String>()
        val probs = review(plan, m, files, files, byGemini = true, covered = if (reqs.length() > 0) covered else null)
        if (reqs.length() > 0) {
            val sb = StringBuilder()
            var okCount = 0
            for (i in 0 until reqs.length()) {
                val o = reqs.getJSONObject(i)
                if (o.optString("id") in covered) okCount++ else sb.append("- ${o.optString("id")}: ${o.optString("text")}\n")
            }
            Progress.reqDone = okCount
            log("Anforderungen: $okCount von ${reqs.length()} nachweislich umgesetzt.")
            if (okCount < reqs.length()) {
                val q2 = "Diese Anforderungen wurden im Code nicht oder nicht vollständig gefunden:\n$sb\n" +
                    "Alle Dateien:\n${files.joinToString("\n") { "- ${it.path}" }.take(10000)}\n\n" +
                    "Namen im Projekt:\n${Symbols.build(files, 12_000)}\n\n" +
                    "Bestimme je Anforderung die Datei, in der sie umgesetzt oder ergänzt werden muss (auch neue Dateien), " +
                    "und beschreibe genau, was zu tun ist. Ist eine Anforderung in Wahrheit schon vollständig umgesetzt, " +
                    "lasse sie weg. JSON: {\"probleme\":[{\"pfad\":\"...\",\"problem\":\"...\",\"loesung\":\"...\"}]}"
                val extra = geminiJson(q2).optJSONArray("probleme") ?: JSONArray()
                for (k in 0 until extra.length()) {
                    val o = extra.getJSONObject(k)
                    probs.put(o)
                    log("• ${o.optString("pfad")}: ${o.optString("problem").take(170)}")
                }
            }
        }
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
            val arr = Refs.check(files, plan.optString("paket"))
            if (arr.length() == 0) break
            log("Verweisprüfung: ${arr.length()} fehlende oder leere Datei(en) werden nachgeschrieben.")
            for (k in 0 until minOf(arr.length(), 15)) {
                val o = arr.getJSONObject(k)
                log("• ${o.optString("pfad")}: ${o.optString("problem").take(170)}")
            }
            changedAll.addAll(applyProblems(files, arr, plan))
        }
        return files.filter { it.path in changedAll }
    }

    /** Web-App unsichtbar laden und die Konsolenfehler automatisch beheben lassen (bis zu drei Runden). */
    private suspend fun selfTestWeb(plan: JSONObject, files: MutableList<PFile>): List<PFile> {
        if (plan.optString("tech") != "web" && plan.optString("tech") != "hybrid") return emptyList()
        val changedAll = mutableSetOf<String>()
        for (round in 1..3) {
            Progress.phase = "Selbsttest der Web-App"
            Progress.detail = "Die Seite wird unsichtbar geladen (Runde $round)"
            h.gate()
            val errs = h.selfTest()
            if (errs.isEmpty()) {
                log("Selbsttest: keine Fehler in der Konsole.")
                break
            }
            log("Selbsttest: ${errs.size} Fehler – ${errs.first().take(140)}")
            for (e in errs.take(8)) log("  $e")
            if (round == 3) {
                for (e in errs.take(10)) addOpen("(Selbsttest)", e.take(300), "test")
                break
            }
            val names = BuildErrors.fileNames(errs)
            val rel = files.filter { it.path.substringAfterLast('/') in names || it.path.endsWith("index.html") }
            val q = "Beim Start der Web-App treten diese Konsolenfehler auf:\n${errs.take(15).joinToString("\n")}\n\n" +
                "Betroffene Dateien:\n${dump(rel)}\n\nNamen im Projekt:\n${Symbols.build(files, 10_000)}\n\n" +
                Skills.textFor(s, Skills.FIX) +
                "Bestimme die Ursachen und nenne je Datei, was geändert werden muss. " +
                "JSON: {\"probleme\":[{\"pfad\":\"...\",\"problem\":\"...\",\"loesung\":\"...\"}]}"
            val probs = chefJson(q).optJSONArray("probleme") ?: JSONArray()
            if (probs.length() == 0) break
            val ch = applyProblems(files, probs, plan)
            changedAll.addAll(ch)
            save(files.filter { it.path in ch }, plan)
        }
        return files.filter { it.path in changedAll }
    }

    /** Arbeitet am Ende die Mängelliste in mehreren Runden ab; was bleibt, wird als offener Punkt gemeldet. */
    private suspend fun nachbessern(plan: JSONObject, files: MutableList<PFile>): List<PFile> {
        val changedAll = mutableSetOf<String>()
        for (round in 1..3) {
            val probs = JSONArray()
            for (m in offen.filter { it.art == "validator" }) {
                probs.put(JSONObject().put("pfad", m.path).put("problem", m.problem).put("loesung", "Datei vollständig und korrekt schreiben."))
            }
            val refs = Refs.check(files, plan.optString("paket"))
            for (i in 0 until refs.length()) probs.put(refs.getJSONObject(i))
            if (probs.length() == 0) break
            Progress.phase = "Nachbesserung"
            Progress.detail = "Mängelliste, Runde $round: ${probs.length()} Punkt(e)"
            log("Nachbesserung, Runde $round: ${probs.length()} offene(r) Punkt(e).")
            offen.removeAll { it.art == "validator" }
            syncOpen()
            changedAll.addAll(applyProblems(files, probs, plan))
        }
        val left = Refs.check(files, plan.optString("paket"))
        for (i in 0 until left.length()) {
            val o = left.getJSONObject(i)
            addOpen(o.optString("pfad"), o.optString("problem"), "ref")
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
            log("Chef: alles passt zusammen.")
            return emptyList()
        }
        log("Der Chef fand ${probs.length()} Problem(e) – Nemotron korrigiert.")
        val changed = applyProblems(files, probs, plan)
        return files.filter { it.path in changed }
    }

    private suspend fun applyProblems(files: MutableList<PFile>, probs: JSONArray, plan: JSONObject): Set<String> {
        val byPath = LinkedHashMap<String, MutableList<String>>()
        for (i in 0 until probs.length()) {
            val o = probs.getJSONObject(i)
            val p = cleanPath(o.optString("pfad")) ?: continue
            byPath.getOrPut(p) { mutableListOf() }.add("- ${o.optString("problem")} → ${o.optString("loesung")}")
        }
        val changed = mutableSetOf<String>()
        val sem = Semaphore(maxOf(2, minOf(3, s.nvParallel)))
        coroutineScope {
            for ((p, issues) in byPath) {
                launch {
                    sem.withPermit {
                        fixOne(files, p, issues, plan)
                        changed.add(p)
                    }
                }
            }
        }
        return changed
    }

    private suspend fun fixOne(files: MutableList<PFile>, p: String, issues: List<String>, plan: JSONObject) {
        log("Nemotron korrigiert $p")
        val existing = files.find { it.path == p }
        val user = "Stack: ${plan.optString("stack")}\nKurzfassung: ${plan.optString("kurzfassung").take(1500)}\n" +
            "Projektrahmen:\n${plan.optString("rahmen")}\n" +
            "Schnittstellen-Vertrag:\n${plan.optString("vertrag").take(4000)}\n" +
            (planOverview(plan, 6_000).let { if (it.isNotBlank()) "Projektweiter Dateiplan mit den öffentlichen Namen:\n$it\n" else "" }) +
            "Namen im Projekt:\n${Symbols.build(files, 6000)}\n" +
            "Alle Dateien: ${files.joinToString { it.path }.take(6000)}\n\n" +
            Skills.textFor(s, Skills.FIX, Skills.WRITE, limit = 8000) +
            "Aktuelle Datei $p:\n${existing?.content ?: "(Datei existiert noch nicht)"}\n\n" +
            "Behebe diese Probleme und gib die komplette korrigierte Datei aus:\n${issues.joinToString("\n")}"
        val thinkFix = s.thinkMode != "off"
        if (s.patchMode && existing != null && existing.content.lines().size > 60) {
            val patchUser = user + "\n\nWICHTIG: Abweichend davon gibst du diesmal NICHT die ganze Datei aus, sondern nur die " +
                "nötigen Änderungen als Blöcke in genau diesem Format (mehrere Blöcke sind erlaubt):\n" +
                "<<<<<<< SEARCH\n(ein Stück der alten Datei, wörtlich und genau einmal vorhanden)\n=======\n" +
                "(der neue Text)\n>>>>>>> REPLACE"
            val pr = nvChatFull(coder, patchUser, thinkFix)
            val np = Patch.apply(existing.content, pr.text)
            if (np != null && Validator.check(p, np, false) == null) {
                existing.content = np
                log("$p wurde gezielt geändert (nur die betroffenen Stellen).")
                return
            }
            log("Eine gezielte Änderung ist bei $p nicht möglich – die Datei wird neu geschrieben.")
        }
        var fixed = ""
        var hint = ""
        var lastProb = ""
        for (attempt in 0..2) {
            val r = nvChatFull(coder, user + hint, thinkFix)
            fixed = stripFence(r.text)
            val prob = Validator.check(p, fixed, r.truncated)
            if (prob == null) {
                lastProb = ""
                break
            }
            lastProb = prob
            Stats.rewrites++
            log("Qualitätskontrolle: $p – $prob (Versuch ${attempt + 1} von 3)")
            hint = "\n\nACHTUNG: Deine letzte Fassung war fehlerhaft: $prob. Schreibe die Datei NEU, vollständig und bis zum Ende, unter etwa 200 Zeilen."
        }
        if (lastProb.isNotEmpty()) addOpen(p, lastProb, "validator")
        if (existing != null) existing.content = fixed else files.add(PFile(p, fixed))
    }
}
