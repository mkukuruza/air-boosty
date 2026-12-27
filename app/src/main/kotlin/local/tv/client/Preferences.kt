package local.tv.client

import android.content.SharedPreferences

internal enum class Scale(val label:String) {
    Fit("Вписать целиком"), Fill("Заполнить с обрезкой"), Stretch("Растянуть")
}

internal class Preferences(private val prefs:SharedPreferences) {
    var scale:Scale
        get() = Scale.entries.firstOrNull { it.name==prefs.getString("video_scale_mode","Fit") } ?: Scale.Fit
        set(value) { prefs.edit().putString("video_scale_mode",value.name).apply() }
    var external:Boolean
        get() = prefs.getBoolean("system_player",false)
        set(value) { prefs.edit().putBoolean("system_player",value).apply() }
    var dark:Boolean
        get() = prefs.getBoolean("dark_mode",true)
        set(value) { prefs.edit().putBoolean("dark_mode",value).apply() }
    var oldest:Boolean
        get() = prefs.getBoolean("feed_oldest_first",false)
        set(value) { prefs.edit().putBoolean("feed_oldest_first",value).apply() }
    var quality:Int
        get() = prefs.getString("preferred_video_quality",null)?.removePrefix("Q")?.removeSuffix("P")
            ?.toIntOrNull()?.takeIf { it in 144..4320 } ?: Int.MAX_VALUE
        set(value) {
            val edit=prefs.edit()
            if(value==Int.MAX_VALUE) edit.remove("preferred_video_quality")
            else edit.putString("preferred_video_quality","Q${value}P")
            edit.apply()
        }
}
