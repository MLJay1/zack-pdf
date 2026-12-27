package dev.pdfviewer

import android.app.Activity
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.OutputStream
import kotlin.concurrent.thread

const val PDF = "application/pdf"

fun Activity.sharePdf(uri: Uri) {
    val send = Intent(Intent.ACTION_SEND).setType(PDF).putExtra(Intent.EXTRA_STREAM, uri).passOn(uri)
    startActivity(Intent.createChooser(send, null))
}

fun Activity.openPdfWith(uri: Uri) {
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, PDF).passOn(uri)
    startActivity(
        Intent.createChooser(view, getString(R.string.open_with))
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(this, MainActivity::class.java))),
    )
}

/** Lets the receiving app read the file even though it belongs to a third app. */
private fun Intent.passOn(uri: Uri) = apply {
    clipData = ClipData.newRawUri(null, uri)
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

fun Activity.savePdfCopy(from: Uri, to: Uri) = saveTo(to) { out ->
    requireNotNull(contentResolver.openInputStream(from)).use { it.copyTo(out) }
}

/** Saves only [pages] (0-based) as a new PDF. */
fun Activity.savePages(renders: PageRenders, pages: List<Int>, to: Uri) = saveTo(to) { out ->
    renders.structure { it.writePages(pages, out) }
}

private fun Activity.saveTo(to: Uri, write: (OutputStream) -> Unit) {
    val app = applicationContext
    val strings = resources // in the chosen language
    thread(name = "save") {
        val message = try {
            requireNotNull(app.contentResolver.openOutputStream(to, "wt")).use(write)
            R.string.saved
        } catch (e: Exception) {
            Log.w(MainActivity.TAG, "save_failed", e)
            if (e is PdfFile.Unsupported) R.string.pages_unsupported else R.string.save_failed
        }
        app.mainExecutor.execute { Toast.makeText(app, strings.getText(message), Toast.LENGTH_SHORT).show() }
    }
}

/** Shares only [pages] (0-based) as a new PDF called [name]. */
fun Activity.sharePages(renders: PageRenders, pages: List<Int>, name: String) {
    val app = applicationContext
    val strings = resources // in the chosen language
    thread(name = "share") {
        try {
            val dir = File(app.cacheDir, "shared")
            // The receiving app may take a while to read a file, so only old ones are cleared.
            dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 86_400_000 }?.forEach { it.deleteRecursively() }
            val file = File(File(dir, System.nanoTime().toString()).apply { mkdirs() }, name)
            file.outputStream().use { out -> renders.structure { it.writePages(pages, out) } }
            val uri = FileProvider.getUriForFile(app, RecentFiles.AUTHORITY, file)
            runOnUiThread { if (!isFinishing) sharePdf(uri) }
        } catch (e: Exception) {
            Log.w(MainActivity.TAG, "share_failed", e)
            val message = if (e is PdfFile.Unsupported) R.string.pages_unsupported else R.string.save_failed
            app.mainExecutor.execute { Toast.makeText(app, strings.getText(message), Toast.LENGTH_SHORT).show() }
        }
    }
}

fun Activity.printPdf(uri: Uri, name: String) {
    val resolver = applicationContext.contentResolver
    getSystemService(PrintManager::class.java).print(
        name,
        object : PrintDocumentAdapter() {
            override fun onLayout(old: PrintAttributes?, new: PrintAttributes, cancel: CancellationSignal, callback: LayoutResultCallback, extras: Bundle?) {
                if (cancel.isCanceled) return callback.onLayoutCancelled()
                val info = PrintDocumentInfo.Builder(name).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).build()
                callback.onLayoutFinished(info, old != new)
            }

            override fun onWrite(pages: Array<PageRange>, out: ParcelFileDescriptor, cancel: CancellationSignal, callback: WriteResultCallback) {
                thread(name = "print") {
                    try {
                        requireNotNull(resolver.openInputStream(uri)).use { input ->
                            ParcelFileDescriptor.AutoCloseOutputStream(out).use { input.copyTo(it) }
                        }
                        callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                    } catch (e: Exception) {
                        callback.onWriteFailed(e.message)
                    }
                }
            }
        },
        null,
    )
}
