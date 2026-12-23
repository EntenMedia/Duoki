package de.entenmedia.duoapp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** level: 0 unbekannt, 1 online, 2 Warnung (wartet), 3 Fehler */
data class Status(val level: Int, val text: String)

object Health {
    var gemini by mutableStateOf(Status(0, "prüfe …"))
    var nvidia by mutableStateOf(Status(0, "prüfe …"))
    var openrouter by mutableStateOf(Status(0, "prüfe …"))
}

fun statusForCode(code: Int): Status = when {
    code in 200..299 -> Status(1, "online")
    code == 429 -> Status(2, "Limit erreicht – wartet")
    code == 503 -> Status(2, "überlastet – wartet")
    code == 401 || code == 403 -> Status(3, "Schlüssel ungültig ($code)")
    code == 400 -> Status(3, "Anfrage abgelehnt (400)")
    code == 404 -> Status(3, "Modell nicht gefunden (404)")
    else -> Status(3, "Fehler $code")
}
