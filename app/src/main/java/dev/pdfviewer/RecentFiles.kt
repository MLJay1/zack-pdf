package dev.pdfviewer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * The files on the start screen. Most apps lend a file only until it is closed again, so of those
 * a copy is kept in the app's cache, where nobody else can read it and Android may clear it any time.
 */
object RecentFiles {
    const val AUTHORITY = "dev.pdfviewer.files"
    private const val MAX_FILES = 20
    private const val MAX_COPY = 25L shl 20
    private const val MAX_COPIES = 100L shl 20

    class Item(val name: String, val key: String, val uri: Uri, val opened: Long, val copy: String?)

    private fun prefs(context: Context) = context.getSharedPreferences("recent_files", Context.MODE_PRIVATE)
    private fun copies(context: Context) = File(context.cacheDir, "recent")

    @Synchronized fun list(context: Context): List<Item> {
        val stored = JSONArray(prefs(context).getString("files", "[]"))
        return (0 until stored.length()).map(stored::getJSONObject).map {
            Item(it.getString("name"), it.getString("key"), Uri.parse(it.getString("uri")), it.getLong("opened"), it.optString("copy").ifEmpty { null })
        }.filter { it.copy == null || File(copies(context), it.copy).exists() }
    }

    private fun save(context: Context, items: List<Item>) {
        val out = JSONArray()
        items.forEach {
            out.put(JSONObject().put("name", it.name).put("key", it.key).put("uri", it.uri.toString()).put("opened", it.opened).put("copy", it.copy))
        }
        prefs(context).edit().putString("files", out.toString()).apply()
    }

    /** Called off the main thread once a file has opened fine. */
    @Synchronized fun add(context: Context, uri: Uri, info: DocInfo) {
        if (!Settings(context).recentFiles) return
        val old = list(context)
        val known = old.firstOrNull { it.key == info.key }
        val item = try {
            when {
                known != null && (known.copy == null || uri.authority == AUTHORITY) -> known.at(System.currentTimeMillis())
                keepAccess(context, uri) -> Item(info.name, info.key, uri, System.currentTimeMillis(), null)
                else -> copy(context, uri, info) ?: return
            }
        } catch (e: Exception) {
            Log.i(MainActivity.TAG, "not_recent ${e.javaClass.simpleName}")
            return
        }
        var copied = 0L
        val items = (listOf(item) + old.filter { it.key != info.key }).take(MAX_FILES).filter {
            if (it.copy != null) copied += File(copies(context), it.copy).walk().sumOf(File::length)
            copied <= MAX_COPIES
        }
        clean(context, old, items)
        save(context, items)
    }

    @Synchronized fun remove(context: Context, item: Item) {
        val old = list(context)
        val items = old.filter { it.key != item.key }
        clean(context, old, items)
        save(context, items)
    }

    @Synchronized fun clear(context: Context) {
        clean(context, list(context), emptyList())
        save(context, emptyList())
    }

    private fun Item.at(time: Long) = Item(name, key, uri, time, copy)

    /** Works for files chosen with the system's file picker. */
    private fun keepAccess(context: Context, uri: Uri) = try {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        true
    } catch (e: SecurityException) {
        false
    }

    private fun copy(context: Context, uri: Uri, info: DocInfo): Item? {
        if (info.size == null || info.size > MAX_COPY) return null
        val id = System.currentTimeMillis().toString(36)
        val file = File(File(copies(context), id).apply { mkdirs() }, info.name.replace('/', '_'))
        try {
            requireNotNull(context.contentResolver.openInputStream(uri)).use { input -> file.outputStream().use { input.copyTo(it) } }
        } catch (e: Exception) {
            file.parentFile?.deleteRecursively()
            throw e
        }
        return Item(info.name, info.key, FileProvider.getUriForFile(context, AUTHORITY, file), System.currentTimeMillis(), id)
    }

    private fun clean(context: Context, old: List<Item>, now: List<Item>) {
        val keep = now.mapNotNullTo(HashSet()) { it.copy }
        copies(context).listFiles()?.filter { it.name !in keep }?.forEach { it.deleteRecursively() }
        val used = now.mapTo(HashSet()) { it.uri }
        old.filter { it.copy == null && it.uri !in used }.forEach {
            try {
                context.contentResolver.releasePersistableUriPermission(it.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
            }
        }
    }
}

/** Fills the start screen. */
fun Activity.showRecentFiles(home: View, open: (Uri) -> Unit) {
    val items = RecentFiles.list(this)
    val list = home.findViewById<ListView>(R.id.recent)
    list.isVisible = items.isNotEmpty()
    home.findViewById<View>(R.id.recent_title).isVisible = items.isNotEmpty()
    home.findViewById<View>(R.id.logo).isVisible = items.isEmpty()
    list.adapter = object : ArrayAdapter<RecentFiles.Item>(this, R.layout.recent_file, R.id.name, items) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: layoutInflater.inflate(R.layout.recent_file, parent, false)
            val item = items[position]
            val page = ReadingPosition.get(context, item.key)
            val time = DateUtils.getRelativeTimeSpanString(item.opened, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            view.findViewById<TextView>(R.id.name).text = item.name
            view.findViewById<TextView>(R.id.details).text = if (page > 0) getString(R.string.recent_page, page + 1, time) else time
            return view
        }
    }
    list.setOnItemClickListener { _, _, position, _ -> open(items[position].uri) }
    list.setOnItemLongClickListener { _, _, position, _ ->
        MaterialAlertDialogBuilder(this)
            .setTitle(items[position].name)
            .setMessage(R.string.remove_recent_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.remove) { _, _ ->
                RecentFiles.remove(this, items[position])
                showRecentFiles(home, open)
            }
            .show()
        true
    }
}
