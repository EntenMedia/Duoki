package de.entenmedia.duoapp

import org.json.JSONArray
import org.json.JSONObject

/** Ein geladener Skill (Anweisungstext aus einer SKILL.md). */
class Skill(
    val id: String,
    val name: String,
    val source: String,
    val path: String,
    var enabled: Boolean,
    val phase: String,
    val license: String,
    val text: String
)

object Skills {
    const val WRITE = "schreiben"
    const val DESIGN = "design"
    const val CHECK = "pruefen"
    const val FIX = "fehler"

    val phaseLabels = mapOf(WRITE to "Schreiben", DESIGN to "Design", CHECK to "Prüfen", FIX to "Fehlersuche")

    /** Quellen aus deiner Liste (owner/repo auf GitHub). */
    val sources = listOf(
        "android/skills",
        "monishwar007/clean-code",
        "luckys/agent-skills",
        "GuillemRoca/agent-skills-android",
        "addyosmani/agent-skills",
        "hidekatsu-izuno/design-system-skills",
        "hueyexe/frontend-agent-skills"
    )

    /** Standard-Skills: Repository und Ordnername der SKILL.md. */
    val defaults = listOf(
        "obra/superpowers" to "systematic-debugging",
        "obra/superpowers" to "verification-before-completion",
        "obra/superpowers" to "requesting-code-review",
        "multica-ai/andrej-karpathy-skills" to "karpathy-guidelines",
        "anthropics/skills" to "frontend-design"
    )

    fun phaseFor(name: String): String {
        val tokens = name.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
        fun has(vararg w: String) = tokens.any { t -> w.any { t == it || t.startsWith(it) } }
        return when {
            has("debug", "troubleshoot", "error", "fix") -> FIX
            has("review", "verification", "verify", "audit", "check") -> CHECK
            has("design", "frontend", "ui", "ux", "visual", "style", "accessibility") -> DESIGN
            else -> WRITE
        }
    }

    /** Entfernt den Kopf (YAML) und kürzt auf eine Länge, die in jede Anfrage passt. */
    fun clean(raw: String, limit: Int = 6000): String {
        var t = raw.replace("\r", "").trim()
        if (t.startsWith("---")) {
            val end = t.indexOf("\n---", 3)
            if (end > 0) t = t.substring(end + 4).trim()
        }
        return if (t.length > limit) t.take(limit) + "\n[… gekürzt]" else t
    }

    fun load(p: Prefs): MutableList<Skill> {
        val out = mutableListOf<Skill>()
        try {
            val arr = JSONArray(p.skillsJson)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    Skill(
                        o.getString("id"), o.optString("name"), o.optString("source"), o.optString("path"),
                        o.optBoolean("enabled", true), o.optString("phase", WRITE), o.optString("license", "?"),
                        o.optString("text")
                    )
                )
            }
        } catch (e: Exception) {
        }
        return out
    }

    fun save(p: Prefs, list: List<Skill>) {
        val arr = JSONArray()
        for (s in list) {
            arr.put(
                JSONObject().put("id", s.id).put("name", s.name).put("source", s.source).put("path", s.path)
                    .put("enabled", s.enabled).put("phase", s.phase).put("license", s.license).put("text", s.text)
            )
        }
        p.skillsJson = arr.toString()
    }

    /** Text aller aktiven Skills der genannten Phasen (inklusive meines eigenen Skills), höchstens [limit] Zeichen. */
    fun textFor(p: Prefs, vararg phases: String, limit: Int = 12_000): String {
        val sb = StringBuilder()
        if (p.ownSkillOn && phases.any { it == WRITE || it == CHECK }) {
            sb.append("### Coding-Qualität (DuoApp, eigener Skill)\n").append(OWN).append("\n\n")
        }
        for (s in load(p)) {
            if (!s.enabled || s.phase !in phases) continue
            val block = "### ${s.name} (${s.source})\n${s.text}\n\n"
            if (sb.length + block.length > limit) break
            sb.append(block)
        }
        if (sb.isEmpty()) return ""
        return "Zusätzliche Arbeitsregeln (Skills). Du hast keine Werkzeuge, kein Terminal und keine Unteragenten: " +
            "wende die Grundsätze auf den Code an, den du ausgibst, und ignoriere Hinweise auf Werkzeuge, Tests oder " +
            "Dateien, die du nicht hast.\n\n" + sb.toString().take(limit) + "\n"
    }

    /** Mein eigener Skill, zugeschnitten auf die Technik dieser App. */
    const val OWN = """1. Vollständigkeit: Jede Datei komplett bis zur letzten Zeile. Keine Platzhalter, keine leeren Funktionen, kein TODO. Jede Anforderung des Moduls muss im Code nachweisbar umgesetzt sein.
2. Namen: Verwende nur Namen aus Schnittstellen-Vertrag und Symbolindex. Neue Namen nur, wenn du sie in dieser Datei selbst definierst. Schreibe alle Importe, Pfade und Verweise exakt.
3. Einfach und klein: Eine Aufgabe pro Datei, höchstens etwa 200 Zeilen, kleine Funktionen. Keine Bibliotheken außer den erlaubten. Kein unnötiger Aufbau.
4. Fehlerfälle: Netzwerk, leere Daten, null und Ladezustände behandeln. Fehler sichtbar anzeigen, nie verschlucken.
5. Kotlin und Compose: Alle Importe schreiben. Zustand mit remember oder ViewModel, kein Blockieren des Hauptthreads (Coroutines für Netzwerk und Dateien). LazyColumn mit stabilen Schlüsseln. TV: jedes bedienbare Element ist fokussierbar, Fokus sichtbar, Bedienung mit Richtungstasten und OK.
6. Java und Views: Jede ID in findViewById muss im Layout stehen. Activities im Manifest, Layouts vollständig.
7. Web: Auf DOM-Elemente erst nach DOMContentLoaded zugreifen. IDs und Klassen exakt wie im Vertrag. fetch und JSON in try/catch. localStorage geschützt verwenden. Bedienbar auf Handy, Tablet und TV (Fokus mit Tab und Pfeiltasten, sichtbarer Fokusrahmen).
8. Vor der Ausgabe gedanklich kompilieren: Klammern, Importe, Typen, Namen und Aufrufe prüfen."""
}
