package de.entenmedia.duoapp

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
    var paused by mutableStateOf(false)
        private set
    var projects by mutableStateOf(store.list())
        private set
    var current by mutableStateOf<String?>(null)
        private set
    var files by mutableStateOf<List<PFile>>(emptyList())
        private set
    var info by mutableStateOf("")
        private set
    var resumeInfo by mutableStateOf("")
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
    var problems by mutableStateOf(0)
        private set
    var tech by mutableStateOf("")
        private set
    var skills by mutableStateOf<List<Skill>>(emptyList())
        private set
    var ownSkillOn by mutableStateOf(settings.ownSkillOn)
        private set
    var sourceName by mutableStateOf("")
        private set
    var sourceHits by mutableStateOf<List<String>>(emptyList())
        private set
    var repos by mutableStateOf<List<String>>(emptyList())
        private set

    init {
        settings.migrate()
        skills = Skills.load(settings)
        if (!settings.skillsInit) installDefaultSkills(silent = true)
    }

    init {
        // Verfügbarkeit von Gemini und NVIDIA regelmäßig prüfen (nur wenn gerade nichts gebaut wird)
        viewModelScope.launch {
            while (true) {
                if (!busy) {
                    try { pingGemini(settings) } catch (e: Exception) { Health.gemini = Status(3, "offline") }
                    try { pingNvidia(settings) } catch (e: Exception) { Health.nvidia = Status(3, "offline") }
                }
                delay(45_000)
            }
        }
    }

    // ---------- Skills ----------

    private fun saveSkills(list: List<Skill>) {
        Skills.save(settings, list)
        skills = list
    }

    fun setOwnSkill(on: Boolean) {
        settings.ownSkillOn = on
        ownSkillOn = on
    }

    fun toggleSkill(id: String, on: Boolean) {
        val list = Skills.load(settings)
        list.find { it.id == id }?.enabled = on
        saveSkills(list)
    }

    fun removeSkill(id: String) {
        val list = Skills.load(settings)
        list.removeAll { it.id == id }
        saveSkills(list)
    }

    private suspend fun addSkillFrom(gh: GitHub, repo: String, path: String, enabled: Boolean) {
        val raw = gh.fetchText(repo, path)
        val lic = gh.repoLicense(repo)
        val folder = path.substringBeforeLast('/', "").substringAfterLast('/')
        val name = folder.ifBlank { repo.substringAfter('/') }
        val list = Skills.load(settings)
        val id = "$repo:$path"
        list.removeAll { it.id == id }
        list.add(Skill(id, name, repo, path, enabled, Skills.phaseFor(name), lic, Skills.clean(raw)))
        saveSkills(list)
    }

    /** Lädt die fünf Standard-Skills (Fehlersuche, Prüfung, Schreiben, Design) von GitHub. */
    fun installDefaultSkills(silent: Boolean = false) {
        viewModelScope.launch {
            val gh = GitHub(settings)
            var okCount = 0
            val byRepo = Skills.defaults.groupBy({ it.first }, { it.second })
            for ((repo, names) in byRepo) {
                try {
                    val paths = gh.findSkills(repo)
                    for (n in names) {
                        val path = paths.firstOrNull { it.substringBeforeLast('/', "").substringAfterLast('/') == n }
                            ?: if (n == "karpathy-guidelines") paths.firstOrNull() else null
                        if (path == null) {
                            if (!silent) addLog("Skill „$n“ nicht in $repo gefunden.")
                            continue
                        }
                        addSkillFrom(gh, repo, path, true)
                        okCount++
                    }
                } catch (e: Exception) {
                    if (!silent) addLog("Skills aus $repo nicht ladbar: ${e.message?.take(120)}")
                }
            }
            if (okCount > 0) settings.skillsInit = true
            if (!silent) addLog("$okCount Standard-Skill(s) geladen.")
        }
    }

    /** Sucht alle SKILL.md eines Repositories, damit du die nützlichen auswählen kannst. */
    fun loadSource(ownerRepo: String) {
        val repo = ownerRepo.trim().removePrefix("https://github.com/").trim('/')
        if (repo.isBlank()) return
        viewModelScope.launch {
            try {
                val paths = GitHub(settings).findSkills(repo)
                if (paths.isEmpty()) {
                    addLog("In $repo wurde keine SKILL.md gefunden.")
                    return@launch
                }
                val favs = listOf("compose", "tv", "leanback", "edge", "performance", "kotlin", "coroutine")
                sourceHits = paths.sortedBy { p -> if (favs.any { p.lowercase().contains(it) }) 0 else 1 }
                sourceName = repo
            } catch (e: Exception) {
                addLog("$repo nicht gefunden oder nicht ladbar: ${e.message?.take(120)}")
            }
        }
    }

    fun closeSource() {
        sourceHits = emptyList()
        sourceName = ""
    }

    fun addSkill(path: String) {
        val repo = sourceName
        if (repo.isBlank()) return
        viewModelScope.launch {
            try {
                addSkillFrom(GitHub(settings), repo, path, true)
                addLog("Skill hinzugefügt: ${path.substringBeforeLast('/', "").substringAfterLast('/')} ($repo)")
            } catch (e: Exception) {
                addLog("Skill nicht ladbar: ${e.message?.take(120)}")
            }
        }
    }

    fun checkNow() {
        viewModelScope.launch {
            try { pingGemini(settings) } catch (e: Exception) { Health.gemini = Status(3, "offline") }
            try { pingNvidia(settings) } catch (e: Exception) { Health.nvidia = Status(3, "offline") }
        }
    }

    fun addLog(t: String) {
        log.add(t)
        if (log.size > 600) repeat(100) { log.removeAt(0) }
    }

    fun clearLog() = log.clear()

    fun note(t: String) {
        status = t
    }

    fun togglePause() {
        paused = !paused
        addLog(if (paused) "⏸ Pausiert – hält nach der laufenden Anfrage an." else "▶ Fortgesetzt.")
    }

    private var job: Job? = null

    /** Bricht den laufenden Vorgang sofort ab. Fertige Dateien und der Stand bleiben gesichert. */
    fun stop() {
        if (!busy) return
        addLog("⏹ Stopp angefordert …")
        paused = false
        job?.cancel()
    }

    private suspend fun gate() {
        while (paused) delay(500)
    }

    private fun startWorkService() {
        try {
            val c = getApplication<Application>()
            ContextCompat.startForegroundService(c, Intent(c, WorkService::class.java))
        } catch (e: Exception) {
            addLog("Hinweis: Hintergrunddienst konnte nicht gestartet werden (${e.message}).")
        }
    }

    private fun stopWorkService() {
        try {
            val c = getApplication<Application>()
            c.stopService(Intent(c, WorkService::class.java))
        } catch (e: Exception) {
        }
    }

    private fun run(title: String, block: suspend () -> Unit) {
        if (busy) {
            addLog("Es läuft bereits ein Vorgang – bitte warten.")
            return
        }
        busy = true
        paused = false
        addLog("▶ $title")
        status = "⏳ $title …"
        Progress.begin(title)
        startWorkService()
        job = viewModelScope.launch {
            try {
                block()
                Progress.phase = "Fertig"
                Progress.detail = ""
                addLog("✔ Fertig: $title")
                if (status.startsWith("⏳")) status = "✔ $title"
            } catch (e: CancellationException) {
                addLog("⏹ Gestoppt: $title – der Stand ist gesichert. Zum Weitermachen im Projekt „Fortsetzen“ bzw. den Schritt erneut starten.")
                status = "⏹ Gestoppt"
                Progress.phase = "Gestoppt"
                Progress.detail = "Der Stand ist gesichert."
                throw e
            } catch (e: Exception) {
                addLog("✖ Fehler: ${e.message ?: e.toString()}")
                status = "✖ ${e.message ?: e.toString()}"
                Progress.phase = "Fehler"
                Progress.detail = e.message ?: e.toString()
            } finally {
                Progress.active = false
                busy = false
                paused = false
                stopWorkService()
                current?.let { n ->
                    refreshInfo(store.meta(n))
                    files = store.readAll(n)
                }
            }
        }
    }

    private fun refreshInfo(m: JSONObject) {
        val plan = m.optJSONObject("plan")
        val stack = plan?.optString("stack").orEmpty().ifBlank { "noch nicht gewählt" }
        val repo = m.optString("repo").ifBlank { "noch keins" }
        info = "Stack: $stack · Repository: $repo"
        problems = m.optJSONArray("probleme")?.length() ?: 0
        val total = plan?.optJSONArray("module")?.length() ?: 0
        val fertig = plan?.optJSONArray("fertig")?.length() ?: 0
        val komplett = plan?.optBoolean("komplett", false) ?: false
        val altBuild = plan != null && !plan.has("komplett") && fertig >= total
        resumeInfo = if (total > 0 && !komplett && !altBuild) {
            val cur = plan?.optJSONObject("aktuell")
            val wo = if (cur != null) {
                ", Datei ${cur.optInt("geschrieben") + 1} von ${cur.optJSONArray("dateien")?.length() ?: 0} in „${cur.optString("modul")}“"
            } else {
                ""
            }
            "Fortsetzen: Modul ${minOf(fertig + 1, total)} von $total$wo ($fertig Module fertig)"
        } else {
            ""
        }
    }

    private suspend fun reloadFiles(name: String) {
        files = withContext(Dispatchers.IO) { store.readAll(name) }
    }

    fun refreshSettings() {
        ghUser = settings.ghUser
        hasToken = settings.ghToken.isNotBlank()
    }

    // ---------- Projekte ----------

    fun createProject(rawName: String, text: String, techChoice: String) {
        val name = rawName.trim().replace(Regex("[^A-Za-z0-9_-]"), "-").trim('-')
        if (name.isBlank() || text.isBlank()) return
        if (name in projects) {
            addLog("Ein Projekt mit diesem Namen gibt es schon.")
            return
        }
        store.create(name, text.trim())
        val m0 = store.meta(name)
        m0.put("tech", if (techChoice == "native" || techChoice == "hybrid") techChoice else "web")
        store.saveMeta(name, m0)
        projects = store.list()
        open(name)
    }

    fun open(name: String) {
        current = name
        viewModelScope.launch {
            val m = withContext(Dispatchers.IO) { store.meta(name) }
            prompt = m.optString("prompt")
            tech = m.optString("tech")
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

    private fun hooks(name: String) = AgentHooks(
        log = { t -> addLog(t) },
        gate = { gate() },
        selfTest = { webSelfTest(name) },
        save = { fs, plan ->
            val m = withContext(Dispatchers.IO) {
                store.writeAll(name, fs, replace = false)
                val meta = store.meta(name)
                meta.put("plan", plan)
                store.saveMeta(name, meta)
                meta
            }
            refreshInfo(m)
            reloadFiles(name)
        }
    )

    /** fresh = true: komplett neu; false: dort weitermachen, wo es unterbrochen wurde. */
    fun buildWithAi(fresh: Boolean) {
        val name = current ?: return
        run(if (fresh) "KI baut „$name“" else "KI setzt „$name“ fort") {
            val m = store.meta(name)
            var saved: JSONObject? = null
            var existing: List<PFile> = emptyList()
            if (fresh) {
                withContext(Dispatchers.IO) {
                    store.writeAll(name, emptyList(), replace = true)
                    m.remove("plan")
                    store.saveMeta(name, m)
                }
                reloadFiles(name)
            } else {
                saved = m.optJSONObject("plan")
                existing = withContext(Dispatchers.IO) { store.readAll(name) }
            }
            val techNow = m.optString("tech").ifBlank { "web" }
            val result = Agent(settings, hooks(name)).generate(m.optString("prompt"), saved, existing, techNow, name)
            reloadFiles(name)
            addLog("${result.files.size} Dateien. Nächster Schritt: „APK auf GitHub bauen“.")
        }
    }

    // ---------- Bestehende Projekte ----------

    fun loadRepos() = run("GitHub-Repositories laden") {
        if (settings.ghToken.isBlank()) throw IOException("Bitte zuerst in den Einstellungen bei GitHub anmelden.")
        repos = GitHub(settings).listRepos()
        addLog("${repos.size} Repositories gefunden.")
    }

    fun importRepo(full: String) = run("„$full“ von GitHub laden") {
        Progress.phase = "Download"
        Progress.detail = full
        val loaded = GitHub(settings).downloadRepo(full)
        if (loaded.isEmpty()) throw IOException("Keine Textdateien im Repository gefunden.")
        var name = full.substringAfter('/').replace(Regex("[^A-Za-z0-9_-]"), "-")
        if (name in projects) name = "$name-${System.currentTimeMillis() % 10000}"
        withContext(Dispatchers.IO) {
            store.create(name, "Importiert von GitHub: $full")
            store.writeAll(name, loaded, replace = true)
            val m = store.meta(name)
            m.put("repo", full)
            m.put("imported", true)
            val pushed = JSONObject()
            for (f in loaded) pushed.put(f.path, "${f.content.hashCode()}:${f.content.length}")
            m.put("pushed", pushed)
            store.saveMeta(name, m)
        }
        projects = store.list()
        open(name)
        addLog("${loaded.size} Dateien importiert. Änderungen lädst du später mit „Auf GitHub hochladen“ zurück.")
    }

    fun checkProject() {
        val name = current ?: return
        run("Code prüfen") {
            val list = withContext(Dispatchers.IO) { store.readAll(name) }
            if (list.isEmpty()) throw IOException("Das Projekt hat noch keine Dateien.")
            val probs = Agent(settings, hooks(name)).checkProject(list)
            val m = store.meta(name)
            m.put("probleme", probs)
            store.saveMeta(name, m)
            refreshInfo(m)
            if (probs.length() == 0) {
                addLog("Gemini: keine Probleme gefunden.")
            } else {
                for (i in 0 until probs.length()) {
                    val o = probs.getJSONObject(i)
                    addLog("• ${o.optString("pfad")}: ${o.optString("problem")}")
                }
                addLog("${probs.length()} Problem(e) gefunden. Mit „Probleme beheben“ korrigiert Nemotron sie.")
            }
        }
    }

    fun fixProblems() {
        val name = current ?: return
        run("Probleme beheben") {
            val m = store.meta(name)
            val probs = m.optJSONArray("probleme") ?: throw IOException("Keine gespeicherten Probleme – erst „Code prüfen“.")
            val list = withContext(Dispatchers.IO) { store.readAll(name) }
            val fixed = Agent(settings, hooks(name)).fixProblems(list, probs)
            withContext(Dispatchers.IO) {
                store.writeAll(name, fixed, replace = false)
                m.remove("probleme")
                store.saveMeta(name, m)
            }
            refreshInfo(m)
            reloadFiles(name)
            addLog("${fixed.size} Datei(en) korrigiert.")
        }
    }

    fun editWithAi(instruction: String) {
        val name = current ?: return
        if (instruction.isBlank()) return
        run("Änderung per KI") {
            val list = withContext(Dispatchers.IO) { store.readAll(name) }
            if (list.isEmpty()) throw IOException("Das Projekt hat noch keine Dateien.")
            val changed = Agent(settings, hooks(name)).editByInstruction(list, instruction.trim())
            withContext(Dispatchers.IO) { store.writeAll(name, changed, replace = false) }
            reloadFiles(name)
            addLog("${changed.size} Datei(en) geändert: ${changed.joinToString { it.path }}")
        }
    }

    private fun previewTargetOf(name: String, list: List<PFile>): Pair<File, String>? {
        val idx = list.filter {
            it.path.endsWith("index.html") && !it.path.startsWith("android/") && !it.path.contains("node_modules")
        }.minByOrNull { it.path.length } ?: return null
        val rel = idx.path
        val parent = if (rel.contains('/')) File(store.path(name), rel.substringBeforeLast('/')) else store.path(name)
        return Pair(parent, "index.html")
    }

    /** Ordner und Startseite für die Vorschau, falls das Projekt eine index.html enthält (Web-Technik). */
    fun previewTarget(): Pair<File, String>? {
        val name = current ?: return null
        return previewTargetOf(name, files)
    }

    fun previewHint(): String = when {
        tech == "native" || tech == "kotlin" -> "Natives Projekt, keine Vorschau möglich"
        tech == "hybrid" && files.isEmpty() -> "noch keine Dateien – erst „Mit KI bauen“"
        tech == "hybrid" -> "Hybrid: Vorschau nur für den Web-Teil, sobald er fertig ist"
        files.isEmpty() -> "noch keine Dateien – erst „Mit KI bauen“"
        else -> "noch keine index.html vorhanden"
    }

    /** Lädt die Web-App unsichtbar und liefert die Konsolenfehler (für den Selbsttest). */
    private suspend fun webSelfTest(name: String): List<String> {
        val list = withContext(Dispatchers.IO) { store.readAll(name) }
        val target = previewTargetOf(name, list) ?: return listOf("ERROR: Keine index.html im Projekt gefunden")
        val ctx = getApplication<Application>()
        val errors = mutableListOf<String>()
        val web = WebView(ctx)
        try {
            web.settings.javaScriptEnabled = true
            web.settings.domStorageEnabled = true
            val loader = WebViewAssetLoader.Builder()
                .addPathHandler("/", WebViewAssetLoader.InternalStoragePathHandler(ctx, target.first))
                .build()
            web.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val u = request?.url ?: return null
                    return loader.shouldInterceptRequest(u)
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    val u = request?.url
                    if (u != null && u.host == "appassets.androidplatform.net" && !u.path.orEmpty().endsWith("favicon.ico")) {
                        errors.add("ERROR: Ladefehler $u – ${error?.description}")
                    }
                }
            }
            web.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(m: ConsoleMessage?): Boolean {
                    if (m != null && m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        errors.add("ERROR: ${m.message()} (${(m.sourceId() ?: "").substringAfterLast('/')}:${m.lineNumber()})")
                    }
                    return true
                }
            }
            web.loadUrl("https://appassets.androidplatform.net/${target.second}")
            delay(4000)
            // Klick-Test: einmal alle Schaltflächen anklicken und die Konsolenfehler sammeln
            web.evaluateJavascript(
                "(function(){var els=document.querySelectorAll('button,[role=button],a[href^=\"#\"],input[type=button],input[type=submit]');" +
                    "var n=0;els.forEach(function(e){if(n++>40)return;try{e.click();}catch(x){console.error('Klick-Fehler: '+x.message);}});})();",
                null
            )
            delay(3000)
        } finally {
            web.destroy()
        }
        return errors.distinct()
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
        Progress.phase = "GitHub"
        Progress.detail = "Dateien werden hochgeladen"
        val localFiles = withContext(Dispatchers.IO) { store.readAll(name) }
        val res = gh.push(repo, localFiles, m.optJSONObject("pushed") ?: JSONObject()) { t -> addLog(t) }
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
            val history = mutableListOf<String>()
            val attempts = HashMap<String, Int>()
            var round = 0
            while (true) {
                round++
                gate()
                val sha = pushNow(name) ?: store.meta(name).optString("lastSha")
                if (sha.isBlank()) throw IOException("Noch kein Commit vorhanden – erst „Mit KI bauen“.")
                val repo = store.meta(name).getString("repo")
                val gh = GitHub(settings)
                addLog("Warte auf den GitHub-Build (Runde $round) …")
                Progress.phase = "APK-Build auf GitHub (Runde $round)"
                Progress.detail = "wartet auf GitHub"
                val result = gh.waitForRun(repo, sha) { t ->
                    addLog(t)
                    Progress.detail = t
                }
                if (result.optString("conclusion") == "success") {
                    Progress.phase = "APK herunterladen und installieren"
                    val apk = gh.downloadApk(repo, result.getLong("id"), apkFile(name))
                    addLog("APK heruntergeladen (${apk.length() / 1024} KB).")
                    install(apk)
                    break
                }
                addLog("Build fehlgeschlagen (Runde $round).")
                Progress.phase = "Fehler im Build analysieren (Runde $round)"
                val raw = gh.fullFailedLog(repo, result.getLong("id"))
                var errors = BuildErrors.extract(raw)
                if (errors.isEmpty()) errors = listOf(raw.takeLast(3000))
                Progress.buildErrors.clear()
                for (e in errors.take(20)) Progress.buildErrors.add(e.take(300))
                addLog("Fehler im Build (${errors.size} Zeilen):")
                for (e in errors.take(15)) addLog("  $e")
                Progress.detail = errors.first().take(200)
                if (round >= 8) {
                    throw IOException("Der Build ist nach 8 Versuchen nicht erfolgreich. Die Fehlerzeilen stehen im Protokoll und auf der Seite „Fortschritt“.")
                }
                val plan = store.meta(name).optJSONObject("plan") ?: JSONObject()
                val fixed = Agent(settings, hooks(name)).fixBuild(
                    withContext(Dispatchers.IO) { store.readAll(name) }, errors, history, attempts, plan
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
