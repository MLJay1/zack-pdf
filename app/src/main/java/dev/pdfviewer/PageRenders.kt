package dev.pdfviewer

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import android.util.Size
import java.io.File
import java.io.FileInputStream
import java.lang.ref.SoftReference
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/**
 * Draws the pages of one file. Requests nobody waits for any more (pages flown past while scrolling)
 * are dropped before they are drawn. Two workers share the queue: our own PdfRenderer and, once it is
 * attached, the library's background service. Finished pages are kept in memory, slow ones on disk too.
 */
class PageRenders(context: Context, private val uri: Uri) {
    private class Request(val page: Int, val width: Int, val height: Int?, val region: Rect?) {
        val result = CompletableDeferred<Bitmap>()
        var waiting = 0
        var localFailed = false
    }

    private val app = context.applicationContext
    private val screenWidth = context.resources.displayMetrics.widthPixels
    private val screenHeight = context.resources.displayMetrics.heightPixels
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val localThread = Executors.newSingleThreadExecutor { Thread(it, "page-render") }.asCoroutineDispatcher()

    private val lock = Any()
    private val queue = ArrayList<Request>()
    private val running = ArrayList<Request>()
    private val localWake = Channel<Unit>(Channel.CONFLATED)
    private val serviceWake = Channel<Unit>(Channel.CONFLATED)
    private var ahead = emptyList<Int>()
    private var aheadOf: Bitmap? = null
    private var releaseNow = false
    private var releaseServiceNow = false

    private val memory = object : LruCache<Int, Bitmap>(memoryBudget()) {
        override fun sizeOf(key: Int, value: Bitmap) = value.allocationByteCount
    }

    /** Identifies this exact version of the file on disk; null if the file can't be recognised again. */
    @Volatile var version: String? = null
    @Volatile var readDisk = true

    /** Set once the file opened without a password. Protected files are never written to disk. */
    @Volatile private var mayStore = false
    @Volatile private var serviceAttached = false

    /** Width and height of every page, one after the other, once they are known. */
    @Volatile var pageSizes: IntArray? = null
        private set
    private var structure = SoftReference<PdfFile>(null)
    private val structureLock = Any()

    private val trim = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) = shrink()
        @Deprecated("Deprecated in Java") override fun onLowMemory() = shrink()
        override fun onConfigurationChanged(newConfig: Configuration) = Unit
    }

    init {
        app.registerComponentCallbacks(trim)
        scope.launch(localThread) { localWorker() }
    }

    /** The app was left, or memory is short. */
    private fun shrink() {
        memory.evictAll()
        synchronized(lock) { ahead = emptyList(); aheadOf = null; releaseNow = true; releaseServiceNow = true }
        wake()
    }

    private fun memoryBudget(): Int {
        val info = ActivityManager.MemoryInfo()
        app.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        return (info.totalMem / 48).coerceIn(48L shl 20, 160L shl 20).toInt()
    }

    /** The page at screen width, from the cache if possible. Second value: whether it came from the cache. */
    suspend fun first(page: Int, width: Int): Pair<Bitmap, Boolean> =
        cached(page, width, width)?.let { it to true } ?: (await(Request(page, width, null, null)) to false)

    suspend fun full(page: Int, size: Size): Bitmap =
        // A sharper copy from another zoom level does fine as well.
        cached(page, size.width, size.width * 2) ?: drawn { Request(page, size.width, size.height, null) }

    suspend fun tile(page: Int, pageSize: Size, region: Rect): Bitmap =
        drawn { Request(page, pageSize.width, pageSize.height, region) }

    /** For the library, which leaves a page blank on [IllegalStateException] but crashes on others. */
    private suspend fun drawn(request: () -> Request): Bitmap = try {
        try {
            await(request())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            await(request()) // may have joined the early page, which can't fall back to the service
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw IllegalStateException("page not drawn", e)
    }

    /** The library's background service. It may keep the last page open until [release]. */
    interface Service {
        suspend fun render(page: Int, size: Size, region: Rect?): Bitmap
        fun release()
    }

    /** Adds the library's service as second worker. */
    fun attachService(service: Service) {
        serviceAttached = true
        scope.launch { serviceWorker(service) }
        scope.launch(Dispatchers.IO) { readPageSizes() }
    }

    /**
     * Runs [block] on the file's structure (page tree, contents, form fields). Blocks, so not for the main thread.
     * Throws if the file can't be read that way.
     */
    fun <T> structure(repair: Boolean = true, block: (PdfFile) -> T): T = synchronized(structureLock) {
        val file = structure.get() ?: requireNotNull(app.contentResolver.openFileDescriptor(uri, "r")).use { fd ->
            FileInputStream(fd.fileDescriptor).channel.use { PdfFile(it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()), repair) }
        }.also { structure = SoftReference(it) }
        block(file)
    }

    /** Asking the service for the size of every page costs it a full page load each. */
    private fun readPageSizes() {
        try {
            val began = SystemClock.uptimeMillis()
            pageSizes = structure(repair = false) { file ->
                IntArray(file.pages.size * 2).also { out ->
                    for (page in file.pages.indices) {
                        val (width, height) = file.pageSize(page) ?: (0 to 0)
                        out[page * 2] = width
                        out[page * 2 + 1] = height
                    }
                }
            }
            Log.i(MainActivity.TAG, "page_sizes ms=${SystemClock.uptimeMillis() - began}")
        } catch (e: Exception) {
            Log.i(MainActivity.TAG, "no_structure ${e.javaClass.simpleName}")
        } catch (e: StackOverflowError) {
            Log.i(MainActivity.TAG, "no_structure too deep")
        }
    }

    fun closeIfUnused() {
        if (!serviceAttached) close()
    }

    fun close() {
        app.unregisterComponentCallbacks(trim)
        scope.cancel()
        synchronized(lock) { queue.toList().also { queue.clear() } }.forEach { it.result.cancel() }
        localThread.executor.execute { localThread.close() }
    }

    private fun wake() {
        localWake.trySend(Unit)
        serviceWake.trySend(Unit)
    }

    private suspend fun await(wanted: Request): Bitmap {
        val request = synchronized(lock) {
            val same = (running + queue).firstOrNull {
                it.page == wanted.page && it.region == wanted.region && abs(it.width - wanted.width) <= ROUNDING
            }
            (same ?: wanted.also { queue += it }).also { it.waiting++ }
        }
        wake()
        try {
            return request.result.await()
        } finally {
            synchronized(lock) { if (--request.waiting == 0) queue.remove(request) }
        }
    }

    /** Whole pages come before zoomed-in detail; otherwise first come, first served. */
    private fun take(local: Boolean): Request? = synchronized(lock) {
        val usable = queue.filter { local || (it.height != null) }.filterNot { local && it.localFailed }
        (usable.firstOrNull { it.region == null } ?: usable.firstOrNull())?.also { queue.remove(it); running += it }
    }

    private suspend fun serviceWorker(service: Service) {
        var keepFor = 0L
        while (true) {
            if (!waitForWork(serviceWake, keepFor) || synchronized(lock) { releaseServiceNow.also { releaseServiceNow = false } }) {
                service.release()
                keepFor = 0
            }
            while (true) {
                val request = take(local = false) ?: break
                finish(request) { service.render(request.page, Size(request.width, request.height!!), request.region) }
                keepFor = keepOpenFor(request)
            }
        }
    }

    /**
     * An open page holds its fully decoded images, easily 60 MB for a scan. It is only worth keeping
     * while more pieces of it may be needed, that is while zoomed in.
     */
    private fun keepOpenFor(request: Request) = if (request.region != null) 15_000L else 700L

    /** Returns false if nothing happened for [timeout] ms (0: wait for ever). */
    private suspend fun waitForWork(wake: Channel<Unit>, timeout: Long): Boolean =
        if (timeout == 0L) { wake.receive(); true } else withTimeoutOrNull(timeout) { wake.receive() } != null

    private suspend fun localWorker() {
        val renderer = try {
            PdfRenderer(requireNotNull(app.contentResolver.openFileDescriptor(uri, "r")))
        } catch (e: Exception) {
            // Password-protected or damaged: leave everything to the library.
            Log.i(MainActivity.TAG, "no_local_renderer ${e.javaClass.simpleName}")
            synchronized(lock) { queue.filter { it.height == null }.also(queue::removeAll) }.forEach { it.result.completeExceptionally(e) }
            wake()
            return
        }
        mayStore = true
        var open: PdfRenderer.Page? = null
        fun page(number: Int): PdfRenderer.Page {
            open?.let { if (it.index == number) return it else it.close() }
            open = null
            return renderer.openPage(number).also { open = it }
        }
        var keepFor = 0L
        try {
            while (true) {
                if (!waitForWork(localWake, keepFor) || synchronized(lock) { releaseNow.also { releaseNow = false } }) {
                    open?.close()
                    open = null
                    keepFor = 0
                }
                while (true) {
                    val request = take(local = true)
                    if (request != null) {
                        keepFor = keepOpenFor(request)
                        finish(request, local = true) {
                            draw(page(request.page.coerceIn(0, renderer.pageCount - 1)), request.width, request.height, request.region)
                        }
                    } else if (!drawAhead(::page, renderer.pageCount)) {
                        break
                    } else if (keepFor == 0L) {
                        keepFor = 700
                    }
                    yield()
                }
            }
        } finally {
            open?.close()
            renderer.close()
        }
    }

    private suspend fun finish(request: Request, local: Boolean = false, render: suspend () -> Bitmap) {
        val began = SystemClock.uptimeMillis()
        try {
            val bitmap = render()
            val took = SystemClock.uptimeMillis() - began
            val whole = request.region == null && (request.height != null || bitmap.height < screenHeight)
            if (whole) memory.put(request.page, bitmap)
            request.result.complete(bitmap)
            if (whole && took > SLOW_MS) {
                scope.launch(Dispatchers.IO) { store(request.page, bitmap) }
                planAhead(request.page, bitmap)
            }
        } catch (e: CancellationException) {
            request.result.completeExceptionally(e)
            throw e
        } catch (e: Exception) {
            if (local && serviceAttached && request.height != null) {
                request.localFailed = true
                synchronized(lock) { queue += request }
                wake()
            } else {
                request.result.completeExceptionally(e)
            }
        } finally {
            synchronized(lock) { running.remove(request) }
        }
    }

    /** Only for files that are slow to draw: get the neighbouring pages ready while nothing else is waiting. */
    private fun planAhead(page: Int, bitmap: Bitmap) {
        synchronized(lock) {
            aheadOf = bitmap
            ahead = listOf(page + 1, page + 2, page - 1)
        }
        wake()
    }

    /** Returns false when there is nothing to do. */
    private suspend fun drawAhead(open: (Int) -> PdfRenderer.Page, pageCount: Int): Boolean {
        val (page, model) = synchronized(lock) {
            val next = ahead.firstOrNull() ?: return false
            ahead = ahead.drop(1)
            next to (aheadOf ?: return false)
        }
        if (page !in 0 until pageCount || cached(page, model.width, model.width * 2) != null) return true
        try {
            val bitmap = draw(open(page), model.width, null, null)
            if (bitmap.height < screenHeight) {
                memory.put(page, bitmap)
                scope.launch(Dispatchers.IO) { store(page, bitmap) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i(MainActivity.TAG, "ahead_failed ${e.javaClass.simpleName}")
        }
        return true
    }

    private fun draw(page: PdfRenderer.Page, width: Int, height: Int?, region: Rect?): Bitmap {
        val scale = width.toFloat() / page.width
        val full = height ?: (page.height * scale).roundToInt().coerceIn(1, screenHeight)
        val bitmap = Bitmap.createBitmap(region?.width() ?: width, region?.height() ?: full, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        val matrix = Matrix().apply {
            setScale(scale, if (height != null) height.toFloat() / page.height else scale)
            if (region != null) postTranslate(-region.left.toFloat(), -region.top.toFloat())
        }
        page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        return bitmap
    }

    private suspend fun cached(page: Int, minWidth: Int, maxWidth: Int): Bitmap? {
        memory.get(page)?.let { if (it.width in minWidth - ROUNDING..maxWidth + ROUNDING) return it }
        val file = file(page, screenWidth)?.takeIf { screenWidth in minWidth - ROUNDING..maxWidth + ROUNDING } ?: return null
        if (!readDisk) return null
        return withContext(Dispatchers.IO) {
            if (!file.exists()) return@withContext null
            BitmapFactory.decodeFile(file.path)?.also {
                file.setLastModified(System.currentTimeMillis())
                memory.put(page, it)
            }
        }
    }

    private fun file(page: Int, width: Int): File? {
        val id = "${version ?: return null}|$page|$width"
        val hash = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(File(app.cacheDir, "pages"), "$hash.jpg")
    }

    private fun store(page: Int, bitmap: Bitmap) {
        // Only the normal, unzoomed size: that is what reopening and scrolling need.
        if (!mayStore || abs(bitmap.width - screenWidth) > ROUNDING) return
        val file = file(page, screenWidth) ?: return
        try {
            val dir = requireNotNull(file.parentFile).apply { mkdirs() }
            val tmp = File(dir, "${file.name}.${System.nanoTime()}.tmp")
            tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            tmp.renameTo(file)
            synchronized(DISK_LOCK) {
                var total = 0L
                dir.listFiles()?.sortedByDescending { it.lastModified() }?.forEach {
                    total += it.length()
                    if (total > DISK_BUDGET) it.delete()
                }
            }
        } catch (e: Exception) {
            Log.i(MainActivity.TAG, "store_failed ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val SLOW_MS = 80
        const val ROUNDING = 2
        const val DISK_BUDGET = 100L shl 20
        val DISK_LOCK = Any()
    }
}
