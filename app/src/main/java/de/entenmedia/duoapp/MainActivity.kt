package de.entenmedia.duoapp

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        setContent {
            DuoTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { App(vm) }
            }
        }
    }
}

/** shadcn/ui-inspirierter Stil (Zinc-Palette, dezente Rundungen). */
@Composable
fun DuoTheme(content: @Composable () -> Unit) {
    val scheme = if (isSystemInDarkTheme()) darkColorScheme(
        primary = Color(0xFFFAFAFA), onPrimary = Color(0xFF18181B),
        secondary = Color(0xFF27272A), onSecondary = Color(0xFFFAFAFA),
        background = Color(0xFF09090B), onBackground = Color(0xFFFAFAFA),
        surface = Color(0xFF09090B), onSurface = Color(0xFFFAFAFA),
        surfaceVariant = Color(0xFF27272A), onSurfaceVariant = Color(0xFFA1A1AA),
        outline = Color(0xFF3F3F46), error = Color(0xFFEF4444)
    ) else lightColorScheme(
        primary = Color(0xFF18181B), onPrimary = Color(0xFFFAFAFA),
        secondary = Color(0xFFF4F4F5), onSecondary = Color(0xFF18181B),
        background = Color(0xFFFFFFFF), onBackground = Color(0xFF09090B),
        surface = Color(0xFFFFFFFF), onSurface = Color(0xFF09090B),
        surfaceVariant = Color(0xFFF4F4F5), onSurfaceVariant = Color(0xFF71717A),
        outline = Color(0xFFE4E4E7), error = Color(0xFFEF4444)
    )
    MaterialTheme(
        colorScheme = scheme,
        shapes = Shapes(
            small = RoundedCornerShape(6.dp),
            medium = RoundedCornerShape(8.dp),
            large = RoundedCornerShape(12.dp)
        ),
        content = content
    )
}

@Composable
fun App(vm: MainViewModel) {
    var tab by remember { mutableIntStateOf(0) }
    Scaffold(bottomBar = {
        NavigationBar {
            NavigationBarItem(selected = tab == 0, onClick = { tab = 0 },
                icon = { Icon(Icons.Default.Folder, null) }, label = { Text("Projekte") })
            NavigationBarItem(selected = tab == 1, onClick = { tab = 1 },
                icon = { Icon(Icons.Default.Description, null) }, label = { Text("Protokoll") })
            NavigationBarItem(selected = tab == 2, onClick = { tab = 2 },
                icon = { Icon(Icons.Default.Settings, null) }, label = { Text("Einstellungen") })
        }
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            StatusBar(vm)
            if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Box(Modifier.weight(1f)) {
                when (tab) {
                    0 -> ProjectsScreen(vm)
                    1 -> LogScreen(vm)
                    else -> SettingsScreen(vm)
                }
            }
        }
    }
}

@Composable
fun ProjectsScreen(vm: MainViewModel) {
    val cur = vm.current
    if (cur == null) ProjectList(vm) else ProjectDetail(vm, cur)
}

@Composable
fun ProjectList(vm: MainViewModel) {
    var name by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    LazyColumn(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("DuoApp", style = MaterialTheme.typography.headlineMedium)
            Text("Nemotron programmiert, Gemini überwacht.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Neues Projekt", style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(),
                        label = { Text("Projektname") }, singleLine = true)
                    OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), minLines = 5,
                        label = { Text("Was soll die App können? Bitte jede Funktion genau beschreiben") })
                    Button(
                        onClick = { vm.createProject(name, text); name = ""; text = "" },
                        enabled = name.isNotBlank() && text.isNotBlank()
                    ) { Text("Projekt anlegen") }
                }
            }
        }
        items(vm.projects) { p ->
            Card(onClick = { vm.open(p) }, modifier = Modifier.fillMaxWidth()) {
                Text(p, Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
fun ProjectDetail(vm: MainViewModel, name: String) {
    var editing by remember { mutableStateOf<PFile?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var text by remember(name) { mutableStateOf(vm.prompt) }
    LaunchedEffect(vm.prompt) { if (text != vm.prompt) text = vm.prompt }

    LazyColumn(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            TextButton(onClick = vm::close) { Text("← Zurück") }
            Text(name, style = MaterialTheme.typography.headlineSmall)
            Text(vm.info, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            OutlinedTextField(text, { text = it; vm.updatePrompt(it) }, Modifier.fillMaxWidth(), minLines = 4,
                label = { Text("Beschreibung / Funktionen") })
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.buildWithAi(true) }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
                    Text("1. Mit KI bauen (neu)")
                }
                if (vm.resumeInfo.isNotBlank()) {
                    OutlinedButton(onClick = { vm.buildWithAi(false) }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
                        Text("1b. ${vm.resumeInfo}")
                    }
                }
                OutlinedButton(onClick = vm::pushToGithub, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
                    Text("2. Auf GitHub hochladen")
                }
                Button(onClick = vm::buildApk, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
                    Text("3. APK auf GitHub bauen und installieren")
                }
                OutlinedButton(onClick = vm::installLast, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
                    Text("Letzte APK installieren")
                }
                TextButton(onClick = { confirmDelete = true }) {
                    Text("Projekt löschen", color = MaterialTheme.colorScheme.error)
                }
            }
        }
        item { Text("Dateien (${vm.files.size})", style = MaterialTheme.typography.titleMedium) }
        items(vm.files, key = { it.path }) { f ->
            Card(onClick = { editing = f }, modifier = Modifier.fillMaxWidth()) {
                Text(f.path, Modifier.padding(12.dp), fontFamily = FontFamily.Monospace, fontSize = 13.sp)
            }
        }
    }

    editing?.let { f ->
        FileEditor(f, onSave = { c -> vm.saveFile(f.path, c); editing = null }, onClose = { editing = null })
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Projekt löschen?") },
            text = { Text("„$name“ wird von diesem Gerät gelöscht. Das GitHub-Repository bleibt bestehen.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; vm.deleteProject() }) { Text("Löschen") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Abbrechen") } }
        )
    }
}

@Composable
fun FileEditor(f: PFile, onSave: (String) -> Unit, onClose: () -> Unit) {
    var content by remember(f.path) { mutableStateOf(f.content) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(f.path, style = MaterialTheme.typography.titleSmall, fontFamily = FontFamily.Monospace)
                OutlinedTextField(
                    content, { content = it }, Modifier.weight(1f).fillMaxWidth(),
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onSave(content) }) { Text("Speichern") }
                    OutlinedButton(onClick = onClose) { Text("Schließen") }
                }
            }
        }
    }
}

@Composable
fun LogScreen(vm: MainViewModel) {
    val state = rememberLazyListState()
    val clipboard = LocalClipboardManager.current
    LaunchedEffect(vm.log.size) {
        if (vm.log.isNotEmpty()) state.animateScrollToItem(vm.log.lastIndex)
    }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row {
            Text("Protokoll", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = { clipboard.setText(AnnotatedString(vm.log.takeLast(15).joinToString("\n"))) }) { Text("Letzte kopieren") }
            TextButton(onClick = { clipboard.setText(AnnotatedString(vm.log.joinToString("\n"))) }) { Text("Alles kopieren") }
            TextButton(onClick = vm::clearLog) { Text("Leeren") }
        }
        LazyColumn(Modifier.weight(1f), state = state) {
            items(vm.log) { line ->
                Text(line, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(vertical = 2.dp))
            }
        }
    }
}

@Composable
fun Field(label: String, value: String, onChange: (String) -> Unit, secret: Boolean = false, number: Boolean = false) {
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth(),
        label = { Text(label) }, singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = if (number) KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number)
        else KeyboardOptions.Default
    )
}

@Composable
fun SettingsScreen(vm: MainViewModel) {
    val s = vm.settings
    var nvKey by remember { mutableStateOf(s.nvidiaKey) }
    var nvModel by remember { mutableStateOf(s.nvidiaModel) }
    var nvAuto by remember { mutableStateOf(s.nvAuto) }
    var modelMenu by remember { mutableStateOf(false) }
    var rpm by remember { mutableStateOf(s.rpm.toString()) }
    var gm1 by remember { mutableStateOf(s.geminiKey1) }
    var gm2 by remember { mutableStateOf(s.geminiKey2) }
    var gmModel by remember { mutableStateOf(s.geminiModel) }
    var gmRpm by remember { mutableStateOf(s.gmRpm.toString()) }
    var client by remember { mutableStateOf(s.ghClientId) }
    var token by remember { mutableStateOf(s.ghToken) }
    var isPublic by remember { mutableStateOf(s.repoPublic) }

    val save = {
        s.nvidiaKey = nvKey; s.nvidiaModel = nvModel
        s.rpm = rpm.toIntOrNull() ?: 38
        s.nvAuto = nvAuto
        Catalog.sticky = null
        s.geminiKey1 = gm1; s.geminiKey2 = gm2; s.geminiModel = gmModel
        s.gmRpm = gmRpm.toIntOrNull() ?: 6
        s.ghClientId = client
        if (token.isNotBlank()) s.ghToken = token
        s.repoPublic = isPublic
        vm.refreshSettings()
        vm.checkNow()
        vm.addLog("Einstellungen gespeichert.")
        vm.note("Einstellungen gespeichert.")
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Einstellungen", style = MaterialTheme.typography.headlineSmall)

        Text("NVIDIA Nemotron (programmiert)", style = MaterialTheme.typography.titleMedium)
        Field("API-Schlüssel (build.nvidia.com)", nvKey, { nvKey = it }, secret = true)
        Box {
            OutlinedButton(onClick = { modelMenu = true }, modifier = Modifier.fillMaxWidth()) {
                Text("Modell aus der Liste wählen ▾")
            }
            DropdownMenu(expanded = modelMenu, onDismissRequest = { modelMenu = false }) {
                PRESETS.forEachIndexed { i, p ->
                    val id = Catalog.resolve(p)
                    val mark = if (Catalog.nvIds.isEmpty()) "" else if (id != null) "  ✓" else "  ✗ nicht im Katalog"
                    DropdownMenuItem(
                        text = { Text("${i + 1}. ${p.title}$mark") },
                        enabled = id != null,
                        onClick = {
                            if (id != null) nvModel = id
                            modelMenu = false
                        }
                    )
                }
            }
        }
        Field("Modell-ID (wird von der Liste gesetzt, oder selbst eintragen)", nvModel, { nvModel = it })
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Switch(nvAuto, { nvAuto = it })
            Spacer(Modifier.width(8.dp))
            Text("Bei Ausfall automatisch zum nächsten Modell wechseln")
        }
        Field("Anfragen pro Minute (höchstens 38)", rpm, { rpm = it.filter(Char::isDigit) }, number = true)

        Text("Google Gemini (überwacht)", style = MaterialTheme.typography.titleMedium)
        Field("AI-Studio-Schlüssel 1", gm1, { gm1 = it }, secret = true)
        Field("AI-Studio-Schlüssel 2 (optional, wechselt automatisch)", gm2, { gm2 = it }, secret = true)
        Field("Gemini-Modell", gmModel, { gmModel = it })
        Field("Gemini: Anfragen pro Minute (empfohlen 6, höchstens 15)", gmRpm, { gmRpm = it.filter(Char::isDigit) }, number = true)

        Text("GitHub", style = MaterialTheme.typography.titleMedium)
        Field("Client-ID der GitHub-OAuth-App (Device Flow)", client, { client = it })
        Field("oder Token einfügen (Rechte: repo, workflow)", token, { token = it }, secret = true)
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Switch(isPublic, { isPublic = it })
            Spacer(Modifier.width(8.dp))
            Text("Neue Repositories öffentlich anlegen")
        }
        if (vm.ghUser.isNotBlank()) Text("Angemeldet als ${vm.ghUser}")
        else if (vm.hasToken) Text("Token gespeichert. Zum Prüfen auf „Mit GitHub anmelden“ tippen.")
        if (vm.status.isNotBlank()) Text(vm.status, color = MaterialTheme.colorScheme.primary)
        OutlinedButton(onClick = { save(); vm.githubLogin() }, enabled = !vm.busy) { Text("Mit GitHub anmelden") }

        Text("Hintergrund", style = MaterialTheme.typography.titleMedium)
        val ctx = LocalContext.current
        OutlinedButton(onClick = {
            ctx.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }) { Text("Akku-Optimierung für DuoApp ausschalten") }

        Button(onClick = { save() }, modifier = Modifier.fillMaxWidth()) { Text("Speichern") }
    }
}


@Composable
fun Dot(st: Status) {
    val c = when (st.level) {
        1 -> Color(0xFF22C55E)
        2 -> Color(0xFFF59E0B)
        3 -> Color(0xFFEF4444)
        else -> Color(0xFF9CA3AF)
    }
    Box(Modifier.size(9.dp).background(c, CircleShape))
}

@Composable
fun StatusBar(vm: MainViewModel) {
    var used by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            used = Limits.nv.used()
            delay(1000)
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Dot(Health.gemini)
                Text("Gemini: ${Health.gemini.text}", fontSize = 12.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Dot(Health.nvidia)
                Text(
                    "NVIDIA: ${Health.nvidia.text} · $used von ${vm.settings.rpm} pro Min. · ${Catalog.active(vm.settings).substringAfterLast('/')}",
                    fontSize = 12.sp
                )
            }
            val last = vm.log.lastOrNull()
            if (vm.busy && last != null) {
                Text(
                    last, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (vm.busy) {
            OutlinedButton(onClick = vm::togglePause) { Text(if (vm.paused) "▶ Fortsetzen" else "⏸ Pause") }
        }
    }
}
