package de.entenmedia.duoapp

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val settings = Prefs(app)
    private val store = ProjectStore(app)

    val log = mutableStateListOf<String>()

    var busy by mutableStateOf(false)
        private set
    var projects by mutableStateOf(store.list())
        private set
    var current by mutableStateOf<String?>(null)
        private set
    var files by mutableStateOf<List<PFile>>(emptyList())
        private set
    var info by mutableStateOf("")
        private set
    var prompt by mutableStateOf("")
        private set
    var deviceInfo by mutableStateOf("")
        private set
    var ghUser by mutableStateOf(settings.ghUser)
        private set
    var hasToken by mutableStateOf(settings.ghToken.isNotBlank())
        private set
    var status by mutableStateOf("")
        private set

    fun note(t: String) { status = t }

    fun addLog(t: String) {
        log.add(t)
        if (log.size > 600) repeat(100) { log.removeAt(0) }
    }

    fun clearLog() = log.clear()

    private fun run(title: String, block: suspend () -> Unit) {
        if (busy) {
            addLog("Es läuft bereits ein Vorgang – bitte warten.")
            return
        }
        busy = true
        addLog("▶ $title")
        status = "⏳ $title …"
        viewModelScope.launch {
            try {
                block()
                addLog("✔ Fertig: $title")
                if (status.startsWith("⏳")) status = "✔ $title"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                addLog("✖ Fehler: ${e.message ?: e.toString()}")
                status = "✖ ${e.message ?: e.toString()}"
            } finally {
                busy = false
            }
        }
    }

    private fun refreshInfo(m: JSONObject) {
        val stack = m.optJSONObject("plan")?.optString("stack").orEmpty().ifBlank { "noch nicht gewählt" }
        val repo = m.optString("repo").ifBlank { "noch keins" }
        info = "Stack: $stack · Repository: $repo"
    }

    private suspend fun reloadFiles(name: String) {
        files = withContext(Dispatchers.IO) { store.readAll(name) }
    }

    fun refreshSettings() {
        ghUser = settings.ghUser
        hasToken = settings.ghToken.isNotBlank()
    }

    // ---------- Projekte ----------

    fun createProject(rawName: String, text: String) {
        val name = rawName.trim().replace(Regex("[^A-Za-z0-9_-]"), "-").trim('-')
        if (name.isBlank() || text.isBlank()) return
        if (name in projects) {
            addLog("Ein Projekt mit diesem Namen gibt es schon.")
            return
        }
        store.create(name, text.trim())
        projects = store.list()
        open(name)
    }

    fun open(name: String) {
        current = name
        viewModelScope.launch {
            val m = withContext(Dispatchers.IO) { store.meta(name) }
            prompt = m.optString("prompt")
            refreshInfo(m)
            reloadFiles(name)
        }
    }

    fun close() {
        current = null
        files = emptyList()
    }

    fun updatePrompt(text: String) {
        val name = current ?: return
        prompt = text
        val m = store.meta(name)
        m.put("prompt", text)
        store.saveMeta(name, m)
    }

    fun deleteProject() {
        val name = current ?: return
        store.delete(name)
        projects = store.list()
        close()
    }

    fun saveFile(path: String, content: String) {
        val name = current ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.writeAll(name, listOf(PFile(path, content)), replace = false) }
            reloadFiles(name)
            addLog("Gespeichert: $path")
        }
    }

    // ---------- KI ----------

    fun buildWithAi() {
        val name = current ?: return
        run("KI baut „$name“") {
            val m = store.meta(name)
            val result = Agent(settings, { t -> addLog(t) }).generate(m.optString("prompt"))
            m.put("plan", result.plan)
            withContext(Dispatchers.IO) {
                store.writeAll(name, result.files, replace = true)
                store.saveMeta(name, m)
            }
            reloadFiles(name)
            refreshInfo(m)
            addLog("${result.files.size} Dateien erstellt. Nächster Schritt: „APK auf GitHub bauen“.")
        }
    }

    // ---------- GitHub ----------

    fun githubLogin() = run("GitHub-Anmeldung") {
    val gh = GitHub(settings)
    if (settings.ghToken.isBlank()) {
        if (settings.ghClientId.isBlank()) {
            throw IOException("Weder Token noch Client-ID gespeichert. Token einfügen und auf Speichern tippen.")
        }
        val dc = gh.startDevice()
        deviceInfo = "Code ${dc.userCode} auf ${dc.uri} eingeben"
        status = deviceInfo
        addLog(deviceInfo)
        getApplication<Application>().startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(dc.uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        settings.ghToken = gh.pollDevice(dc)
        deviceInfo = ""
    }
    settings.ghUser = gh.me()
    refreshSettings()
    addLog("Angemeldet als ${settings.ghUser}")
    status = "✔ Angemeldet als ${settings.ghUser}"
}

    private suspend fun pushNow(name: String): String? {
        if (settings.ghToken.isBlank()) throw IOException("Bitte zuerst in den Einstellungen bei GitHub anmelden.")
        val gh = GitHub(settings)
        val m = store.meta(name)
        var repo = m.optString("repo")
        if (repo.isBlank()) {
            repo = gh.createRepo(name, settings.repoPublic)
            m.put("repo", repo)
            store.saveMeta(name, m)
            addLog("Repository: https://github.com/$repo")
        }
        val localFiles = withContext(Dispatchers.IO) { store.readAll(name) }
        val res = gh.push(repo, localFiles, m.optJSONObject("pushed") ?: JSONObject(), { t -> addLog(t) })
        if (res.sha != null) {
            m.put("pushed", res.pushed)
            m.put("lastSha", res.sha)
        }
        store.saveMeta(name, m)
        refreshInfo(m)
        return res.sha
    }

    fun pushToGithub() {
        val name = current ?: return
        run("Auf GitHub hochladen") { pushNow(name) }
    }

    private fun apkFile(name: String) = File(File(getApplication<Application>().cacheDir, "apk"), "$name.apk")

    fun buildApk() {
        val name = current ?: return
        run("APK auf GitHub bauen") {
            var round = 0
            while (true) {
                round++
                val sha = pushNow(name) ?: store.meta(name).optString("lastSha")
                if (sha.isBlank()) throw IOException("Noch kein Commit vorhanden – erst „Mit KI bauen“.")
                val repo = store.meta(name).getString("repo")
                val gh = GitHub(settings)
                addLog("Warte auf den GitHub-Build (Runde $round) …")
                val result = gh.waitForRun(repo, sha, { t -> addLog(t) })
                if (result.optString("conclusion") == "success") {
                    val apk = gh.downloadApk(repo, result.getLong("id"), apkFile(name))
                    addLog("APK heruntergeladen (${apk.length() / 1024} KB).")
                    install(apk)
                    break
                }
                addLog("Build fehlgeschlagen.")
                if (round >= 4) throw IOException("Build nach 4 Versuchen nicht erfolgreich – siehe Protokoll.")
                val buildLog = gh.failedLog(repo, result.getLong("id"))
                addLog("Gemini analysiert den Fehler, Nemotron korrigiert …")
                val plan = store.meta(name).optJSONObject("plan") ?: JSONObject()
                val fixed = Agent(settings, { t -> addLog(t) }).fixFromBuildLog(
                    withContext(Dispatchers.IO) { store.readAll(name) }, buildLog, plan
                )
                withContext(Dispatchers.IO) { store.writeAll(name, fixed, replace = false) }
                reloadFiles(name)
            }
        }
    }

    fun installLast() {
        val name = current ?: return
        val f = apkFile(name)
        if (f.exists()) install(f) else addLog("Noch keine APK vorhanden – erst „APK auf GitHub bauen“.")
    }

    private fun install(f: File) {
        val ctx = getApplication<Application>()
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            addLog("Bitte „Unbekannte Apps installieren“ für DuoApp erlauben, dann „APK installieren“ tippen.")
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
