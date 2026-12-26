package de.entenmedia.duoapp

/** Fester, geprüfter Projektrahmen: Build-Dateien, Manifest und Workflow schreibt nicht die KI, sondern diese Vorlage. */
object Scaffold {
    fun pkg(name: String): String {
        var p = name.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
        if (p.isEmpty()) p = "app"
        if (p[0] in '0'..'9') p = "a$p"
        return "de.entenmedia.$p"
    }

    fun rahmen(web: Boolean, pkg: String): String {
        return if (web) {
            "Technik: Web (HTML, CSS, JavaScript) in einem Capacitor-6-Projekt. Es existieren bereits und dürfen NICHT " +
                "geschrieben werden: package.json, capacitor.config.json, .gitignore und der Workflow. Schreibe nur Dateien " +
                "unter www/ (www/index.html ist der Einstieg, dazu www/css/ und www/js/). Kein npm-Paket außer den vorhandenen, " +
                "keine Build-Werkzeuge. Tailwind CSS über das Script https://cdn.tailwindcss.com. Relative Pfade."
        } else {
            val path = pkg.replace('.', '/')
            "Technik: natives Kotlin mit Jetpack Compose. Paket: $pkg. Es existieren bereits und dürfen NICHT geschrieben " +
                "werden: settings.gradle.kts, build.gradle.kts, gradle.properties, app/build.gradle.kts, " +
                "app/src/main/AndroidManifest.xml, das Launcher-Symbol und der Workflow. Das Manifest trägt die Klasse " +
                "$pkg.MainActivity (ComponentActivity mit Compose) ein; sie MUSS in app/src/main/java/$path/MainActivity.kt " +
                "liegen. Quellcode unter app/src/main/java/$path/, Ressourcen unter app/src/main/res/. Das Theme ist " +
                "android:Theme.Material.Light.NoActionBar; eigene Farben und Stile im Compose-Code. Verfügbare Bibliotheken " +
                "(nur diese verwenden): Compose BOM 2024.09 (ui, material3, material-icons-extended), activity-compose, " +
                "lifecycle-viewmodel-compose und lifecycle-runtime-compose, navigation-compose, datastore-preferences, " +
                "core-ktx, webkit, okhttp, kotlinx-coroutines-android, media3 (exoplayer, ui, session), coil-compose. " +
                "Berechtigung INTERNET ist eingetragen; weitere Berechtigungen gibt es nicht."
        }
    }

    fun files(tech: String, name: String, pkg: String): List<PFile> {
        val web = tech != "kotlin"
        val out = mutableListOf<PFile>()
        if (web) {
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
        } else {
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
                    """plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.20" apply false
}
"""
                )
            )
            out.add(
                PFile(
                    "gradle.properties",
                    "org.gradle.jvmargs=-Xmx3g -Dfile.encoding=UTF-8\nandroid.useAndroidX=true\nkotlin.code.style=official\nandroid.nonTransitiveRClass=true\n"
                )
            )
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
        android:theme="@android:style/Theme.Material.Light.NoActionBar"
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
        }
        return out
    }
}
