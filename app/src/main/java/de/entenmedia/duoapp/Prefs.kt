package de.entenmedia.duoapp

import android.content.Context

/** Einstellungen, privat im App-Speicher abgelegt. */
private const val NV_MODEL = "nvidia/nemotron-3-ultra-550b-a55b"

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
    var orKey: String
        get() = get("orKey")
        set(v) = put("orKey", v)
    var orModel: String
        get() = get("orModel", "prime-intellect/intellect-4:free")
        set(v) = put("orModel", v)
    /** intellect = INTELLECT-4 über OpenRouter, gemini, nvidia = wie Arbeiter-Modell */
    var chefMode: String
        get() = get("chefMode", "intellect")
        set(v) = put("chefMode", v)
    var endControl: Boolean
        get() = p.getBoolean("endControl", true)
        set(v) = p.edit().putBoolean("endControl", v).apply()
    var nvParallel: Int
        get() = p.getInt("nvParallel", 2).coerceIn(1, 4)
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
