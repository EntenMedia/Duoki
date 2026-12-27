package de.entenmedia.duoapp

/**
 * Fester, geprüfter Projektrahmen: Build-Dateien, Manifest und Workflow schreibt nicht die KI, sondern diese Vorlage.
 * tech: web, native oder hybrid. variant: capacitor, kotlin-compose oder java-views.
 */
object Scaffold {
    fun pkg(name: String): String {
        var p = name.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
        if (p.isEmpty()) p = "app"
        if (p[0] in '0'..'9') p = "a$p"
        return "de.entenmedia.$p"
    }

    fun variantFor(tech: String, chosen: String): String = when (tech) {
        "web" -> "capacitor"
        "hybrid" -> "kotlin-compose"
        else -> if (chosen == "java-views") "java-views" else "kotlin-compose"
    }

    fun stackName(tech: String, variant: String): String = when {
        tech == "web" -> "Capacitor"
        tech == "hybrid" -> "Kotlin + Web"
        variant == "java-views" -> "Java"
        else -> "Kotlin"
    }

    private const val CDN = "Zusätzliche Bibliotheken nur über feste Versionen von cdn.jsdelivr.net oder cdnjs.cloudflare.com " +
        "(zum Beispiel hls.js, Chart.js, Alpine.js, Vue 3 als global build); die Versionsnummer muss existieren."

    fun rahmen(tech: String, variant: String, pkg: String): String {
        val path = pkg.replace('.', '/')
        return when {
            tech == "web" ->
                "Technik: Web (HTML, CSS, JavaScript) in einem Capacitor-6-Projekt. Es existieren bereits und dürfen NICHT " +
                    "geschrieben werden: package.json, capacitor.config.json, .gitignore und der Workflow. Schreibe nur Dateien " +
                    "unter www/ (www/index.html ist der Einstieg, dazu www/css/ und www/js/). Kein npm-Paket außer den vorhandenen, " +
                    "keine Build-Werkzeuge. Tailwind CSS über das Script https://cdn.tailwindcss.com. $CDN Relative Pfade."
            tech == "hybrid" ->
                "Technik: Hybrid. EINE App (Paket $pkg): Auf Android TV zeigt sie eine native Oberfläche in Kotlin mit Jetpack " +
                    "Compose, auf Handy und Tablet eine Web-Oberfläche (HTML, CSS, JavaScript) in einem WebView. Es existieren " +
                    "bereits und dürfen NICHT geschrieben werden: alle Gradle-Dateien, app/src/main/AndroidManifest.xml, das " +
                    "Launcher-Symbol, der Workflow, MainActivity.kt und WebScreen.kt (MainActivity erkennt das Fernsehgerät und " +
                    "ruft TvApp() oder WebScreen() auf). Du musst schreiben: die Funktion @Composable fun TvApp() in " +
                    "app/src/main/java/$path/TvApp.kt (native TV-Oberfläche mit Fokus-Bedienung) und alle Web-Dateien unter " +
                    "app/src/main/assets/www/ (index.html ist der Einstieg, dazu css/ und js/, relative Pfade). Quellcode " +
                    "weiterer Kotlin-Dateien unter app/src/main/java/$path/. Verfügbare Kotlin-Bibliotheken: Compose BOM 2024.09 " +
                    "(ui, material3, material-icons-extended), activity-compose, lifecycle-viewmodel-compose, " +
                    "lifecycle-runtime-compose, navigation-compose, datastore-preferences, core-ktx, webkit, okhttp, " +
                    "kotlinx-coroutines-android, media3 (exoplayer, ui, session), coil-compose. Die Daten, die beide Oberflächen " +
                    "gemeinsam brauchen, stehen im Schnittstellen-Vertrag; der Web-Teil nutzt eigene Web-Daten (localStorage, " +
                    "fetch). Tailwind über https://cdn.tailwindcss.com. $CDN"
            variant == "java-views" ->
                "Technik: natives Java mit klassischen Views (XML-Layouts), AppCompat, Material Components und Leanback für " +
                    "Android TV. Paket: $pkg. Es existieren bereits und dürfen NICHT geschrieben werden: settings.gradle.kts, " +
                    "build.gradle.kts, gradle.properties, app/build.gradle.kts, app/src/main/AndroidManifest.xml, " +
                    "app/src/main/res/values/themes.xml (Style AppTheme), das Launcher-Symbol und der Workflow. Das Manifest " +
                    "trägt nur $pkg.MainActivity ein; sie MUSS in app/src/main/java/$path/MainActivity.java liegen (extends " +
                    "AppCompatActivity). Weitere Bildschirme sind Fragmente oder Views innerhalb dieser einen Activity, denn das " +
                    "Manifest darf nicht ergänzt werden. Layouts unter app/src/main/res/layout/, weitere Java-Klassen unter " +
                    "app/src/main/java/$path/. Verfügbare Bibliotheken: appcompat, material, constraintlayout, recyclerview, " +
                    "cardview, leanback, webkit, okhttp, media3 (exoplayer, ui). Berechtigung INTERNET ist eingetragen."
            else ->
                "Technik: natives Kotlin mit Jetpack Compose. Paket: $pkg. Es existieren bereits und dürfen NICHT geschrieben " +
                    "werden: settings.gradle.kts, build.gradle.kts, gradle.properties, app/build.gradle.kts, " +
                    "app/src/main/AndroidManifest.xml, das Launcher-Symbol und der Workflow. Das Manifest trägt die Klasse " +
                    "$pkg.MainActivity (ComponentActivity mit Compose) ein; sie MUSS in app/src/main/java/$path/MainActivity.kt " +
                    "liegen. Weitere Bildschirme sind Composables innerhalb dieser einen Activity (Navigation mit " +
                    "navigation-compose), denn das Manifest darf nicht ergänzt werden. Quellcode unter " +
                    "app/src/main/java/$path/, Ressourcen unter app/src/main/res/. Das Theme ist " +
                    "android:Theme.Material.Light.NoActionBar; eigene Farben und Stile im Compose-Code. Verfügbare Bibliotheken " +
                    "(nur diese verwenden): Compose BOM 2024.09 (ui, material3, material-icons-extended), activity-compose, " +
                    "lifecycle-viewmodel-compose und lifecycle-runtime-compose, navigation-compose, datastore-preferences, " +
                    "core-ktx, webkit, okhttp, kotlinx-coroutines-android, media3 (exoplayer, ui, session), coil-compose. " +
                    "Berechtigung INTERNET ist eingetragen; weitere Berechtigungen gibt es nicht."
        }
    }

    fun files(tech: String, variant: String, name: String, pkg: String): List<PFile> {
        val out = mutableListOf<PFile>()
        if (tech == "web") {
            out.add(
                PFile(
                    "package.json",
                    """{
  "name": "__NAME__",
  "version": "1.0.0",
  "private": true,
  "dependencies": {
    "@capacitor/android": "^6.2.0",
    "@capacitor/core": "^6.2.0"
  },
  "devDependencies": {
    "@capacitor/cli": "^6.2.0"
  }
}
""".replace("__NAME__", name.lowercase())
                )
            )
            out.add(
                PFile(
                    "capacitor.config.json",
                    """{
  "appId": "__PKG__",
  "appName": "__NAME__",
  "webDir": "www"
}
""".replace("__PKG__", pkg).replace("__NAME__", name)
                )
            )
            out.add(PFile(".gitignore", "node_modules/\nandroid/\n"))
            out.add(PFile(".github/workflows/build.yml", Templates.capacitor))
            return out
        }

        val java = variant == "java-views"
        out.add(
            PFile(
                "settings.gradle.kts",
                """pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "__NAME__"
include(":app")
""".replace("__NAME__", name)
            )
        )
        out.add(
            PFile(
                "build.gradle.kts",
                if (java) {
                    """plugins {
    id("com.android.application") version "8.5.2" apply false
}
"""
                } else {
                    """plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.20" apply false
}
"""
                }
            )
        )
        out.add(
            PFile(
                "gradle.properties",
                "org.gradle.jvmargs=-Xmx3g -Dfile.encoding=UTF-8\nandroid.useAndroidX=true\nkotlin.code.style=official\nandroid.nonTransitiveRClass=true\n"
            )
        )
        if (java) {
            out.add(
                PFile(
                    "app/build.gradle.kts",
                    """plugins {
    id("com.android.application")
}

android {
    namespace = "__PKG__"
    compileSdk = 34

    defaultConfig {
        applicationId = "__PKG__"
        minSdk = 26
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.0"
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.cardview:cardview:1.0.0")
    implementation("androidx.leanback:leanback:1.0.0")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
}
""".replace("__PKG__", pkg)
                )
            )
            out.add(
                PFile(
                    "app/src/main/res/values/themes.xml",
                    """<?xml version="1.0" encoding="utf-8"?>
<resources>
    <style name="AppTheme" parent="Theme.MaterialComponents.DayNight.NoActionBar" />
</resources>
"""
                )
            )
        } else {
            out.add(
                PFile(
                    "app/build.gradle.kts",
                    """plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "__PKG__"
    compileSdk = 34

    defaultConfig {
        applicationId = "__PKG__"
        minSdk = 26
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.0"
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.navigation:navigation-compose:2.8.2")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("androidx.media3:media3-session:1.4.1")
    implementation("io.coil-kt:coil-compose:2.7.0")
}
""".replace("__PKG__", pkg)
                )
            )
        }
        out.add(
            PFile(
                "app/src/main/AndroidManifest.xml",
                """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">

    <uses-permission android:name="android.permission.INTERNET" />

    <uses-feature android:name="android.hardware.touchscreen" android:required="false" />
    <uses-feature android:name="android.software.leanback" android:required="false" />

    <application
        android:allowBackup="false"
        android:banner="@drawable/ic_app"
        android:icon="@drawable/ic_app"
        android:label="__NAME__"
        android:theme="__THEME__"
        android:usesCleartextTraffic="true">

        <activity
            android:name=".MainActivity"
            android:configChanges="orientation|screenSize|keyboardHidden|uiMode"
            android:exported="true"
            android:windowSoftInputMode="adjustResize">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
                <category android:name="android.intent.category.LEANBACK_LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
""".replace("__NAME__", name)
                    .replace("__THEME__", if (java) "@style/AppTheme" else "@android:style/Theme.Material.Light.NoActionBar")
            )
        )
        out.add(
            PFile(
                "app/src/main/res/drawable/ic_app.xml",
                """<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path
        android:fillColor="#18181B"
        android:pathData="M0,0h108v108h-108z" />
    <path
        android:fillColor="#FAFAFA"
        android:pathData="M26,54a16,16 0,1 0,32 0a16,16 0,1 0,-32 0z" />
    <path
        android:fillColor="#A1A1AA"
        android:pathData="M50,54a16,16 0,1 0,32 0a16,16 0,1 0,-32 0z" />
</vector>
"""
            )
        )
        out.add(PFile(".gitignore", "build/\n.gradle/\nlocal.properties\n*.iml\n.idea/\ncaptures/\n.cxx/\n"))
        out.add(PFile(".github/workflows/build.yml", Templates.gradle))

        if (tech == "hybrid") {
            val path = pkg.replace('.', '/')
            out.add(
                PFile(
                    "app/src/main/java/$path/MainActivity.kt",
                    """package __PKG__

import android.app.UiModeManager
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ui = getSystemService(UI_MODE_SERVICE) as UiModeManager
        val tv = ui.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        setContent {
            MaterialTheme {
                Surface {
                    if (tv) TvApp() else WebScreen()
                }
            }
        }
    }
}
""".replace("__PKG__", pkg)
                )
            )
            out.add(
                PFile(
                    "app/src/main/java/$path/WebScreen.kt",
                    """package __PKG__

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewAssetLoader

@Composable
fun WebScreen() {
    AndroidView(modifier = Modifier.fillMaxSize(), factory = { ctx ->
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(ctx))
            .build()
        WebView(ctx).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val u = request?.url ?: return null
                    return loader.shouldInterceptRequest(u)
                }
            }
            loadUrl("https://appassets.androidplatform.net/assets/www/index.html")
        }
    })
}
""".replace("__PKG__", pkg)
                )
            )
        }
        return out
    }
}
