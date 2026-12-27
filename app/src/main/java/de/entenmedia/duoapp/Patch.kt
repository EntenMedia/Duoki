package de.entenmedia.duoapp

/** Gezielte Änderungen: Blöcke SEARCH/REPLACE statt die ganze Datei neu zu schreiben. */
object Patch {
    private val rx = Regex("""<<<<<<< SEARCH\n(.*?)\n=======\n(.*?)\n>>>>>>> REPLACE""", RegexOption.DOT_MATCHES_ALL)

    /** Wendet alle Blöcke an; null, wenn einer nicht eindeutig oder gar nicht in der Datei vorkommt. */
    fun apply(content: String, response: String): String? {
        val blocks = rx.findAll(response).toList()
        if (blocks.isEmpty()) return null
        var out = content
        for (b in blocks) {
            val old = b.groupValues[1]
            val new = b.groupValues[2]
            if (old.isBlank()) return null
            val idx = out.indexOf(old)
            if (idx < 0 || out.indexOf(old, idx + 1) >= 0) return null
            out = out.substring(0, idx) + new + out.substring(idx + old.length)
        }
        return out
    }
}
