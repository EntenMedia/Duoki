# DuoApp

Android-App (Handy, Tablet, Android TV): **Nemotron programmiert, Gemini überwacht.**
Die App baut Android-Projekte allein auf dem Gerät – ohne PC und ohne Android Studio:
KI plant und schreibt den Code, lädt ihn gebündelt (1 Commit) zu GitHub, GitHub Actions baut die APK,
die App lädt sie herunter und startet die Installation. Schlägt der Build fehl, wertet Gemini das Log aus
und Nemotron korrigiert – automatisch bis zu 4 Runden.

## APK bauen
1. Dieses Projekt in ein GitHub-Repository hochladen (Branch `main`).
2. Der Workflow `.github/workflows/build.yml` startet automatisch (Tab „Actions“).
3. Danach unter dem Lauf das Artefakt **apk** herunterladen und installieren.

## Einrichtung in der App (Einstellungen)
- NVIDIA-Schlüssel + Modell-ID (Standard `nvidia/nemotron-3-ultra` – ID im NVIDIA-Katalog prüfen)
- Limit: höchstens 38 Anfragen/Minute (hart erzwungen, Wiederholungen zählen mit)
- 1–2 Google-AI-Studio-Schlüssel (wechseln bei Limit/Fehler automatisch)
- GitHub: Client-ID einer OAuth-App mit aktiviertem Device Flow (Anmeldung per Code) **oder** ein Token mit `repo` + `workflow`
