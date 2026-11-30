package app.epubtools

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.graphics.blend.BlendMode
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

enum class Paper(val label: String, val width: Int, val height: Int) {
    PHONE("Phone", 360, 640),
    A5("A5", 420, 595),
    A4("A4", 595, 842),
    LETTER("Letter", 612, 792),
}

class PdfOptions(val paper: Paper, val fontSize: Float, val negative: Boolean)

private class OutlineEntry(val title: String, val level: Int, val page: Int)

object PdfTools {

    // --- text -> PDF ------------------------------------------------------------------------------

    /**
     * Lays the blocks out on pages (white text on black when negative) with Android's PdfDocument. The text stays real
     * text, so it can be selected and searched. Returns the bookmarks to add afterwards.
     */
    private class Renderer(val o: PdfOptions, val loader: ((String) -> ByteArray?)?) {
        val doc = PdfDocument()
        val w = o.paper.width
        val h = o.paper.height
        val margin = if (o.paper == Paper.PHONE) 28 else 36
        val contentW = w - 2 * margin
        val bottom = (h - margin).toFloat()
        val bg = if (o.negative) Color.BLACK else Color.WHITE
        val fg = if (o.negative) Color.WHITE else Color.BLACK
        val outline = ArrayList<OutlineEntry>()
        var page: PdfDocument.Page? = null
        var canvas: Canvas? = null
        var pages = 0
        var y = 0f
        var pendingBreak = false
        var afterParagraph = false      // the previous block was a paragraph (so the next one gets a first-line indent)

        fun paint(size: Float, bold: Boolean) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fg
            textSize = size
            typeface = if (bold) Typeface.create(Typeface.SERIF, Typeface.BOLD) else Typeface.SERIF
        }

        val body = paint(o.fontSize, false)

        fun atTop() = y <= margin + 0.5f

        fun newPage() {
            page?.let { doc.finishPage(it) }
            pages++
            val p = doc.startPage(PdfDocument.PageInfo.Builder(w, h, pages).create())
            page = p
            canvas = p.canvas.also { it.drawColor(bg) }
            y = margin.toFloat()
        }

        private val invert = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
            -1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f)))

        /**
         * Draws a picture (inverted in a negative PDF). The cover goes on a page of its own, as large as fits; pictures in
         * the text flow with it, shrunk to the page width, and move to the next page when they don't fit.
         */
        fun drawImage(bytes: ByteArray, cover: Boolean) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return          // not a picture Android can read (e.g. SVG)
            val opts = BitmapFactory.Options().apply { inSampleSize = maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / 1600) }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return
            try {
                val maxW = contentW.toFloat()
                val maxH = bottom - margin
                // pictures in the text keep their natural size (96 dpi) unless too big for the page; the cover fills the page
                val scale = if (cover) minOf(maxW / bounds.outWidth, maxH / bounds.outHeight)
                else minOf(0.75f, maxW / bounds.outWidth, maxH / bounds.outHeight)
                val dw = bounds.outWidth * scale
                val dh = bounds.outHeight * scale
                if (page == null) newPage()
                if (pendingBreak) {
                    if (!atTop()) newPage()
                    pendingBreak = false
                }
                if (cover) {
                    if (!atTop()) newPage()
                } else if (y + dh > bottom && !atTop()) newPage()
                val left = (w - dw) / 2
                val top = if (cover) (h - dh) / 2 else y
                val p = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
                if (o.negative) p.colorFilter = invert
                canvas!!.drawBitmap(bmp, null, android.graphics.RectF(left, top, left + dw, top + dh), p)
                if (cover) {
                    y = bottom + 1
                    pendingBreak = true
                } else {
                    y += dh + o.fontSize * 0.8f
                }
            } finally {
                bmp.recycle()
            }
        }

        fun layout(text: String, paint: TextPaint, indent: Int = 0): StaticLayout =
            StaticLayout.Builder.obtain(text, 0, text.length, paint, contentW)
                .setIndents(intArrayOf(indent, 0), null)
                .setLineSpacing(0f, 1.2f).setIncludePad(false)
                .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE).build()

        fun draw(b: Block) {
            if (b.level == -1) {
                pendingBreak = true
                afterParagraph = false
                return
            }
            if (b.level == Block.IMAGE) {
                afterParagraph = false
                loader?.invoke(b.text)?.let { try { drawImage(it, false) } catch (e: Exception) { } }
                return
            }
            if (page == null) newPage()
            if (pendingBreak) {
                if (!atTop()) newPage()
                pendingBreak = false
            }
            val heading = b.level in 1..6
            val scale = when (b.level) { 1 -> 1.7f; 2 -> 1.4f; 3 -> 1.2f; 0 -> 1f; else -> 1.05f }
            val paint = if (heading) paint(o.fontSize * scale, true) else body
            // book style: a paragraph that follows another one is indented instead of being set off by a gap
            val indent = if (!heading && afterParagraph) (o.fontSize * 1.6f).toInt() else 0
            val lay = layout(b.text, paint, indent)
            if (heading) {
                // chapters start on a fresh page; other headings never end up alone at the bottom
                if (!atTop() && (b.level <= 2 || y + lay.height + body.textSize * 4 > bottom)) newPage()
                if (b.level <= 3) outline.add(OutlineEntry(b.text, b.level, pages - 1))
                if (b.level <= 2) y += o.fontSize * 2.5f
            }
            val center = heading && b.level <= 2
            for (i in 0 until lay.lineCount) {
                val top = lay.getLineTop(i)
                val lineH = lay.getLineBottom(i) - top
                if (y + lineH > bottom && !atTop()) newPage()
                val start = lay.getLineStart(i)
                var end = lay.getLineEnd(i)
                while (end > start && b.text[end - 1].isWhitespace()) end--
                val x = margin + if (center) (contentW - lay.getLineWidth(i)) / 2 else if (i == 0) indent.toFloat() else 0f
                canvas!!.drawText(b.text, start, end, x, y + (lay.getLineBaseline(i) - top), paint)
                y += lineH
            }
            y += if (heading) o.fontSize * 0.8f else 0f
            afterParagraph = !heading
        }
    }

    /** Renders [blocks] into [dest] (a temp file); returns the bookmarks. */
    private fun render(blocks: List<Block>, cover: ByteArray?, loader: ((String) -> ByteArray?)?, o: PdfOptions, dest: File,
                       onProgress: (Float) -> Unit): List<OutlineEntry> {
        val r = Renderer(o, loader)
        if (cover != null) try { r.drawImage(cover, true) } catch (e: Exception) { }
        blocks.forEachIndexed { i, b ->
            r.draw(b)
            if (i % 20 == 0) onProgress(i.toFloat() / blocks.size)
        }
        if (r.page == null) r.newPage()
        r.page?.let { r.doc.finishPage(it) }
        FileOutputStream(dest).use { r.doc.writeTo(it) }
        r.doc.close()
        return r.outline
    }

    /** Book text -> PDF with title, author and bookmarks, written to [out]. */
    fun textToPdf(blocks: List<Block>, cover: ByteArray?, loader: ((String) -> ByteArray?)?, o: PdfOptions, title: String, author: String, tmp: File, out: OutputStream,
                  onProgress: (Float) -> Unit) {
        val raw = File(tmp, "raw-${System.nanoTime()}.pdf")
        try {
            val outline = render(blocks, cover, loader, o, raw) { onProgress(it * 0.8f) }
            onProgress(0.8f)
            try {
                PDDocument.load(raw, MemoryUsageSetting.setupMixed(24L * 1024 * 1024)).use { d ->
                    setInfo(d, title, author)
                    if (outline.isNotEmpty()) {
                        val root = PDDocumentOutline()
                        d.documentCatalog.documentOutline = root
                        for (e in outline.take(1000)) {
                            val item = PDOutlineItem()
                            item.title = e.title.take(200)
                            val dest = PDPageFitDestination()
                            dest.page = d.getPage(e.page)
                            item.destination = dest
                            root.addLast(item)
                        }
                        root.openNode()
                    }
                    d.save(out)
                }
            } catch (e: Exception) {
                // bookmarks/metadata are a bonus: if PdfBox can't take the file, ship it as rendered
                raw.inputStream().use { it.copyTo(out) }
            }
        } finally {
            raw.delete()
        }
    }

    private fun setInfo(d: PDDocument, title: String, author: String) {
        val info = d.documentInformation
        info.title = title
        info.author = author
        info.creator = "EPUB Tools"
        d.documentInformation = info
    }

    // --- PDF -> negative PDF ---------------------------------------------------------------------

    /** The title and author stored in a PDF (either may be empty). */
    fun readInfo(file: File): RawMeta = try {
        PDDocument.load(file, MemoryUsageSetting.setupMixed(24L * 1024 * 1024)).use { d ->
            val i = d.documentInformation
            val a = Meta.clean(i.author)
            RawMeta(Meta.clean(i.title), if (a.isEmpty()) emptyList() else a.split(Regex("\\s*[&;]\\s*")).filter { it.isNotEmpty() })
        }
    } catch (e: Exception) {
        RawMeta()
    }

    /**
     * Inverts every page of an existing PDF. A white rectangle in "Difference" blend mode over the page gives
     * |page - white| = the negative; unlike rendering the pages to pictures it keeps the text selectable and sharp.
     */
    fun invert(src: File, out: OutputStream, title: String, author: String, onProgress: (Float) -> Unit) {
        val d = try {
            PDDocument.load(src, MemoryUsageSetting.setupMixed(24L * 1024 * 1024))
        } catch (e: Exception) {
            throw IllegalArgumentException("Could not open this PDF (it may be password-protected or damaged).")
        }
        d.use {
            val gs = PDExtendedGraphicsState()
            gs.setBlendMode(BlendMode.DIFFERENCE)
            val total = d.numberOfPages
            for ((n, page) in d.pages.withIndex()) {
                val box = page.mediaBox
                // white paper first (so unpainted areas invert too) ...
                PDPageContentStream(d, page, PDPageContentStream.AppendMode.PREPEND, true, false).use { cs ->
                    cs.saveGraphicsState()
                    cs.setNonStrokingColor(1f, 1f, 1f)
                    cs.addRect(box.lowerLeftX, box.lowerLeftY, box.width, box.height)
                    cs.fill()
                    cs.restoreGraphicsState()
                }
                // ... then the inverting layer on top of the page
                PDPageContentStream(d, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                    cs.setGraphicsStateParameters(gs)
                    cs.setNonStrokingColor(1f, 1f, 1f)
                    cs.addRect(box.lowerLeftX, box.lowerLeftY, box.width, box.height)
                    cs.fill()
                }
                onProgress((n + 1f) / total * 0.9f)
            }
            setInfo(d, title, author)
            d.save(out)
        }
    }
}
