package jp.rin.auratabpanel

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

data class TabDef(val title: String, val url: String, val pauseBg: Boolean = false)

data class Preset(val name: String, val tabs: MutableList<TabDef>)

/** SharedPreferences-backed persistence of presets, last-opened preset and UA mode. */
class PresetStore(context: Context) {
    private val prefs = context.getSharedPreferences("auratabpanel", Context.MODE_PRIVATE)

    fun defaultPresets(): MutableList<Preset> = mutableListOf(
        Preset(
            DEFAULT_PRESET_NAME,
            mutableListOf(
                TabDef("Muse", "https://muse.ai"),
                TabDef("Claude", "https://claude.ai"),
                TabDef("X", "https://x.com")
            )
        )
    )

    fun loadPresets(): MutableList<Preset> {
        val raw = prefs.getString(KEY_PRESETS, null)
        if (raw == null) {
            val d = defaultPresets()
            savePresets(d)
            Log.i(TAG, "No stored presets; created default preset '$DEFAULT_PRESET_NAME'")
            return d
        }
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<Preset>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val tabs = mutableListOf<TabDef>()
                val ta = o.getJSONArray("tabs")
                for (j in 0 until ta.length()) {
                    val t = ta.getJSONObject(j)
                    tabs.add(TabDef(t.getString("title"), t.getString("url"), t.optBoolean("pause", false)))
                }
                list.add(Preset(o.getString("name"), tabs))
            }
            Log.i(TAG, "Loaded ${list.size} presets from storage")
            if (list.isEmpty()) defaultPresets().also { savePresets(it) } else list
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse presets; resetting to default", e)
            defaultPresets().also { savePresets(it) }
        }
    }

    fun savePresets(presets: List<Preset>) {
        val arr = JSONArray()
        presets.forEach { p ->
            val ta = JSONArray()
            p.tabs.forEach {
                ta.put(JSONObject().put("title", it.title).put("url", it.url).put("pause", it.pauseBg))
            }
            arr.put(JSONObject().put("name", p.name).put("tabs", ta))
        }
        prefs.edit().putString(KEY_PRESETS, arr.toString()).apply()
        Log.i(TAG, "Saved ${presets.size} presets")
    }

    var lastPresetName: String?
        get() = prefs.getString(KEY_LAST, null)
        set(v) {
            prefs.edit().putString(KEY_LAST, v).apply()
        }

    var desktopUa: Boolean
        get() = prefs.getBoolean(KEY_DESKTOP_UA, false)
        set(v) {
            prefs.edit().putBoolean(KEY_DESKTOP_UA, v).apply()
        }

    // Pages are dark by default; can be turned off in settings.
    var navBar: Boolean
        get() = prefs.getBoolean(KEY_NAV_BAR, true)
        set(v) {
            prefs.edit().putBoolean(KEY_NAV_BAR, v).apply()
        }

    // Current time (JST) shown at the right end of the nav bar.
    var navClock: Boolean
        get() = prefs.getBoolean(KEY_NAV_CLOCK, true)
        set(v) {
            prefs.edit().putBoolean(KEY_NAV_CLOCK, v).apply()
        }

    // Page text size in percent.
    // Flick back/forward: required stroke (% of page width) and time limit.
    var flickPercent: Int
        get() = prefs.getInt("flick_percent", 15)
        set(v) {
            prefs.edit().putInt("flick_percent", v).apply()
        }

    var flickMaxMs: Int
        get() = prefs.getInt("flick_max_ms", 500)
        set(v) {
            prefs.edit().putInt("flick_max_ms", v).apply()
        }

    var textZoom: Int
        get() = prefs.getInt(KEY_TEXT_ZOOM, 100)
        set(v) {
            prefs.edit().putInt(KEY_TEXT_ZOOM, v).apply()
        }

    var darkPages: Boolean
        get() = prefs.getBoolean(KEY_DARK_PAGES, true)
        set(v) {
            prefs.edit().putBoolean(KEY_DARK_PAGES, v).apply()
        }

    companion object {
        const val TAG = "AuraTab"
        const val DEFAULT_PRESET_NAME = "いつもの"
        private const val KEY_PRESETS = "presets_json"
        private const val KEY_LAST = "last_preset"
        private const val KEY_DESKTOP_UA = "desktop_ua"
        private const val KEY_DARK_PAGES = "dark_pages"
        private const val KEY_NAV_BAR = "nav_bar"
        private const val KEY_NAV_CLOCK = "nav_clock"
        private const val KEY_TEXT_ZOOM = "text_zoom"
    }
}
