package dev.pdfviewer

import android.app.LocaleManager
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/** What can be chosen on the settings screen. */
class Settings(private val context: Context) {
    enum class Theme(val label: Int, val mode: Int) {
        PHONE(R.string.same_as_phone, UiModeManager.MODE_NIGHT_AUTO),
        LIGHT(R.string.theme_light, UiModeManager.MODE_NIGHT_NO),
        DARK(R.string.theme_dark, UiModeManager.MODE_NIGHT_YES),
    }

    enum class DarkPages(val label: Int) { OFF(R.string.off), ON(R.string.on), WITH_THEME(R.string.dark_pages_with_theme) }

    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** A language code such as "en", or "" for the phone's language. */
    var language: String
        get() = if (SYSTEM_LANGUAGES) localeManager.applicationLocales[0]?.language.orEmpty() else prefs.getString(LANGUAGE, "")!!
        set(value) {
            if (SYSTEM_LANGUAGES) localeManager.applicationLocales = LocaleList.forLanguageTags(value)
            else prefs.edit().putString(LANGUAGE, value).apply()
        }

    private val localeManager get() = context.getSystemService(LocaleManager::class.java)

    /** Android remembers and applies this itself, but offers no way to ask for it. */
    var theme: Theme
        get() = choice("theme", Theme.PHONE)
        set(value) {
            prefs.edit().putString("theme", value.name).apply()
            context.getSystemService(UiModeManager::class.java).setApplicationNightMode(value.mode)
        }

    var darkPages: DarkPages
        // Up to version 0.3 this was only on or off.
        get() = choice("dark_pages_when", if (prefs.getBoolean("dark_pages", false)) DarkPages.ON else DarkPages.OFF)
        set(value) = prefs.edit().putString("dark_pages_when", value.name).apply()

    val darkPagesNow: Boolean
        get() = when (darkPages) {
            DarkPages.OFF -> false
            DarkPages.ON -> true
            DarkPages.WITH_THEME ->
                context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        }

    var keepScreenOn: Boolean
        get() = prefs.getBoolean("keep_screen_on", false)
        set(value) = prefs.edit().putBoolean("keep_screen_on", value).apply()

    var continueReading: Boolean
        get() = prefs.getBoolean("continue_reading", true)
        set(value) = prefs.edit().putBoolean("continue_reading", value).apply()

    var recentFiles: Boolean
        get() = prefs.getBoolean("recent_files", true)
        set(value) = prefs.edit().putBoolean("recent_files", value).apply()

    private inline fun <reified T : Enum<T>> choice(key: String, default: T): T {
        val name = prefs.getString(key, null)
        return enumValues<T>().firstOrNull { it.name == name } ?: default
    }

    companion object {
        private const val LANGUAGE = "language"

        /** Since Android 13 the system keeps a language per app; before that, activities have to apply it. */
        val SYSTEM_LANGUAGES = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

        /** For attachBaseContext: the chosen language, if the system doesn't take care of it. */
        fun languageOverride(base: Context): Configuration? {
            if (SYSTEM_LANGUAGES) return null
            val language = Settings(base).language
            val locale = if (language.isEmpty()) Resources.getSystem().configuration.locales[0] else Locale.forLanguageTag(language)
            Locale.setDefault(locale) // for dates
            return if (language.isEmpty()) null else Configuration().apply { setLocale(locale) }
        }
    }
}
