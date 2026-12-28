package de.entenmedia.duoapp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Fortschrittsanzeige für die Seite „Fortschritt“. */
object Progress {
    var active by mutableStateOf(false)
    var title by mutableStateOf("")
    var phase by mutableStateOf("")
    var detail by mutableStateOf("")
    var modulesTotal by mutableIntStateOf(0)
    var modulesDone by mutableIntStateOf(0)
    var filesTotal by mutableIntStateOf(0)
    var filesDone by mutableIntStateOf(0)
    var startedAt by mutableLongStateOf(0L)
    var startFraction by mutableStateOf(0f)
    var reqTotal by mutableIntStateOf(0)
    var reqDone by mutableIntStateOf(0)
    val openItems = mutableStateListOf<String>()
    val buildErrors = mutableStateListOf<String>()

    fun begin(t: String) {
        active = true
        title = t
        phase = ""
        detail = ""
        modulesTotal = 0
        modulesDone = 0
        filesTotal = 0
        filesDone = 0
        startedAt = System.currentTimeMillis()
        startFraction = 0f
        reqTotal = 0
        reqDone = 0
        Stats.reset()
        openItems.clear()
        buildErrors.clear()
    }

    /** Beim Start (oder Fortsetzen) der Modul-Arbeit. */
    fun startRun(total: Int, done: Int) {
        modulesTotal = total
        modulesDone = done
        filesTotal = 0
        filesDone = 0
        startedAt = System.currentTimeMillis()
        startFraction = if (total > 0) done.toFloat() / total else 0f
    }

    /** Aktueller Schritt (Dateien des laufenden Moduls), 0..1 */
    fun stepFraction(): Float = if (filesTotal > 0) filesDone.toFloat() / filesTotal else 0f

    /** Gesamtfortschritt 0..1; das Schreiben der Dateien zählt etwa 85 % eines Moduls, der Rest ist die Prüfung. */
    fun fraction(): Float {
        if (modulesTotal == 0) return 0f
        val f = stepFraction() * 0.85f
        return ((modulesDone + f) / modulesTotal).coerceIn(0f, 1f)
    }

    /** Grobe Restzeit in Sekunden nach bisherigem Tempo, oder null, solange es zu früh für eine Schätzung ist. */
    fun etaSeconds(now: Long): Long? {
        val frac = fraction()
        val gained = frac - startFraction
        val elapsed = (now - startedAt) / 1000
        if (modulesTotal == 0 || gained < 0.02f || elapsed < 20) return null
        return ((1f - frac) / gained * elapsed).toLong()
    }
}
