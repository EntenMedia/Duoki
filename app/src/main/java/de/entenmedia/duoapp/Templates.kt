package de.entenmedia.duoapp

object Templates {
    private const val LICENSES =
        "      - name: Android-Lizenzen akzeptieren\n" +
        "        run: yes | \"\$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager\" --licenses > /dev/null || true\n"

    private const val KEYSTORE =
        "      - name: Debug-Schluessel wiederverwenden\n" +
        "        uses: actions/cache@v4\n" +
        "        with:\n" +
        "          path: ~/.android/debug.keystore\n" +
        "          key: debug-keystore-v1\n"

    val gradle: String = """name: Build APK
on:
  push:
    branches: [ main, master ]
  workflow_dispatch:
jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: 17
      - uses: gradle/actions/setup-gradle@v4
        with:
          gradle-version: 8.9
""" + LICENSES + KEYSTORE + """      - name: APK bauen
        run: gradle assembleDebug --stacktrace
      - uses: actions/upload-artifact@v4
        with:
          name: apk
          path: "**/build/outputs/apk/debug/*.apk"
"""

    val flutter: String = """name: Build APK
on:
  push:
    branches: [ main, master ]
  workflow_dispatch:
jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: 17
      - uses: subosito/flutter-action@v2
        with:
          channel: stable
""" + LICENSES + KEYSTORE + """      - run: flutter pub get
      - run: flutter build apk --debug
      - uses: actions/upload-artifact@v4
        with:
          name: apk
          path: "build/app/outputs/flutter-apk/*.apk"
"""

    val capacitor: String = """name: Build APK
on:
  push:
    branches: [ main, master ]
  workflow_dispatch:
jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-node@v4
        with:
          node-version: 20
      - uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: 17
      - name: Abhaengigkeiten installieren
        run: npm install --no-audit --no-fund
      - name: Android-Projekt erzeugen
        run: |
          npx cap add android
          npx cap sync android
""" + LICENSES + KEYSTORE + """      - name: APK bauen
        working-directory: android
        run: ./gradlew assembleDebug --stacktrace --console=plain
      - uses: actions/upload-artifact@v4
        with:
          name: apk
          path: "android/app/build/outputs/apk/debug/*.apk"
"""
}
