package de.entenmedia.duoapp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue

/** Messwerte, damit man nicht raten muss, wo Zeit und Qualität verloren gehen. */
object Stats {
    var nvCalls by mutableIntStateOf(0)
    var nvMs by mutableLongStateOf(0L)
    var nvCut by mutableIntStateOf(0)
    var nvTimeouts by mutableIntStateOf(0)
    var nvErrors by mutableIntStateOf(0)
    var rewrites by mutableIntStateOf(0)
    var gmCalls by mutableIntStateOf(0)
    var gmMs by mutableLongStateOf(0L)

    fun reset() {
        nvCalls = 0
        nvMs = 0L
        nvCut = 0
        nvTimeouts = 0
        nvErrors = 0
        rewrites = 0
        gmCalls = 0
        gmMs = 0L
    }

    fun lines(): List<String> {
        val out = mutableListOf<String>()
        if (nvCalls > 0) {
            out.add("Nemotron: $nvCalls Aufträge, im Schnitt ${nvMs / nvCalls / 1000} s, $nvCut abgeschnitten, $nvTimeouts Zeitüberschreitungen, $nvErrors Fehler")
        }
        if (rewrites > 0) out.add("Neu geschrieben wegen Qualitätskontrolle oder Korrektur: $rewrites")
        if (gmCalls > 0) out.add("Gemini: $gmCalls Anfragen, im Schnitt ${gmMs / gmCalls / 1000} s")
        return out
    }
}
