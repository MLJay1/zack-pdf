package dev.pdfviewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Log
import android.view.View
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking

/** What we know about a file before the full viewer has loaded it. */
class DocInfo(val name: String, val size: Long?, val key: String, val version: String?, val startPage: Int)

/** Shows the page the reader will land on straight away, while the full viewer is still starting. */
class FirstPage(
    context: Context,
    private val uri: Uri,
    private val renders: PageRenders,
    private val showPage: Boolean,
    private val onInfo: (DocInfo) -> Unit,
    private val onPage: (Bitmap, String) -> Unit,
) {
    private val app = context.applicationContext
    private val width = context.resources.displayMetrics.widthPixels
    private val main = Handler(Looper.getMainLooper())

    init {
        thread(name = "first-page", priority = Thread.MAX_PRIORITY) {
            val info = readInfo()
            renders.version = info.version
            main.post { onInfo(info) }
            if (!showPage) return@thread
            // Password-protected and damaged files end up here too; the full viewer deals with those.
            try {
                val (bitmap, cached) = runBlocking { renders.first(info.startPage, width) }
                bitmap.prepareToDraw()
                main.post { onPage(bitmap, if (cached) "cache" else "render") }
            } catch (e: Exception) {
                Log.i(MainActivity.TAG, "no_preview ${e.javaClass.simpleName}")
            }
        }
    }

    private fun readInfo(): DocInfo {
        var name = uri.lastPathSegment ?: "PDF"
        var size: String? = null
        var modified: String? = null
        try {
            app.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    fun col(column: String) = c.getColumnIndex(column).takeIf { it >= 0 }?.let(c::getString)
                    col(OpenableColumns.DISPLAY_NAME)?.let { name = it }
                    size = col(OpenableColumns.SIZE)
                    modified = col("last_modified") ?: col("date_modified")
                }
            }
        } catch (e: Exception) {
            Log.i(MainActivity.TAG, "no_info ${e.javaClass.simpleName}")
        }
        if (uri.authority == RecentFiles.AUTHORITY) modified = uri.path // our own copies never change
        // Other apps hand out a new link every time, so files are recognised by name and size.
        val key = "$name|$size"
        return DocInfo(name, size?.toLongOrNull(), key, if (size != null && modified != null) "$key|$modified" else null, ReadingPosition.get(app, key))
    }
}

/** Shows the early page at the exact spot where the full viewer will put it. */
class FirstPageView(context: Context, private val background: Int) : View(context) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun setColors(filter: ColorFilter?) {
        paint.colorFilter = filter
        invalidate()
    }

    var bitmap: Bitmap? = null
        set(value) {
            field = value
            invalidate()
        }

    /** Kept free for the toolbar. */
    var topSpace = 0
        set(value) {
            field = value
            invalidate()
        }

    /** Where the page starts, if not right below the toolbar. */
    var pageTop: Float? = null
        set(value) {
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val page = bitmap ?: return
        canvas.drawColor(background)
        val scale = width.toFloat() / page.width
        canvas.translate(0f, pageTop ?: topSpace.toFloat())
        canvas.scale(scale, scale)
        canvas.drawBitmap(page, 0f, 0f, paint)
    }
}

/** Remembers the last page per file. */
object ReadingPosition {
    private const val MAX_FILES = 300
    private fun prefs(context: Context) = context.getSharedPreferences("reading_position", Context.MODE_PRIVATE)

    fun get(context: Context, key: String) = if (Settings(context).continueReading) prefs(context).getInt(key, 0) else 0

    fun set(context: Context, key: String, page: Int) {
        val prefs = prefs(context)
        val edit = prefs.edit()
        if (page > 0) edit.putInt(key, page) else edit.remove(key)
        prefs.all.keys.drop(MAX_FILES).filter { it != key }.forEach(edit::remove)
        edit.apply()
    }
}
