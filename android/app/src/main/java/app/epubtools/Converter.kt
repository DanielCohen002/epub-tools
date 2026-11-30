package app.epubtools

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream

enum class Mode { TXT, NEG_PDF }

class Options(
    val online: Boolean = true,
    val paper: Paper = Paper.A5,
    val fontSize: Int = 13,
    val negative: Boolean = true,
)

/** A book the user picked, already copied into the app's cache. */
class Source(val file: File, val displayName: String, val ext: String)

class Result(val source: String, val outName: String?, val uri: Uri?, val mime: String?, val error: String?)

object Converter {
    const val FOLDER = "EPUB Tools"
    val EXTENSIONS = setOf("epub", "txt", "pdf")

    private fun readMeta(src: Source): RawMeta = when (src.ext) {
        "epub" -> Meta.readEpub(src.file)
        "pdf" -> PdfTools.readInfo(src.file)
        else -> RawMeta()
    }

    suspend fun convert(ctx: Context, mode: Mode, src: Source, opt: Options, progress: (Float, String) -> Unit): Result =
        withContext(Dispatchers.IO) {
            try {
                if (mode == Mode.TXT && src.ext != "epub") throw IllegalArgumentException("Only EPUB books can be converted to TXT.")
                progress(0.02f, "Reading the book's info")
                val raw = readMeta(src)
                progress(0.06f, if (opt.online) "Looking the book up online" else "Working out the name")
                val found = Meta.decide(raw, src.displayName, opt.online)
                val stem = Meta.stem(found)
                val author = Meta.authorString(found.authors)

                val (name, mime) = if (mode == Mode.TXT) "$stem.txt" to "text/plain"
                else (stem + (if (opt.negative) "-neg" else "") + ".pdf") to "application/pdf"

                progress(0.12f, "Reading the text")
                val uri = save(ctx, name, mime) { out ->
                    if (mode == Mode.TXT) {
                        out.write(BookText.toTxt(BookText.readEpub(src.file)).toByteArray(Charsets.UTF_8))
                    } else if (src.ext == "pdf") {
                        if (opt.negative) {
                            PdfTools.invert(src.file, out, found.title, author) { progress(0.12f + it * 0.86f, "Inverting pages") }
                        } else {
                            src.file.inputStream().use { it.copyTo(out) }
                        }
                    } else {
                        val o = PdfOptions(opt.paper, opt.fontSize.toFloat(), opt.negative)
                        val report = { f: Float -> progress(0.2f + f * 0.78f, "Laying out pages") }
                        if (src.ext == "epub") {
                            val blocks = BookText.readEpub(src.file)
                            progress(0.2f, "Laying out pages")
                            BookText.withEntries(src.file) { load ->
                                // the cover gets its own first page unless the book's own first pages already show it
                                val coverPath = BookText.coverEntry(src.file)
                                val cover = if (coverPath != null && blocks.none { it.isImage && it.text.equals(coverPath, true) }) load(coverPath) else null
                                PdfTools.textToPdf(blocks, cover, load, o, found.title, author, ctx.cacheDir, out, report)
                            }
                        } else {
                            val blocks = BookText.readTxt(src.file)
                            progress(0.2f, "Laying out pages")
                            PdfTools.textToPdf(blocks, null, null, o, found.title, author, ctx.cacheDir, out, report)
                        }
                    }
                }
                Result(src.displayName, displayNameOf(ctx, uri) ?: name, uri, mime, null)
            } catch (e: Throwable) {
                Result(src.displayName, null, null, null, e.message ?: e.javaClass.simpleName)
            }
        }

    /** Writes a file into Downloads/EPUB Tools through MediaStore (no storage permission needed). */
    private fun save(ctx: Context, name: String, mime: String, write: (OutputStream) -> Unit): Uri {
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create the output file in Downloads.")
        try {
            (resolver.openOutputStream(uri) ?: throw IllegalStateException("Could not write the output file.")).use(write)
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Throwable) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }

    private fun displayNameOf(ctx: Context, uri: Uri): String? =
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
}
