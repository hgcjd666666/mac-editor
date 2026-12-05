package io.github.hgcjd666666.maceditor.utils

import android.content.SharedPreferences

const val KEY_SEED = "macSeed"

fun seed(prefs: SharedPreferences?) = prefs?.getString(KEY_SEED, null).orEmpty()
enum class Toggle(val key: String, val def: Boolean) {
    OVERRIDE_STA("overrideSta", true),
    OVERRIDE_AP("overrideAp", false),
    USE_SEED("useSeed", true),
    FORCE_STA("forceSta", true),
    FORCE_AP("forceAp", false),
    FORCE_P2P("forceP2p", false);

    fun get(prefs: SharedPreferences?) = prefs?.getBoolean(key, def) ?: def
}
