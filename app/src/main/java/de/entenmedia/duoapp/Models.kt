package de.entenmedia.duoapp

/** key: Suchwort für die ID im NVIDIA-Katalog; guess: bekannte ID, falls der Katalog noch nicht geladen ist. */
class Preset(val title: String, val key: String, val guess: String)

/** Reihenfolge nach Coding-Stärke laut Herstellerangaben (NVIDIA-eigene Modelle zuerst, dann Fremdmodelle). */
val PRESETS = listOf(
    Preset("Nemotron 3.5 Super", "nemotron-3.5-super", "nvidia/nemotron-3.5-super-vl-120b-a12b"),
    Preset("Nemotron 3 Ultra", "nemotron-3-ultra", "nvidia/nemotron-3-ultra-550b-a55b"),
    Preset("Nemotron 3 Super", "nemotron-3-super", "nvidia/nemotron-3-super-120b-a12b"),
    Preset("MiniMax M3", "minimax-m3", "minimaxai/minimax-m3"),
    Preset("Kimi K2.6", "kimi-k2.6", "moonshotai/kimi-k2.6"),
    Preset("Qwen3.5 397B", "qwen3.5-397b", "qwen/qwen3.5-397b-a17b")
)

object Catalog {
    /** Alle Modell-IDs, die NVIDIA für deinen Schlüssel gerade anbietet (aus der Statusprüfung). */
    @Volatile var nvIds: List<String> = emptyList()
    @Volatile var sticky: String? = null
    @Volatile var stickyAt: Long = 0L
    /** true, wenn der NVIDIA-Zugang Zusatzparameter (Denkphase) ablehnt */
    @Volatile var noExtras: Boolean = false
    /** Bis zu diesem Zeitpunkt bleibt die Denkphase aus (nach einer Zeitüberschreitung). */
    @Volatile var thinkOffUntil: Long = 0L

    fun resolve(p: Preset): String? {
        val ids = nvIds
        if (ids.isEmpty()) return p.guess
        return ids.filter { it.contains(p.key, ignoreCase = true) }.minByOrNull { it.length }
    }

    /** Gewähltes Modell zuerst, danach (falls Automatik an) die Alternativen, die es im Katalog wirklich gibt. */
    fun chain(s: Prefs): List<String> {
        val out = mutableListOf(s.nvidiaModel)
        if (s.nvAuto) {
            for (p in PRESETS) {
                if (!s.nvAllowOthers && !p.key.startsWith("nemotron")) continue
                val id = resolve(p)
                if (id != null && id !in out) out.add(id)
            }
        }
        return out
    }

    /** Aktuell benutztes Modell; nach einem Ausfall 20 Minuten das Ausweichmodell, dann wieder das gewählte. */
    fun active(s: Prefs): String {
        val st = sticky
        return if (st != null && System.currentTimeMillis() - stickyAt < 20 * 60_000L) st else s.nvidiaModel
    }
}
