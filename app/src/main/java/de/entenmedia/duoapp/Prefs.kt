package de.entenmedia.duoapp

import android.content.Context

/** Einstellungen, privat im App-Speicher abgelegt. */
private const val NV_MODEL = "nvidia/nemotron-3.5-super-vl-120b-a12b"

class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("duo", Context.MODE_PRIVATE)

    private fun get(k: String, d: String = "") = p.getString(k, d) ?: d
    private fun put(k: String, v: String) = p.edit().putString(k, v.trim()).apply()

    var nvidiaKey: String
        get() = get("nvKey")
        set(v) = put("nvKey", v)
    var nvidiaModel: String
        get() = get("nvModel", NV_MODEL).let { if (it == "nvidia/nemotron-3-ultra") NV_MODEL else it }
        set(v) = put("nvModel", v)
    var rpm: Int
        get() = p.getInt("rpm", 38).coerceIn(1, 38)
        set(v) = p.edit().putInt("rpm", v.coerceIn(1, 38)).apply()
    /** gemini oder nvidia (= wie das Arbeiter-Modell); ältere Werte gelten als gemini */
    var chefMode: String
        get() = get("chefMode", "gemini").let { if (it == "nvidia") "nvidia" else "gemini" }
        set(v) = put("chefMode", v)
    var endControl: Boolean
        get() = p.getBoolean("endControl", true)
        set(v) = p.edit().putBoolean("endControl", v).apply()
    var nvAllowOthers: Boolean
        get() = p.getBoolean("nvAllowOthers", false)
        set(v) = p.edit().putBoolean("nvAllowOthers", v).apply()
    /** off = nie denken, fix = nur bei Planung und Korrektur, always = immer */
    var thinkMode: String
        get() = get("thinkMode", "off")
        set(v) = put("thinkMode", v)
    var c7Key: String
        get() = get("c7Key")
        set(v) = put("c7Key", v)
    var skillsJson: String
        get() = p.getString("skillsJson", "[]") ?: "[]"
        set(v) = p.edit().putString("skillsJson", v).apply()
    var skillsInit: Boolean
        get() = p.getBoolean("skillsInit", false)
        set(v) = p.edit().putBoolean("skillsInit", v).apply()
    var ownSkillOn: Boolean
        get() = p.getBoolean("ownSkillOn", true)
        set(v) = p.edit().putBoolean("ownSkillOn", v).apply()
    /** Korrekturen als SEARCH/REPLACE-Blöcke statt ganzer Datei (Standard: aus) */
    var patchMode: Boolean
        get() = p.getBoolean("patchMode", false)
        set(v) = p.edit().putBoolean("patchMode", v).apply()

    /** Einmalige Umstellung auf die neuen Standardwerte (Denkphase aus, 1 gleichzeitige Aufgabe). */
    fun migrate() {
        if (!p.getBoolean("mig3", false)) {
            if (thinkMode == "fix") thinkMode = "off"
            if (p.getInt("nvParallel", 1) == 2) nvParallel = 1
            p.edit().putBoolean("mig3", true).apply()
        }
        if (!p.getBoolean("mig4", false)) {
            if (nvidiaModel == "nvidia/nemotron-3-ultra-550b-a55b") nvidiaModel = NV_MODEL
            p.edit().putBoolean("mig4", true).apply()
        }
    }

    var nvParallel: Int
        get() = p.getInt("nvParallel", 1).coerceIn(1, 4)
        set(v) = p.edit().putInt("nvParallel", v.coerceIn(1, 4)).apply()
    var nvAuto: Boolean
        get() = p.getBoolean("nvAuto", true)
        set(v) = p.edit().putBoolean("nvAuto", v).apply()
    var gmRpm: Int
        get() = p.getInt("gmRpm", 6).coerceIn(1, 15)
        set(v) = p.edit().putInt("gmRpm", v.coerceIn(1, 15)).apply()
    var geminiKey1: String
        get() = get("gm1")
        set(v) = put("gm1", v)
    var geminiKey2: String
        get() = get("gm2")
        set(v) = put("gm2", v)
    var geminiModel: String
        get() = get("gmModel", "gemini-2.5-flash")
        set(v) = put("gmModel", v)
    var ghClientId: String
        get() = get("ghClient")
        set(v) = put("ghClient", v)
    var ghToken: String
        get() = get("ghToken")
        set(v) = put("ghToken", v)
    var ghUser: String
        get() = get("ghUser")
        set(v) = put("ghUser", v)
    var repoPublic: Boolean
        get() = p.getBoolean("repoPublic", true)
        set(v) = p.edit().putBoolean("repoPublic", v).apply()
}
