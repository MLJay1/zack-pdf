package dev.pdfviewer

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlin.concurrent.thread

class SettingsActivity : FragmentActivity() {
    private lateinit var settings: Settings
    private lateinit var rows: ViewGroup

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        Settings.languageOverride(base)?.let(::applyOverrideConfiguration)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.settings)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        settings = Settings(this)
        rows = findViewById(R.id.rows)

        choice(
            R.string.language, listOf("", "en", "de"), { settings.language },
            { when (it) { "en" -> "English"; "de" -> "Deutsch"; else -> getString(R.string.same_as_phone) } },
        ) {
            settings.language = it
            if (!Settings.SYSTEM_LANGUAGES) recreate()
        }
        choice(R.string.theme, Settings.Theme.entries, { settings.theme }, { getString(it.label) }) { settings.theme = it }
        choice(R.string.dark_pages, Settings.DarkPages.entries, { settings.darkPages }, { getString(it.label) }) { settings.darkPages = it }
        switch(R.string.keep_screen_on, R.string.keep_screen_on_details, settings.keepScreenOn) { on, _ -> settings.keepScreenOn = on }
        switch(R.string.continue_reading, R.string.continue_reading_details, settings.continueReading) { on, _ -> settings.continueReading = on }
        switch(R.string.remember_recent, R.string.remember_recent_details, settings.recentFiles, ::setRecentFiles)
        row(getString(R.string.version, packageManager.getPackageInfo(packageName, 0).versionName), SOURCE.removePrefix("https://")).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SOURCE)))
            } catch (_: ActivityNotFoundException) {
                // No browser; the address is on screen.
            }
        }
    }

    private fun setRecentFiles(on: Boolean, undo: () -> Unit) {
        if (on) {
            settings.recentFiles = true
            return
        }
        val app = applicationContext
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.clear_recent)
            .setMessage(R.string.clear_recent_message)
            .setNegativeButton(android.R.string.cancel) { _, _ -> undo() }
            .setOnCancelListener { undo() }
            .setPositiveButton(R.string.turn_off) { _, _ ->
                settings.recentFiles = false
                thread(name = "clear-recent") { RecentFiles.clear(app) }
            }
            .show()
    }

    private fun row(title: String, details: String): View {
        val row = layoutInflater.inflate(R.layout.setting, rows, false)
        row.findViewById<TextView>(R.id.name).text = title
        row.findViewById<TextView>(R.id.details).text = details
        rows.addView(row)
        return row
    }

    private fun <T> choice(title: Int, options: List<T>, current: () -> T, label: (T) -> String, choose: (T) -> Unit) {
        val row = row(getString(title), label(current()))
        row.setOnClickListener {
            // Material's own list shows no radio buttons outside of an AppCompatActivity.
            val list = ArrayAdapter(this, android.R.layout.simple_list_item_single_choice, options.map(label))
            MaterialAlertDialogBuilder(this).setTitle(title)
                .setSingleChoiceItems(list, options.indexOf(current())) { dialog, i ->
                    dialog.dismiss()
                    if (options[i] == current()) return@setSingleChoiceItems
                    choose(options[i])
                    row.findViewById<TextView>(R.id.details).text = label(options[i])
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    /** [change] gets the new state and a way to switch back. */
    private fun switch(title: Int, details: Int, on: Boolean, change: (Boolean, () -> Unit) -> Unit) {
        val row = row(getString(title), getString(details))
        val switch = row.findViewById<MaterialSwitch>(R.id.toggle)
        switch.isVisible = true
        switch.isChecked = on
        row.setOnClickListener {
            switch.toggle()
            change(switch.isChecked) { switch.toggle() }
        }
    }

    private companion object {
        const val SOURCE = "https://github.com/MLJay1/zack-pdf"
    }
}
