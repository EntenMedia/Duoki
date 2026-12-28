package de.entenmedia.duoapp

import org.json.JSONArray
import org.json.JSONObject

/** Prüft ohne KI, ob alle Verweise auf vorhandene, nicht leere Dateien zeigen. Liefert Probleme im Format der Prüfung. */
object Refs {
    private val htmlSrc = Regex("""<(?:script|img|source|audio|video)\b[^>]*?\ssrc\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val htmlHref = Regex("""<link\b[^>]*?\shref\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val jsImport = Regex("""(?:import\s[^'"]*?from\s*|import\s*|require\()\s*["'](\.{1,2}/[^"']+)["']""")
    private val manifestClass = Regex("""<(?:activity|service|receiver|provider)\b[^>]*?android:name\s*=\s*\x22([^\x22]+)\x22""")
    private val resRefXml = Regex("""@(layout|drawable|xml|mipmap|menu|anim|string|color|dimen)/([A-Za-z0-9_.]+)""")
    private val resRefCode = Regex("""\bR\.(layout|drawable|xml|mipmap|menu|anim|string|color|dimen)\.([A-Za-z0-9_]+)""")
    private val valueDecl = Regex("""<(string|color|dimen)\b[^>]*?\bname\s*=\s*["']([^"']+)["']""")
    private val binExt = setOf("png", "jpg", "jpeg", "gif", "webp", "ico", "mp3", "mp4", "ogg", "wav", "woff", "woff2", "ttf", "otf", "svgz")
    private val libPrefixes = listOf("material_", "abc_", "mtrl_", "m3_", "androidx_", "design_")

    private fun resolve(fromPath: String, rel: String): String {
        val parts = ArrayList<String>()
        val dir = fromPath.substringBeforeLast('/', "")
        if (dir.isNotEmpty() && !rel.startsWith("/")) parts.addAll(dir.split('/'))
        for (seg in rel.trimStart('/').split('/')) {
            if (seg.isEmpty() || seg == ".") continue
            if (seg == "..") {
                if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
            } else {
                parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }

    fun check(files: List<PFile>, pkg: String = ""): JSONArray {
        val out = JSONArray()
        val seen = HashSet<String>()
        val byPath = HashMap<String, PFile>()
        for (f in files) byPath[f.path] = f

        fun ok(path: String): Boolean = byPath[path]?.content?.isNotBlank() == true
        fun add(path: String, problem: String, fix: String) {
            if (cleanPath(path) != null && seen.add(path)) {
                out.put(JSONObject().put("pfad", path).put("problem", problem).put("loesung", fix))
            }
        }

        val manifest = files.firstOrNull { it.path.endsWith("AndroidManifest.xml") && !it.path.startsWith("android/") }
        val resRoot = manifest?.path?.substringBeforeLast('/', "") ?: "app/src/main"

        // Web: eingebundene Skripte, Stile, Bilder und Importe
        for (f in files) {
            val ext = f.path.substringAfterLast('.', "").lowercase()
            if (ext == "html" || ext == "htm") {
                for (rx in listOf(htmlSrc, htmlHref)) {
                    for (m in rx.findAll(f.content)) {
                        val raw = m.groupValues[1].trim()
                        if (raw.isEmpty() || raw.startsWith("http") || raw.startsWith("//") || raw.startsWith("data:") ||
                            raw.startsWith("#") || raw.startsWith("mailto:") || raw.startsWith("javascript:") ||
                            raw.startsWith("{") || raw.contains("{{")
                        ) continue
                        val target = resolve(f.path, raw.substringBefore('#').substringBefore('?'))
                        if (target.isEmpty() || target.substringAfterLast('.', "").lowercase() in binExt) continue
                        if (!ok(target)) {
                            add(target, "Die Datei fehlt oder ist leer, wird aber von ${f.path} eingebunden", "Die Datei $target vollständig und funktionsfähig schreiben")
                        }
                    }
                }
            }
            if (ext in setOf("js", "jsx", "mjs", "ts", "tsx")) {
                for (m in jsImport.findAll(f.content)) {
                    val base = resolve(f.path, m.groupValues[1])
                    if (base.isEmpty() || base.substringAfterLast('.', "").lowercase() in binExt) continue
                    val cands = if (base.substringAfterLast('/').contains('.')) {
                        listOf(base)
                    } else {
                        listOf("$base.js", "$base.mjs", "$base.ts", "$base.jsx", "$base.tsx", "$base/index.js")
                    }
                    if (cands.none { ok(it) }) {
                        add(cands[0], "Die Datei fehlt oder ist leer, wird aber von ${f.path} importiert", "Die Datei ${cands[0]} vollständig schreiben")
                    }
                }
            }
        }

        // Android: Klassen im Manifest
        if (manifest != null) {
            val srcFile = files.firstOrNull {
                (it.path.endsWith(".kt") || it.path.endsWith(".java")) && it.path.contains("/java/")
            }
            val srcDir = srcFile?.path?.substringBeforeLast('/')
            val srcExt = if (srcFile?.path?.endsWith(".java") == true) "java" else "kt"
            for (m in manifestClass.findAll(manifest.content)) {
                val name = m.groupValues[1]
                if (name.startsWith("android.") || name.startsWith("androidx.") || name.startsWith("com.google.")) continue
                val simple = name.substringAfterLast('.')
                val decl = Regex("""\b(class|object)\s+$simple\b""")
                val found = files.any { (it.path.endsWith(".kt") || it.path.endsWith(".java")) && decl.containsMatchIn(it.content) }
                if (!found && srcDir != null) {
                    add("$srcDir/$simple.$srcExt", "Die Klasse $simple steht im Manifest, ist aber nirgends definiert", "Die Klasse $simple vollständig schreiben")
                }
            }
        }

        // Android: Ressourcen
        val resFiles = files.filter { it.path.contains("/res/") && it.content.isNotBlank() }
        fun hasRes(type: String, name: String): Boolean = resFiles.any {
            val after = it.path.substringAfter("/res/")
            after.substringBefore('/').startsWith(type) && after.substringAfterLast('/').substringBeforeLast('.') == name
        }
        val declared = HashSet<String>()
        for (f in files) {
            if (f.path.contains("/res/values")) {
                for (m in valueDecl.findAll(f.content)) declared.add(m.groupValues[1] + ":" + m.groupValues[2].replace('.', '_'))
            }
        }
        for (f in files) {
            val ext = f.path.substringAfterLast('.', "").lowercase()
            val refs: List<Pair<String, String>> = when (ext) {
                "xml" -> resRefXml.findAll(f.content).map { it.groupValues[1] to it.groupValues[2] }.toList()
                "kt", "java" -> resRefCode.findAll(f.content).map { it.groupValues[1] to it.groupValues[2] }.toList()
                else -> emptyList()
            }
            for ((type, name) in refs) {
                if (libPrefixes.any { name.startsWith(it) }) continue
                val isValue = type == "string" || type == "color" || type == "dimen"
                val present = if (isValue) {
                    declared.contains(type + ":" + name.replace('.', '_')) || (type == "color" && hasRes("color", name))
                } else {
                    hasRes(type, name)
                }
                if (present) continue
                if (isValue) {
                    val target = files.firstOrNull { it.path.contains("/res/values/") && it.path.endsWith("${type}s.xml") }?.path
                        ?: "$resRoot/res/values/${type}s.xml"
                    add(target, "Die Ressource @$type/$name wird in ${f.path} verwendet, ist aber nicht definiert",
                        "Den Eintrag „$name“ in die Datei aufnehmen und die ganze Datei ausgeben")
                } else {
                    val dir = if (type == "mipmap") "mipmap-anydpi-v26" else type
                    add("$resRoot/res/$dir/$name.xml", "Die Ressource @$type/$name wird in ${f.path} verwendet, existiert aber nicht",
                        "Die Ressource als gültiges XML anlegen (bei Symbolen ein Vektor-Drawable, bei Launcher-Symbolen ein adaptive-icon)")
                }
            }
        }

        // Capacitor
        val cap = byPath["capacitor.config.json"]
        if (cap != null) {
            val web = try { JSONObject(cap.content).optString("webDir", "www") } catch (e: Exception) { "www" }
            if (!ok("$web/index.html")) add("$web/index.html", "Die Startseite der App fehlt oder ist leer", "Die index.html vollständig schreiben")
            if (!ok("package.json")) add("package.json", "package.json fehlt für Capacitor", "package.json mit @capacitor/core, @capacitor/android und @capacitor/cli (^6.2.0) schreiben")
        }

        // Eigene Importe (Kotlin/Java): jede importierte eigene Klasse oder Funktion muss irgendwo definiert sein
        if (pkg.isNotEmpty()) {
            val importRx = Regex("^import\\s+" + Regex.escape(pkg) + "\\.([A-Za-z0-9_.]+)", RegexOption.MULTILINE)
            for (f in files) {
                if (!(f.path.endsWith(".kt") || f.path.endsWith(".java"))) continue
                for (m in importRx.findAll(f.content)) {
                    val full = m.groupValues[1]
                    val name = full.substringAfterLast('.')
                    if (name.isEmpty() || !name[0].isUpperCase()) continue
                    val decl = Regex("\\b(?:class|object|interface|typealias|fun)\\s+" + Regex.escape(name) + "\\b")
                    val found = files.any { (it.path.endsWith(".kt") || it.path.endsWith(".java")) && decl.containsMatchIn(it.content) }
                    if (!found) {
                        val sub = full.substringBeforeLast('.', "").replace('.', '/')
                        val dir = pkg.replace('.', '/') + (if (sub.isNotEmpty()) "/$sub" else "")
                        val ext = if (f.path.endsWith(".java")) "java" else "kt"
                        add("app/src/main/java/$dir/$name.$ext", "$name wird in ${f.path} importiert, ist aber nirgends definiert", "$name vollständig schreiben")
                    }
                }
            }
        }

        // Web: getElementById und onclick müssen zu vorhandenen Elementen und Funktionen passen
        val htmlFiles = files.filter { val e = it.path.substringAfterLast('.', "").lowercase(); e == "html" || e == "htm" }
        val jsFiles = files.filter { it.path.substringAfterLast('.', "").lowercase() in setOf("js", "mjs", "jsx") }
        if (htmlFiles.isNotEmpty() && jsFiles.isNotEmpty()) {
            val ids = HashSet<String>()
            val idRx = Regex("""\bid\s*=\s*["'`]([^"'`\s{]+)""")
            for (f in htmlFiles + jsFiles) {
                for (m in idRx.findAll(f.content)) ids.add(m.groupValues[1])
            }
            val getRx = Regex("""getElementById\(\s*["'`]([^"'`]+)["'`]\s*\)""")
            val missingIds = LinkedHashSet<String>()
            for (f in jsFiles) {
                for (m in getRx.findAll(f.content)) {
                    if (m.groupValues[1] !in ids) missingIds.add(m.groupValues[1])
                }
            }
            val htmlTarget = htmlFiles.minByOrNull { it.path.length }
            if (missingIds.isNotEmpty() && htmlTarget != null) {
                add(
                    htmlTarget.path,
                    "Das Skript benutzt Elemente mit diesen IDs, die im HTML nicht vorkommen: ${missingIds.take(10).joinToString()}",
                    "Die fehlenden Elemente mit genau diesen IDs in die Seite aufnehmen und die ganze Datei ausgeben"
                )
            }
            val clickRx = Regex("""\bon(?:click|change|input|submit|keydown|keyup)\s*=\s*["']\s*([A-Za-z_]\w*)\s*\(""")
            val jsText = jsFiles.joinToString("\n") { it.content }
            val skipFn = setOf("if", "return", "alert", "confirm", "event", "this", "window", "document")
            val missingFn = LinkedHashSet<String>()
            for (f in htmlFiles) {
                for (m in clickRx.findAll(f.content)) {
                    val fn = m.groupValues[1]
                    if (fn in skipFn) continue
                    val defRx = Regex("""(?:function\s+""" + fn + """\b|\b""" + fn + """\s*=|window\.""" + fn + """\b|\b""" + fn + """\s*:\s*(?:async\s*)?function)""")
                    if (!defRx.containsMatchIn(jsText) && !f.content.contains("function $fn")) missingFn.add(fn)
                }
            }
            val jsTarget = jsFiles.minByOrNull { it.path.length }
            if (missingFn.isNotEmpty() && jsTarget != null) {
                add(
                    jsTarget.path,
                    "Das HTML ruft diese Funktionen auf, die nirgends definiert sind: ${missingFn.take(10).joinToString()}",
                    "Die Funktionen ergänzen und als globale Funktionen bereitstellen; die ganze Datei ausgeben"
                )
            }
        }
        return out
    }
}
