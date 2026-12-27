package de.entenmedia.duoapp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream

data class DeviceCode(val deviceCode: String, val userCode: String, val uri: String, val interval: Int, val expires: Int)
data class PushResult(val sha: String?, val pushed: JSONObject)

class GitHub(private val s: Prefs) {

    private suspend fun <T> io(b: () -> T): T = withContext(Dispatchers.IO) { b() }

    private fun raw(method: String, path: String, body: JSONObject? = null): Pair<Int, String> {
        val b = Request.Builder()
            .url("https://api.github.com$path")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
        if (s.ghToken.isNotBlank()) b.header("Authorization", "Bearer ${s.ghToken}")
        val rb = (body?.toString() ?: "{}").toRequestBody(Http.JSON)
        when (method) {
            "GET" -> b.get()
            "POST" -> b.post(rb)
            "PATCH" -> b.patch(rb)
            else -> throw IllegalArgumentException(method)
        }
        return Http.call(b.build())
    }

    private fun api(method: String, path: String, body: JSONObject? = null): JSONObject {
        val (code, text) = raw(method, path, body)
        if (code !in 200..299) throw IOException("GitHub $code: ${text.take(300)}")
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    // ---------- Anmeldung (Device Flow) ----------

    suspend fun startDevice(): DeviceCode = io {
        val body = FormBody.Builder().add("client_id", s.ghClientId).add("scope", "repo workflow").build()
        val req = Request.Builder().url("https://github.com/login/device/code")
            .header("Accept", "application/json").post(body).build()
        val (c, t) = Http.call(req)
        if (c != 200) throw IOException("GitHub $c: ${t.take(200)}")
        val j = JSONObject(t)
        if (j.has("error")) throw IOException(j.optString("error_description", j.getString("error")))
        DeviceCode(
            j.getString("device_code"), j.getString("user_code"), j.getString("verification_uri"),
            j.optInt("interval", 5), j.optInt("expires_in", 900)
        )
    }

    suspend fun pollDevice(d: DeviceCode): String = withContext(Dispatchers.IO) {
        var wait = d.interval
        val end = System.currentTimeMillis() + d.expires * 1000L
        while (System.currentTimeMillis() < end) {
            delay(wait * 1000L)
            val body = FormBody.Builder()
                .add("client_id", s.ghClientId)
                .add("device_code", d.deviceCode)
                .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code").build()
            val req = Request.Builder().url("https://github.com/login/oauth/access_token")
                .header("Accept", "application/json").post(body).build()
            val (_, t) = Http.call(req)
            val j = JSONObject(t)
            when {
                j.has("access_token") -> return@withContext j.getString("access_token")
                j.optString("error") == "authorization_pending" -> {}
                j.optString("error") == "slow_down" -> wait += 5
                else -> throw IOException("GitHub-Anmeldung: ${j.optString("error_description", j.optString("error"))}")
            }
        }
        throw IOException("Anmeldung abgelaufen – bitte erneut starten")
    }

    suspend fun me(): String = io { api("GET", "/user").getString("login") }

    // ---------- Repository ----------

    suspend fun createRepo(name: String, isPublic: Boolean): String = io {
        val body = JSONObject().put("name", name).put("private", !isPublic)
            .put("auto_init", true).put("description", "Erstellt mit DuoApp")
        val (code, text) = raw("POST", "/user/repos", body)
        if (code in 200..299) return@io JSONObject(text).getString("full_name")
        if (code == 422) { // existiert evtl. schon
            val me = api("GET", "/user").getString("login")
            api("GET", "/repos/$me/$name")
            return@io "$me/$name"
        }
        throw IOException("GitHub $code: ${text.take(300)}")
    }

    /** Lädt nur Neues/Geändertes/Gelöschtes in EINEM Commit hoch (5 API-Aufrufe, egal wie viele Dateien). */
    suspend fun push(full: String, files: List<PFile>, pushed: JSONObject, log: (String) -> Unit): PushResult = io {
        val newPushed = JSONObject()
        val entries = JSONArray()
        val added = mutableListOf<String>()
        val changed = mutableListOf<String>()
        for (f in files) {
            val h = "${f.content.hashCode()}:${f.content.length}"
            newPushed.put(f.path, h)
            val old = pushed.optString(f.path, "")
            if (old != h) {
                entries.put(
                    JSONObject().put("path", f.path).put("mode", "100644").put("type", "blob")
                        .put("content", f.content.ifEmpty { "\n" })
                )
                if (old.isEmpty()) added += f.path else changed += f.path
            }
        }
        val removed = pushed.keys().asSequence().filter { !newPushed.has(it) }.toList()
        for (p in removed) {
            entries.put(JSONObject().put("path", p).put("mode", "100644").put("type", "blob").put("sha", JSONObject.NULL))
        }
        if (entries.length() == 0) {
            log("GitHub: nichts Neues zum Hochladen.")
            return@io PushResult(null, pushed)
        }
        val branch = api("GET", "/repos/$full").getString("default_branch")
        val head = api("GET", "/repos/$full/git/ref/heads/$branch").getJSONObject("object").getString("sha")
        val baseTree = api("GET", "/repos/$full/git/commits/$head").getJSONObject("tree").getString("sha")
        val tree = api("POST", "/repos/$full/git/trees", JSONObject().put("base_tree", baseTree).put("tree", entries))
        val msg = buildString {
            append("DuoApp: ${added.size} neu, ${changed.size} geändert, ${removed.size} gelöscht\n\n")
            added.forEach { append("+ $it\n") }
            changed.forEach { append("~ $it\n") }
            removed.forEach { append("- $it\n") }
        }
        val commit = api(
            "POST", "/repos/$full/git/commits",
            JSONObject().put("message", msg).put("tree", tree.getString("sha")).put("parents", JSONArray().put(head))
        )
        val sha = commit.getString("sha")
        api("PATCH", "/repos/$full/git/refs/heads/$branch", JSONObject().put("sha", sha))
        log("GitHub: 1 Commit mit ${entries.length()} Datei-Änderungen hochgeladen.")
        PushResult(sha, newPushed)
    }

    // ---------- Skills ----------

    /** Pfade aller SKILL.md-Dateien eines öffentlichen Repositories (owner/repo). */
    suspend fun findSkills(ownerRepo: String): List<String> = io {
        val branch = api("GET", "/repos/$ownerRepo").getString("default_branch")
        val tree = api("GET", "/repos/$ownerRepo/git/trees/$branch?recursive=1").getJSONArray("tree")
        val out = mutableListOf<String>()
        for (i in 0 until tree.length()) {
            val p = tree.getJSONObject(i).optString("path")
            if (p.endsWith("SKILL.md", ignoreCase = true)) out.add(p)
        }
        out
    }

    suspend fun fetchText(ownerRepo: String, path: String): String = io {
        val b = Request.Builder().url("https://api.github.com/repos/$ownerRepo/contents/$path")
            .header("Accept", "application/vnd.github.raw+json")
        if (s.ghToken.isNotBlank()) b.header("Authorization", "Bearer ${s.ghToken}")
        val (code, text) = Http.call(b.get().build())
        if (code !in 200..299) throw IOException("GitHub $code: ${text.take(200)}")
        text
    }

    suspend fun repoLicense(ownerRepo: String): String = io {
        val j = api("GET", "/repos/$ownerRepo")
        val lic = j.optJSONObject("license")
        lic?.optString("spdx_id")?.takeIf { it.isNotBlank() && it != "NOASSERTION" } ?: "keine Lizenz angegeben"
    }

    // ---------- Bestehende Projekte ----------

    suspend fun listRepos(): List<String> = io {
        val out = mutableListOf<String>()
        for (page in 1..3) {
            val (code, text) = raw("GET", "/user/repos?per_page=100&sort=updated&page=$page")
            if (code !in 200..299) throw IOException("GitHub $code: ${text.take(300)}")
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) out.add(arr.getJSONObject(i).getString("full_name"))
            if (arr.length() < 100) break
        }
        out
    }

    private fun isBinary(b: ByteArray): Boolean {
        val n = minOf(b.size, 2000)
        for (i in 0 until n) if (b[i].toInt() == 0) return true
        return false
    }

    /** Lädt alle Textdateien (bis 500 KB) des Standard-Zweigs als ZIP in einem Aufruf. */
    suspend fun downloadRepo(full: String): List<PFile> = io {
        val branch = api("GET", "/repos/$full").getString("default_branch")
        val req = Request.Builder().url("https://api.github.com/repos/$full/zipball/$branch")
            .header("Authorization", "Bearer ${s.ghToken}")
            .header("Accept", "application/vnd.github+json").get().build()
        val out = mutableListOf<PFile>()
        Http.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Download ${r.code}")
            ZipInputStream(r.body!!.byteStream()).use { z ->
                var e = z.nextEntry
                while (e != null) {
                    if (!e.isDirectory) {
                        val name = e.name.substringAfter('/')
                        val bytes = z.readBytes()
                        if (cleanPath(name) != null && bytes.size < 500_000 && !isBinary(bytes)) {
                            out.add(PFile(name, String(bytes, Charsets.UTF_8)))
                        }
                    }
                    e = z.nextEntry
                }
            }
        }
        out
    }

    // ---------- Build / APK ----------

    suspend fun waitForRun(full: String, sha: String, status: (String) -> Unit): JSONObject {
        var dispatched = false
        var lastStatus = ""
        for (i in 0 until 180) {
            val runs = io { api("GET", "/repos/$full/actions/runs?head_sha=$sha&per_page=5").getJSONArray("workflow_runs") }
            if (runs.length() == 0) {
                if (i == 8 && !dispatched) {
                    dispatched = true
                    try {
                        io {
                            val branch = api("GET", "/repos/$full").getString("default_branch")
                            api("POST", "/repos/$full/actions/workflows/build.yml/dispatches", JSONObject().put("ref", branch))
                        }
                    } catch (e: Exception) { /* Workflow startet evtl. selbst */ }
                }
            } else {
                val r = runs.getJSONObject(0)
                val st = r.optString("status")
                if (st == "completed") return r
                if (st != lastStatus) {
                    lastStatus = st
                    status("GitHub-Build: $st")
                }
            }
            delay(10_000)
        }
        throw IOException("Zeitüberschreitung beim GitHub-Build")
    }

    suspend fun failedLog(full: String, runId: Long): String = io {
        val jobs = api("GET", "/repos/$full/actions/runs/$runId/jobs").getJSONArray("jobs")
        for (i in 0 until jobs.length()) {
            val j = jobs.getJSONObject(i)
            if (j.optString("conclusion") == "failure") {
                val req = Request.Builder().url("https://api.github.com/repos/$full/actions/jobs/${j.getLong("id")}/logs")
                    .header("Authorization", "Bearer ${s.ghToken}")
                    .header("Accept", "application/vnd.github+json").get().build()
                val (_, t) = Http.call(req)
                return@io t.takeLast(12000)
            }
        }
        "Kein fehlgeschlagener Job gefunden."
    }

    /** Das ganze Log des fehlgeschlagenen Jobs (die Fehlerzeilen stehen oft weit oberhalb des Endes). */
    suspend fun fullFailedLog(full: String, runId: Long): String = io {
        val jobs = api("GET", "/repos/$full/actions/runs/$runId/jobs").getJSONArray("jobs")
        for (i in 0 until jobs.length()) {
            val j = jobs.getJSONObject(i)
            if (j.optString("conclusion") == "failure") {
                val req = Request.Builder().url("https://api.github.com/repos/$full/actions/jobs/${j.getLong("id")}/logs")
                    .header("Authorization", "Bearer ${s.ghToken}")
                    .header("Accept", "application/vnd.github+json").get().build()
                val (_, t) = Http.call(req)
                return@io t.takeLast(800_000)
            }
        }
        "Kein fehlgeschlagener Job gefunden."
    }

    suspend fun downloadApk(full: String, runId: Long, out: File): File = io {
        val arts = api("GET", "/repos/$full/actions/runs/$runId/artifacts").getJSONArray("artifacts")
        if (arts.length() == 0) throw IOException("Kein Build-Artefakt gefunden")
        val url = arts.getJSONObject(0).getString("archive_download_url")
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${s.ghToken}").get().build()
        out.parentFile?.mkdirs()
        Http.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Download ${r.code}")
            ZipInputStream(r.body!!.byteStream()).use { z ->
                var e = z.nextEntry
                while (e != null) {
                    if (e.name.endsWith(".apk")) {
                        out.outputStream().use { o -> z.copyTo(o) }
                        return@io out
                    }
                    e = z.nextEntry
                }
            }
        }
        throw IOException("Keine APK im Artefakt")
    }
}
