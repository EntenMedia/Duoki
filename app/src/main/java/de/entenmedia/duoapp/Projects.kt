package de.entenmedia.duoapp

import android.content.Context
import org.json.JSONObject
import java.io.File

class PFile(val path: String, var content: String)

fun cleanPath(p: String): String? {
    val x = p.trim().replace('\\', '/').trimStart('/')
    if (x.isBlank() || x.split('/').any { it == ".." || it.isBlank() }) return null
    return x
}

class ProjectStore(ctx: Context) {
    private val root = File(ctx.filesDir, "projects").apply { mkdirs() }

    private fun dir(n: String) = File(root, n)

    fun path(n: String): File = dir(n)
    private fun metaFile(n: String) = File(root, "$n.meta.json")

    fun list(): List<String> =
        root.listFiles()?.filter { it.isDirectory }?.map { it.name }?.sorted() ?: emptyList()

    fun create(name: String, prompt: String) {
        dir(name).mkdirs()
        saveMeta(name, JSONObject().put("prompt", prompt))
    }

    fun meta(name: String): JSONObject =
        try { JSONObject(metaFile(name).readText()) } catch (e: Exception) { JSONObject() }

    fun saveMeta(name: String, m: JSONObject) = metaFile(name).writeText(m.toString())

    fun readAll(name: String): List<PFile> {
        val d = dir(name)
        return d.walkTopDown().filter { it.isFile && it.length() < 500_000 }
            .map { PFile(it.relativeTo(d).path.replace('\\', '/'), it.readText()) }
            .sortedBy { it.path }.toList()
    }

    fun writeAll(name: String, files: List<PFile>, replace: Boolean) {
        val d = dir(name)
        if (replace) d.deleteRecursively()
        d.mkdirs()
        val base = d.canonicalPath
        for (f in files) {
            val p = cleanPath(f.path) ?: continue
            val target = File(d, p)
            if (!target.canonicalPath.startsWith(base)) continue
            target.parentFile?.mkdirs()
            target.writeText(f.content)
        }
    }

    fun delete(name: String) {
        dir(name).deleteRecursively()
        metaFile(name).delete()
    }
}
