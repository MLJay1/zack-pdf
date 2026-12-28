package dev.pdfviewer

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewStub
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.commitNow
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.color.MaterialColors
import kotlin.concurrent.thread
import kotlin.math.hypot

class MainActivity : FragmentActivity() {
    private lateinit var toolbar: MaterialToolbar
    private lateinit var bar: View
    private lateinit var content: FrameLayout
    private var home: View? = null
    private var preview: FirstPageView? = null
    var renders: PageRenders? = null
        private set
    private var uri: Uri? = null
    private var info: DocInfo? = null
    private var startedAt = 0L
    private var startKind = ""
    private var previewShown = false
    private var pagesToSave: List<Int>? = null
    private var fullscreen = false
    private var topSpace = 0
    private var bottomSpace = 0
    private var keyboard = 0
    private val settings by lazy { Settings(this) }
    private var language = ""
    private var darkPages = false
    private var pageLabelPending = false

    // The last touch, to tell taps from everything else.
    private var downX = 0f
    private var downY = 0f
    private var downWhileResting = false
    private var tappedAt = 0L

    private val viewer get() = supportFragmentManager.findFragmentById(R.id.pdf_container) as? ViewerFragment

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) openFile(picked)
    }
    private val saver = registerForActivityResult(ActivityResultContracts.CreateDocument(PDF)) { target ->
        val source = uri
        val pages = pagesToSave
        pagesToSave = null
        if (target == null || source == null) return@registerForActivityResult
        if (pages == null) savePdfCopy(source, target) else savePages(renders ?: return@registerForActivityResult, pages, target)
    }
    private val closeSearch = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            isEnabled = false
            val v = viewer
            if (v != null && v.isTextSearchActive) v.isTextSearchActive = false else onBackPressedDispatcher.onBackPressed()
        }
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        Settings.languageOverride(base)?.let(::applyOverrideConfiguration)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val cold = !processUsed
        processUsed = true
        startedAt = if (cold) Process.getStartUptimeMillis() else SystemClock.uptimeMillis()
        startKind = if (cold) "cold" else "warm"
        mark("activity_create")
        uri = intent.data
        // Started before any of our own UI exists, so drawing the page overlaps with building it.
        uri?.let {
            val pages = PageRenders(this, it)
            pages.readDisk = !intent.getBooleanExtra("bench_no_cache", false)
            if (!intent.getBooleanExtra("bench_stock", false)) renders = pages
            FirstPage(this, it, pages, savedInstanceState == null, ::onInfo, ::onPreview)
        }

        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        if (!Settings.SYSTEM_LANGUAGES) language = settings.language
        toolbar = findViewById(R.id.toolbar)
        bar = findViewById(R.id.bar)
        content = findViewById(R.id.content)
        pagesToSave = savedInstanceState?.getIntArray(PAGES_TO_SAVE)?.toList()
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            // The same with and without the system bars, so that fullscreen doesn't move the page.
            val bars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, 0, bars.right, 0)
            bar.setPadding(0, bars.top, 0, 0)
            topSpace = bars.top + toolbar.layoutParams.height
            bottomSpace = bars.bottom
            if (uri == null) content.setPadding(0, topSpace, 0, bottomSpace)
            preview?.topSpace = topSpace
            keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            viewer?.setSpace(topSpace, bottomSpace, keyboard)
            insets
        }
        onBackPressedDispatcher.addCallback(this, closeSearch)

        val doc = uri
        if (doc == null) {
            toolbar.inflateMenu(R.menu.home)
            toolbar.setOnMenuItemClickListener { openSettings() }
            home = findViewById<ViewStub>(R.id.home).inflate().also {
                it.findViewById<View>(R.id.open).setOnClickListener { picker.launch(arrayOf(PDF)) }
            }
            return
        }
        darkPages = settings.darkPagesNow
        content.setBackgroundColor(gapColor)
        if (savedInstanceState == null) {
            preview = FirstPageView(this, gapColor).also {
                if (darkPages) it.setColors(DARK)
                content.addView(it, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
            val fragment = ViewerFragment()
            supportFragmentManager.commitNow { replace(R.id.pdf_container, fragment) }
            fragment.documentUri = doc
        }
        mark("viewer_created")
        toolbar.inflateMenu(R.menu.viewer)
        toolbar.menu.findItem(R.id.dark_pages).isChecked = darkPages
        toolbar.setOnMenuItemClickListener { item -> onAction(item.itemId, doc) }
        // The file name and page number are one big button.
        toolbar.setOnClickListener { goToPage() }
    }

    override fun onStart() {
        super.onStart()
        if (!Settings.SYSTEM_LANGUAGES && settings.language != language) return recreate()
        if (uri != null) applySettings()
        home?.let { showRecentFiles(it, ::openFile) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putIntArray(PAGES_TO_SAVE, pagesToSave?.toIntArray())
    }

    /** What shows around the pages. */
    private val gapColor get() =
        if (darkPages) Color.BLACK else MaterialColors.getColor(content, com.google.android.material.R.attr.colorSurface)

    /** Also picks up what was changed on the settings screen in between. */
    private fun applySettings() {
        if (settings.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (settings.darkPagesNow == darkPages) return
        darkPages = !darkPages
        toolbar.menu.findItem(R.id.dark_pages).isChecked = darkPages
        viewer?.setColors(if (darkPages) DARK else null)
        content.setBackgroundColor(gapColor)
    }

    private fun openSettings(): Boolean {
        startActivity(Intent(this, SettingsActivity::class.java))
        return true
    }

    private fun openFile(file: Uri) {
        startActivity(Intent(Intent.ACTION_VIEW, file, this, MainActivity::class.java).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun onAction(id: Int, doc: Uri): Boolean {
        when (id) {
            R.id.search -> viewer?.let { it.isTextSearchActive = true; closeSearch.isEnabled = true }
            R.id.share -> sharePdf(doc)
            R.id.open_with -> openPdfWith(doc)
            R.id.print -> printPdf(doc, info?.name ?: getString(R.string.app_name))
            R.id.save_copy -> saver.launch(info?.name ?: "document.pdf")
            R.id.go_to_page -> goToPage()
            R.id.contents -> openContents()
            R.id.some_pages -> somePages()
            R.id.dark_pages -> {
                settings.darkPages = if (darkPages) Settings.DarkPages.OFF else Settings.DarkPages.ON
                applySettings()
            }
            R.id.settings -> openSettings()
            else -> return false
        }
        return true
    }

    private fun goToPage() {
        val v = viewer ?: return
        askPage(v.currentPage ?: return, v.pageCount) { v.jumpTo(it) }
    }

    /** Reads something from the file's structure, then continues on the main thread. */
    private fun <T : Any> withStructure(read: (PdfFile) -> T?, then: (T) -> Unit) {
        val source = renders ?: return
        thread(name = "structure") {
            val result = try {
                source.structure(block = read)
            } catch (e: Exception) {
                Log.i(TAG, "structure_failed ${e.javaClass.simpleName}")
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (result != null) then(result) else Toast.makeText(this, R.string.pages_unsupported, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openContents() = withStructure(PdfFile::outline) { items ->
        val v = viewer ?: return@withStructure
        showContents(items, v.currentPage ?: 0) { v.jumpTo(it) }
    }

    private fun somePages() = withStructure({ if (it.isProtected) null else it.pages.size }) { count ->
        val source = renders ?: return@withStructure
        val fileName = { pages: List<Int> ->
            getString(R.string.pages_of, (info?.name ?: "PDF").removeSuffix(".pdf").take(80), PdfFile.formatPages(pages).take(40))
        }
        askPages(
            viewer?.currentPage ?: 0, count,
            share = { sharePages(source, it, fileName(it)) },
            save = { pagesToSave = it; saver.launch(fileName(it)) },
        )
    }

    // ---- Page number in the toolbar ----

    fun onScrolled() {
        if (pageLabelPending) return
        pageLabelPending = true
        // Not on every frame: changing the text makes the toolbar measure itself again.
        toolbar.postDelayed({ pageLabelPending = false; showPageNumber() }, 100)
    }

    private fun showPageNumber() {
        val v = viewer ?: return
        val label = getString(R.string.page_of, (v.currentPage ?: return) + 1, v.pageCount)
        if (toolbar.subtitle != label) toolbar.subtitle = label
    }

    // ---- Fullscreen ----

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val area = Rect().also { content.getGlobalVisibleRect(it) }
                downX = event.x
                downY = event.y
                tappedAt = 0
                if (!fullscreen) area.top = topSpace
                downWhileResting = area.contains(event.x.toInt(), event.y.toInt()) && viewer?.isResting == true
            }
            MotionEvent.ACTION_UP -> {
                val still = hypot(event.x - downX, event.y - downY) < ViewConfiguration.get(this).scaledTouchSlop
                if (downWhileResting && still && event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()) {
                    tappedAt = SystemClock.uptimeMillis()
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> downWhileResting = false
        }
        return super.dispatchTouchEvent(event)
    }

    /** Also called for scrolling, so it only counts shortly after a tap on the page. */
    fun onImmersiveRequest() {
        if (tappedAt == 0L || SystemClock.uptimeMillis() - tappedAt > 700 || viewer?.isTextSearchActive == true) return
        tappedAt = 0
        fullscreen = !fullscreen
        // Starts from wherever the toolbar is, so tapping again halfway turns it around.
        bar.animate().cancel()
        if (!fullscreen) bar.isVisible = true
        bar.animate()
            .translationY(if (fullscreen) -bar.height.toFloat() else 0f)
            .setDuration(BAR_MS)
            .setInterpolator(BAR_MOVE)
            .withEndAction { bar.isVisible = !fullscreen }
        WindowCompat.getInsetsController(window, window.decorView).run {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (fullscreen) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
        }
    }

    fun onPdfView() {
        if (darkPages) viewer?.setColors(DARK)
        viewer?.setSpace(topSpace, bottomSpace, keyboard)
    }

    private fun onInfo(found: DocInfo) {
        info = found
        toolbar.title = found.name
        viewer?.startAt(found.startPage)
    }

    private fun onPreview(bitmap: android.graphics.Bitmap, source: String) {
        val view = preview ?: return
        view.bitmap = bitmap
        view.postOnAnimation {
            view.post {
                if (!previewShown) mark("preview_$source")
                previewShown = true
            }
        }
    }

    fun movePreviewTo(y: Float) {
        preview?.pageTop = y
    }

    fun onViewerReady() {
        val ms = SystemClock.uptimeMillis() - startedAt
        (preview?.parent as? FrameLayout)?.removeView(preview)
        preview = null
        Log.i(TAG, "viewer_ready start=$startKind ms=$ms")
        reportFullyDrawn()
        if (intent.getBooleanExtra("bench_log", false)) viewer?.logBlankTime()
        showPageNumber()
        afterOpening()
    }

    /** Everything that can wait until the page is on screen. */
    private fun afterOpening() {
        val file = uri ?: return
        val found = info ?: return
        val source = renders ?: return
        thread(name = "after-opening", priority = Thread.MIN_PRIORITY) {
            val contents = try { source.structure(repair = false, PdfFile::hasOutline) } catch (e: Exception) { false }
            if (contents) runOnUiThread { toolbar.menu.findItem(R.id.contents).isVisible = true }
            RecentFiles.add(applicationContext, file, found)
        }
    }

    fun onFailed(error: Throwable) {
        Log.w(TAG, "open_failed", error) // the library shows the message itself
    }

    override fun onDestroy() {
        super.onDestroy()
        renders?.closeIfUnused()
    }

    override fun onStop() {
        super.onStop()
        val key = info?.key ?: return
        viewer?.currentPage?.let { ReadingPosition.set(this, key, it) }
    }

    fun logSettled(page: Int, ms: Long) = Log.i(TAG, "settled page=$page ms=$ms").let {}

    fun mark(stage: String) {
        Log.i(TAG, "stage $stage ms=${SystemClock.uptimeMillis() - startedAt}")
    }

    companion object {
        const val TAG = "PdfSpeed"
        private const val PAGES_TO_SAVE = "pages_to_save"
        private const val BAR_MS = 250L
        private val BAR_MOVE = PathInterpolator(0.2f, 0f, 0f, 1f)

        /** Turns brightness around but keeps colours: white paper becomes dark grey (18), black text light grey (230). */
        private val DARK = run {
            val range = (230 - 18) / 255f
            val (r, g, b) = Triple(-2 * 0.2126f * range, -2 * 0.7152f * range, -2 * 0.0722f * range)
            ColorMatrixColorFilter(
                floatArrayOf(
                    r + range, g, b, 0f, 230f,
                    r, g + range, b, 0f, 230f,
                    r, g, b + range, 0f, 230f,
                    0f, 0f, 0f, 1f, 0f,
                ),
            )
        }
        private var processUsed = false
    }
}
