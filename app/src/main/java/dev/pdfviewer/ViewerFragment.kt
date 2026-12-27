package dev.pdfviewer

import android.annotation.SuppressLint
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.SystemClock
import android.util.SparseArray
import android.view.View
import android.view.ViewTreeObserver
import androidx.fragment.app.viewModels
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.pdf.ExperimentalPdfApi
import androidx.pdf.PdfDocument
import androidx.pdf.PdfPoint
import androidx.pdf.SandboxedPdfLoader
import androidx.pdf.view.PdfView
import androidx.pdf.viewer.fragment.PdfDocumentViewModel
import androidx.pdf.viewer.fragment.PdfViewerFragment
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import kotlinx.coroutines.asCoroutineDispatcher

@SuppressLint("RestrictedApi")
@OptIn(ExperimentalPdfApi::class)
class ViewerFragment : PdfViewerFragment() {
    private val host get() = activity as? MainActivity
    private var view: PdfView? = null
    private var ready = false
    private var startPage: Int? = null
    private var restored = false
    private var alignPage: Int? = null

    /** The library's own setup, with our page scheduler in between. */
    override val documentViewModel: PdfDocumentViewModel by viewModels {
        viewModelFactory {
            initializer {
                val app = checkNotNull(this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY])
                val sandbox = SandboxedPdfLoader(app, Executors.newSingleThreadExecutor().asCoroutineDispatcher())
                val renders = host?.renders
                PdfDocumentViewModel(createSavedStateHandle(), if (renders == null) sandbox else FastPdfLoader(sandbox, renders))
            }
        }
    }

    /** The page being read, or null while nothing is loaded. Taken from the upper part of the screen, where jumps lead to. */
    val currentPage: Int?
        get() = view?.takeIf { ready }?.let {
            if (it.canScrollVertically(1)) it.viewToPdfPoint(it.width / 2f, it.height / 4f)?.pageNum ?: it.firstVisiblePage
            else it.firstVisiblePage + it.visiblePagesCount - 1
        }

    /** Hides the pencil button, which only hands the file to a separate annotation app. */
    override fun checkAnnotationIntentResolvability(uri: Uri) = false

    val pageCount: Int get() = view?.pdfDocument?.pageCount ?: 0

    /** True while the page rests: not being scrolled, flung or zoomed. */
    val isResting get() = view?.gestureState == PdfView.GESTURE_STATE_IDLE

    /** Puts the top of [page] at the top of the screen. */
    fun jumpTo(page: Int) {
        val pdfView = view ?: return
        if (page !in 0 until pageCount) return
        alignPage = page
        pdfView.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (!isResting) alignPage = null // the reader took over
                align(pdfView)
                if (alignPage == null) pdfView.viewTreeObserver.removeOnPreDrawListener(this)
                return true
            }
        })
        pdfView.scrollToPage(page)
        pdfView.invalidate()
    }

    /** Moves the content without the reader noticing, to make up for the view itself having moved. */
    fun shiftBy(y: Int) {
        val pdfView = view ?: return
        // At the very top of a file the page starts right below the toolbar, with or without it.
        if (y < 0 || pdfView.canScrollVertically(-1)) pdfView.scrollBy(0, y)
    }

    /** Draws everything through [filter], done by the graphics chip; null draws normally. */
    fun setColors(filter: ColorFilter?) {
        view?.setLayerType(
            if (filter == null) View.LAYER_TYPE_NONE else View.LAYER_TYPE_HARDWARE,
            filter?.let { Paint().apply { colorFilter = it } },
        )
    }

    /** The library reports every tap on the page that isn't a link or a double tap, but also scrolling. */
    override fun onRequestImmersiveMode(enterImmersive: Boolean) {
        host?.onImmersiveRequest()
    }

    fun startAt(page: Int) {
        startPage = page
        restore()
    }

    private fun restore() {
        val page = startPage ?: return
        val pages = view?.pdfDocument?.pageCount ?: return
        if (restored) return
        restored = true
        if (page !in 1 until pages) return
        alignPage = page
        view?.scrollToPage(page)
    }

    /** The library centres the page it jumps to; move its top edge to the top, where the early page is drawn. */
    private fun align(pdfView: PdfView) {
        val page = alignPage ?: return
        if (page !in pdfView.firstVisiblePage until pdfView.firstVisiblePage + pdfView.visiblePagesCount) return
        val top = pdfView.pdfToViewPoint(PdfPoint(page, 0f, 0f)) ?: return
        alignPage = null
        pdfView.scrollBy(0, top.y.roundToInt())
        // Near the end of a file the page can't reach the top, so the early page follows it instead.
        pdfView.pdfToViewPoint(PdfPoint(page, 0f, 0f))?.let { host?.movePreviewTo(it.y) }
    }

    override fun onPdfViewCreated(pdfView: PdfView) {
        super.onPdfViewCreated(pdfView)
        view = pdfView
        pdfView.verticalAlignment = PdfView.VERTICAL_ALIGNMENT_TOP
        host?.onPdfView()
        pdfView.addOnViewportChangedListener(object : PdfView.OnViewportChangedListener {
            override fun onViewportChanged(firstVisiblePage: Int, visiblePagesCount: Int, pageLocations: SparseArray<RectF>, zoomLevel: Float) {
                host?.onScrolled()
            }
        })
        pdfView.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val loaded = pdfView.pdfDocument != null && pdfView.visiblePagesCount > 0
                val touched = pdfView.gestureState != PdfView.GESTURE_STATE_IDLE
                if (loaded) align(pdfView)
                if (!ready && loaded && alignPage == null && (touched || pdfView.arePagesFullyRendered())) {
                    ready = true
                    pdfView.viewTreeObserver.removeOnPreDrawListener(this)
                    // Runs after this frame has been drawn.
                    pdfView.post { host?.onViewerReady() }
                }
                return true
            }
        })
    }

    /** For tools/bench.py: logs how long the reader looks at unfinished pages after each move. */
    fun logBlankTime() {
        val pdfView = view ?: return
        var movedAt = 0L
        pdfView.addOnViewportChangedListener(object : PdfView.OnViewportChangedListener {
            override fun onViewportChanged(firstVisiblePage: Int, visiblePagesCount: Int, pageLocations: SparseArray<RectF>, zoomLevel: Float) {
                if (movedAt == 0L) host?.mark("moving")
                movedAt = SystemClock.uptimeMillis()
            }
        })
        pdfView.viewTreeObserver.addOnPreDrawListener {
            if (movedAt != 0L && pdfView.arePagesFullyRendered()) {
                host?.logSettled(pdfView.firstVisiblePage, SystemClock.uptimeMillis() - movedAt)
                movedAt = 0L
            }
            true
        }
    }

    override fun onLoadDocumentSuccess(document: PdfDocument) {
        super.onLoadDocumentSuccess(document)
        host?.mark("document_loaded")
        view?.post { restore() }
    }

    override fun onLoadDocumentError(error: Throwable) {
        super.onLoadDocumentError(error)
        host?.onFailed(error)
    }

    override fun onDestroyView() {
        view = null
        super.onDestroyView()
    }
}
