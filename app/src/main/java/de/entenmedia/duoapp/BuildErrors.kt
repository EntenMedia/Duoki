package de.entenmedia.duoapp

/** Holt die echten Fehlerzeilen aus einem langen Build-Log (statt nur dessen Ende). */
object BuildErrors {
    private val stamp = Regex("""^\d{4}-\d{2}-\d{2}T[\d:.]+Z\s?""")
    private val ansi = Regex("""\u001B\[[0-9;]*m""")
    private val hit = Regex(
        """^e: |\be: file|\berror\b[:\] ]|what went wrong|npm err!|failure:|execution failed|could not (resolve|find|get)|unresolved reference|aapt|cannot find symbol|\[fatal""",
        RegexOption.IGNORE_CASE
    )
    private val skip = Regex("""^\s*at (org\.|java\.|kotlin\.|com\.|jdk\.)|\.\.\. \d+ more|^\s*$""")
    private val fileRx = Regex("""[\w.-]+\.(?:kt|java|xml|kts|gradle|js|jsx|ts|tsx|json|html|css|yml|yaml)""")

    fun extract(raw: String): List<String> {
        val lines = raw.lines().map { ansi.replace(stamp.replace(it, ""), "").trimEnd() }
        val out = LinkedHashSet<String>()
        var i = 0
        while (i < lines.size) {
            val l = lines[i]
            if (!skip.containsMatchIn(l) && hit.containsMatchIn(l)) {
                out.add(l.trim().take(400))
                if (l.contains("what went wrong", ignoreCase = true)) {
                    for (k in 1..4) {
                        if (i + k < lines.size && lines[i + k].isNotBlank()) out.add(lines[i + k].trim().take(400))
                    }
                }
            }
            i++
            if (out.size >= 60) break
        }
        return out.toList()
    }

    fun fileNames(lines: List<String>): Set<String> {
        val out = HashSet<String>()
        for (l in lines) {
            for (m in fileRx.findAll(l)) out.add(m.value.substringAfterLast('/'))
        }
        return out
    }
}
