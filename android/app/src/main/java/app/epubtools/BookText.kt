package app.epubtools

import android.net.Uri
import app.epubtools.Meta.byLocal
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipFile

/**
 * One piece of a book: a paragraph (level 0), a heading (level 1-6), a forced page break (level -1) or an image
 * (level -3, [text] is its path inside the EPUB).
 * [file] is the index of the EPUB content file it came from.
 */
data class Block(val file: Int, val level: Int, val text: String) {
    val isChapterHeading get() = level in 1..3
    val isImage get() = level == IMAGE

    companion object {
        const val IMAGE = -3
    }
}

object BookText {
    private val BLOCK_TAGS = setOf("p", "div", "li", "ul", "ol", "tr", "td", "th", "table", "blockquote", "dt", "dd",
        "section", "article", "aside", "figure", "figcaption", "hr", "body")
    private val SKIP_TAGS = setOf("script", "style", "head", "svg")

    // --- EPUB ---------------------------------------------------------------------------------

    fun readEpub(file: File): List<Block> {
        val blocks = ArrayList<Block>()
        ZipFile(file).use { z ->
            val (opfPath, opf) = Meta.openOpf(z)
            val opfDir = opfPath.substringBeforeLast('/', "")
            val manifest = opf.byLocal("item").associate { it.attr("id") to Uri.decode(it.attr("href")) }
            val spine = opf.byLocal("itemref").mapNotNull { manifest[it.attr("idref")] }
                .filter { it.isNotEmpty() }.map { resolve(opfDir, it) }
            if (spine.isEmpty()) throw IllegalArgumentException("Could not find any readable content in this EPUB.")
            val entries = z.entries().toList().associateBy { it.name.lowercase() }
            spine.forEachIndexed { index, name ->
                val entry = z.getEntry(name) ?: entries[name.lowercase()] ?: return@forEachIndexed
                val doc = z.getInputStream(entry).use { Jsoup.parse(it, null, "") }
                val walker = Walker(index, name.substringBeforeLast('/', ""), blocks)
                doc.body()?.let { walker.walk(it) }
                walker.flush()
            }
        }
        if (blocks.isEmpty()) throw IllegalArgumentException("Could not extract any text from this EPUB.")
        return blocks
    }

    /** Path inside the EPUB of its cover image, or null if it has none. */
    fun coverEntry(file: File): String? = try {
        ZipFile(file).use { z ->
            val (opfPath, opf) = Meta.openOpf(z)
            val opfDir = opfPath.substringBeforeLast('/', "")
            val items = opf.byLocal("item")
            val byId = items.associateBy { it.attr("id") }
            val isImage = { e: Element -> e.attr("media-type").startsWith("image/") }
            val item = items.firstOrNull { "cover-image" in it.attr("properties").split(' ') }
                ?: opf.byLocal("meta").firstOrNull { it.attr("name") == "cover" }?.let { byId[it.attr("content")] }?.takeIf(isImage)
                ?: items.firstOrNull { isImage(it) && it.attr("id").lowercase().startsWith("cover") }
            item?.attr("href")?.takeIf { it.isNotEmpty() }?.let { resolve(opfDir, Uri.decode(it)) }
        }
    } catch (e: Exception) {
        null
    }

    /** Runs [block] with a function that reads files (images) out of the EPUB by path. */
    fun <T> withEntries(file: File, block: ((String) -> ByteArray?) -> T): T = ZipFile(file).use { z ->
        val byLower by lazy { z.entries().toList().associateBy { it.name.lowercase() } }
        block { name ->
            (z.getEntry(name) ?: byLower[name.lowercase()])?.let { z.getInputStream(it).use { i -> i.readBytes() } }
        }
    }

    private fun resolve(dir: String, href: String): String {
        val parts = ArrayDeque<String>()
        val path = href.substringBefore('#')
        for (p in (if (dir.isEmpty()) path else "$dir/$path").split('/')) {
            when (p) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(p)
            }
        }
        return parts.joinToString("/")
    }

    private class Walker(val file: Int, val dir: String, val out: MutableList<Block>) {
        private val sb = StringBuilder()
        private var level = 0

        fun flush() {
            val t = sb.toString().replace("­", "").replace(Regex("[\\s\\u00a0]+"), " ").trim()
            sb.setLength(0)
            if (t.isNotEmpty()) out.add(Block(file, level, t))
            level = 0
        }

        private fun image(src: String) {
            if (src.isEmpty() || src.startsWith("data:") || src.startsWith("http")) return
            flush()
            out.add(Block(file, Block.IMAGE, resolve(dir, Uri.decode(src))))
        }

        fun walk(n: Node) {
            when (n) {
                is TextNode -> sb.append(n.wholeText)
                is Element -> {
                    val tag = n.normalName()
                    when {
                        tag == "img" -> image(n.attr("src"))
                        tag == "svg" -> n.select("image").forEach { image(it.attr("xlink:href").ifEmpty { it.attr("href") }) }
                        tag in SKIP_TAGS -> {}
                        tag == "br" -> flush()
                        tag.length == 2 && tag[0] == 'h' && tag[1] in '1'..'6' -> {
                            flush()
                            level = tag[1] - '0'
                            n.childNodes().forEach { walk(it) }
                            flush()
                        }
                        tag in BLOCK_TAGS -> {
                            flush()
                            n.childNodes().forEach { walk(it) }
                            flush()
                        }
                        else -> n.childNodes().forEach { walk(it) }
                    }
                }
                else -> {}
            }
        }
    }

    /**
     * Plain text with a form feed (chapter break) before every h1-h3 heading except the first. With fewer than two headings
     * the form feeds go between the book's content files instead. Same rules as windows/epub_to_txt.py.
     */
    fun toTxt(allBlocks: List<Block>): String {
        val blocks = allBlocks.filter { !it.isImage }
        val byHeadings = blocks.count { it.isChapterHeading } >= 2
        val sb = StringBuilder()
        var firstHeading = true
        var prevFile = blocks.firstOrNull()?.file ?: 0
        for (b in blocks) {
            if (byHeadings) {
                if (b.isChapterHeading) {
                    if (firstHeading) firstHeading = false else sb.append('\u000c')
                }
            } else if (b.file != prevFile) {
                sb.append('\u000c')
            }
            prevFile = b.file
            sb.append(b.text).append("\n\n")
        }
        return sb.toString().trim() + "\n"
    }

    // --- plain text -----------------------------------------------------------------------------

    fun readTxt(file: File): List<Block> {
        val text = decode(file.readBytes()).replace("\r\n", "\n").replace('\r', '\n')
        val blocks = ArrayList<Block>()
        text.split('\u000c').forEachIndexed { s, section ->
            if (s > 0) blocks.add(Block(0, -1, ""))
            val paras = section.split(Regex("\\n[ \\t]*\\n+")).map { it.trim() }.filter { it.isNotEmpty() }
            paras.forEachIndexed { i, p ->
                val lines = p.lines().map { it.trim() }
                // hard-wrapped prose (long lines) is re-flowed; short lines (verse, lists, addresses) keep their breaks
                val flow = lines.size > 1 && lines.maxOf { it.length } > 50
                val body = if (flow) lines.joinToString(" ") else lines.joinToString("\n")
                // the first short line of a form-feed section is a chapter heading (our own .txt files look like this)
                val heading = i == 0 && s > 0 && body.length <= 80 && !body.contains('\n') && !body.endsWith('.')
                blocks.add(Block(0, if (heading) 2 else 0, body))
            }
        }
        if (blocks.none { it.level >= 0 }) throw IllegalArgumentException("This text file is empty.")
        return blocks
    }

    private fun decode(bytes: ByteArray): String {
        val start = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) 3 else 0
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, start, bytes.size - start)).toString()
        } catch (e: CharacterCodingException) {
            String(bytes, charset("windows-1252"))
        }
    }
}
