package dev.pdfviewer

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Size
import androidx.pdf.EditablePdfDocument
import androidx.pdf.ExperimentalPdfApi
import androidx.pdf.PdfDocument
import androidx.pdf.PdfDocument.PageInfo
import androidx.pdf.PdfLoader
import androidx.pdf.RenderParams

/** The library's own loader, except that page images and page sizes come from [PageRenders]. */
class FastPdfLoader(private val real: PdfLoader, private val renders: PageRenders) : PdfLoader {
    override suspend fun openDocument(uri: Uri, password: String?): PdfDocument =
        wrap(real.openDocument(uri, password))

    override suspend fun openDocument(
        uri: Uri,
        fileDescriptor: ParcelFileDescriptor,
        password: String?,
        renderParams: RenderParams,
    ): PdfDocument = wrap(real.openDocument(uri, fileDescriptor, password, renderParams))

    // The library opens anything that isn't editable a second time.
    private fun wrap(document: PdfDocument) = if (document is EditablePdfDocument) FastPdfDocument(document, renders) else document
}

@SuppressLint("RestrictedApi")
@OptIn(ExperimentalPdfApi::class)
private class FastPdfDocument(private val real: EditablePdfDocument, private val renders: PageRenders) : EditablePdfDocument by real {
    init {
        renders.attachService(object : PageRenders.Service {
            // One page stays open between calls: zoomed-in pages are drawn in several pieces.
            private var open: PdfDocument.BitmapSource? = null

            override suspend fun render(page: Int, size: Size, region: Rect?): Bitmap {
                val source = open?.takeIf { it.pageNumber == page } ?: real.getPageBitmapSource(page).also {
                    open?.close()
                    open = it
                }
                return source.getBitmap(size, region)
            }

            override fun release() {
                open?.close()
                open = null
            }
        })
    }

    /** Sizes the service reported before ours were ready. Ours are only used if they agree with all of these. */
    private val reported = HashMap<Int, PageInfo>()

    override suspend fun getPageInfo(pageNumber: Int) = getPageInfo(pageNumber, PdfDocument.PAGE_INFO_EXCLUDE_FORM_WIDGETS)

    override suspend fun getPageInfo(pageNumber: Int, pageInfoFlags: Long): PageInfo {
        if (pageInfoFlags != PdfDocument.PAGE_INFO_EXCLUDE_FORM_WIDGETS) return real.getPageInfo(pageNumber, pageInfoFlags)
        ownSize(pageNumber)?.let { return it }
        return real.getPageInfo(pageNumber, pageInfoFlags).also { synchronized(reported) { reported[pageNumber] = it } }
    }

    private fun ownSize(page: Int): PageInfo? {
        val sizes = renders.pageSizes?.takeIf { it.size == pageCount * 2 } ?: return null
        val agrees = synchronized(reported) {
            reported.isNotEmpty() && reported.values.all { sizes[it.pageNum * 2] == it.width && sizes[it.pageNum * 2 + 1] == it.height }
        }
        if (!agrees || page !in 0 until pageCount || sizes[page * 2] <= 0) return null
        return PageInfo(page, sizes[page * 2 + 1], sizes[page * 2])
    }

    override suspend fun getPageInfos(pageRange: IntRange) = pageRange.map { getPageInfo(it) }

    override suspend fun getPageInfos(pageRange: IntRange, pageInfoFlags: Long) = pageRange.map { getPageInfo(it, pageInfoFlags) }

    override fun getPageBitmapSource(pageNumber: Int) = object : PdfDocument.BitmapSource {
        override val pageNumber = pageNumber

        override suspend fun getBitmap(scaledPageSizePx: Size, tileRegion: Rect?): Bitmap =
            if (tileRegion == null) renders.full(pageNumber, scaledPageSizePx) else renders.tile(pageNumber, scaledPageSizePx, tileRegion)

        override fun close() = Unit
    }

    override fun close() {
        renders.close()
        real.close()
    }
}
