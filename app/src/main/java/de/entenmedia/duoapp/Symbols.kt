package de.entenmedia.duoapp

/** Kompakter Index aller Namen im Projekt, damit Prüfer und Schreiber Querverweise abgleichen können. */
object Symbols {
    private val ktDecl = Regex("""\b(?:data\s+class|sealed\s+class|enum\s+class|class|object|interface|typealias)\s+([A-Z][A-Za-z0-9_]*)""")
    private val ktFun = Regex("""\bfun\s+(?:<[^>]+>\s*)?(?:[A-Za-z0-9_.]+\.)?([a-zA-Z_][A-Za-z0-9_]*)\s*\(""")
    private val jsDecl = Regex("""\b(?:function\s+([A-Za-z_][\w]*)|class\s+([A-Za-z_][\w]*)|(?:const|let|var)\s+([A-Za-z_][\w]*)\s*=)""")
    private val htmlId = Regex("""\bid\s*=\s*["']([^"']+)["']""")
    private val cssClass = Regex("""\.([A-Za-z_][\w-]*)\s*[{,:\s]""")

    fun build(files: List<PFile>, limit: Int = 12_000): String {
        val sb = StringBuilder()
        for (f in files) {
            val ext = f.path.substringAfterLast('.', "").lowercase()
            val names = LinkedHashSet<String>()
            when (ext) {
                "kt", "java" -> {
                    for (m in ktDecl.findAll(f.content)) names.add(m.groupValues[1])
                    for (m in ktFun.findAll(f.content)) names.add(m.groupValues[1] + "()")
                }
                "js", "jsx", "mjs", "ts", "tsx" -> {
                    for (m in jsDecl.findAll(f.content)) {
                        val n = m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } }
                        if (n.isNotEmpty()) names.add(n)
                    }
                }
                "html", "htm" -> for (m in htmlId.findAll(f.content)) names.add("#" + m.groupValues[1])
                "css" -> for (m in cssClass.findAll(f.content)) names.add("." + m.groupValues[1])
            }
            if (names.isEmpty()) continue
            sb.append(f.path).append(": ").append(names.take(40).joinToString(", ")).append('\n')
            if (sb.length > limit) break
        }
        return sb.toString().take(limit)
    }
}
