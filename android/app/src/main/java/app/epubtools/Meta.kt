package app.epubtools

import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.ZipFile
import kotlin.math.max

/** What the book itself says about its title, authors and ISBN (any of them may be empty). */
data class RawMeta(val title: String = "", val authors: List<String> = emptyList(), val isbn: String = "")

data class Found(val title: String, val authors: List<String>)

/** Kotlin port of windows/epubmeta.py: work out the proper "Title - Author" of a book. */
object Meta {
    private val BAD_AUTHORS = listOf("unknown", "author", "calibre", "anonymous")
    private val JUNK_TITLE = Regex("^(unknown|untitled|title|book|document|\\d+|[a-f0-9-]{20,})$", RegexOption.IGNORE_CASE)
    private val BOOK_EXTENSIONS = listOf(".epub", ".mobi", ".azw", ".azw3", ".fb2", ".docx", ".rtf", ".txt", ".md",
        ".htm", ".html", ".pdf")

    fun clean(s: String?): String = (s ?: "").replace(Regex("[\\s\\u00a0]+"), " ").trim()

    // --- reading the book -------------------------------------------------------------------

    fun local(e: Element): String = e.tagName().substringAfter(':')
    fun Document.byLocal(name: String): List<Element> = allElements.filter { local(it) == name }

    /** Opens an EPUB's package (.opf) file. Returns its path inside the zip and the parsed XML. */
    fun openOpf(zip: ZipFile): Pair<String, Document> {
        val containerEntry = zip.getEntry("META-INF/container.xml")
            ?: throw IllegalArgumentException("This doesn't look like an EPUB (no META-INF/container.xml).")
        val container = zip.getInputStream(containerEntry).use { Jsoup.parse(it, "UTF-8", "", Parser.xmlParser()) }
        val opfPath = container.allElements.firstOrNull { local(it) == "rootfile" }?.attr("full-path")
        if (opfPath.isNullOrEmpty()) throw IllegalArgumentException("Could not find the EPUB's content file (missing container.xml rootfile).")
        val opfEntry = zip.getEntry(opfPath) ?: throw IllegalArgumentException("The EPUB's content file ($opfPath) is missing.")
        val opf = zip.getInputStream(opfEntry).use { Jsoup.parse(it, "UTF-8", "", Parser.xmlParser()) }
        return opfPath to opf
    }

    fun readEpub(file: File): RawMeta = try {
        ZipFile(file).use { z ->
            val (_, opf) = openOpf(z)
            val title = opf.byLocal("title").map { clean(it.text()) }.firstOrNull { it.isNotEmpty() } ?: ""
            val authors = opf.byLocal("creator").map { clean(it.text()) }.filter { it.isNotEmpty() }
            var isbn = ""
            for (e in opf.byLocal("identifier")) {
                val text = e.text()
                val digits = text.replace(Regex("[^0-9Xx]"), "")
                if ((digits.length == 10 || digits.length == 13) && (text.contains("isbn", true) || digits.length == 13)) {
                    isbn = digits
                    break
                }
            }
            RawMeta(title, authors, isbn)
        }
    } catch (e: Exception) {
        RawMeta()
    }

    // --- guessing from the file name ----------------------------------------------------------

    fun looksWrong(title: String, authors: List<String>): Boolean =
        title.isEmpty() || JUNK_TITLE.matches(title) || BOOK_EXTENSIONS.any { title.lowercase().endsWith(it) } ||
            authors.isEmpty() || authors[0].lowercase() in BAD_AUTHORS

    /** Best guess from names like "Author - Title (2011) [retail].epub" or "The_Title_by_Author.epub". */
    fun titleFromFilename(name: String): Pair<String, List<String>> {
        var stem = name.replace(Regex("\\.(epub|txt|pdf)$", RegexOption.IGNORE_CASE), "")
        stem = stem.replace(Regex("-neg$", RegexOption.IGNORE_CASE), "").replace('_', ' ')
        stem = stem.replace(Regex("[\\[(][^\\])]*[\\])]"), " ")
        stem = clean(stem)
        Regex("^(.+?)\\s+-\\s+(.+)$").find(stem)?.let { return it.groupValues[2] to listOf(it.groupValues[1]) }
        Regex("^(.+?)\\s+by\\s+(.+)$", RegexOption.IGNORE_CASE).find(stem)?.let { return it.groupValues[1] to listOf(it.groupValues[2]) }
        return stem to emptyList()
    }

    /** "Tolkien, J. R. R." -> "J. R. R. Tolkien". */
    fun fixAuthor(name: String): String {
        val n = clean(name)
        if (n.count { it == ',' } == 1) {
            val (last, first) = n.split(",").map { it.trim() }
            if (first.isNotEmpty() && !n.contains(" and ")) return "$first $last"
        }
        return n
    }

    // --- online lookup (Open Library) -----------------------------------------------------------

    private fun getJson(url: String): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", "epub-tools")
        c.connectTimeout = 15000
        c.readTimeout = 20000
        try {
            return JSONObject(c.inputStream.bufferedReader().readText())
        } finally {
            c.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun openLibraryLookup(title: String, authors: List<String>, isbn: String): Found? {
        try {
            if (isbn.isNotEmpty()) {
                val data = getJson("https://openlibrary.org/api/books?bibkeys=ISBN:${enc(isbn)}&format=json&jscmd=data")
                val book = data.optJSONObject("ISBN:$isbn")
                val a = book?.optJSONArray("authors")
                if (book != null && book.optString("title").isNotEmpty() && a != null && a.length() > 0) {
                    return Found(clean(book.getString("title")),
                        (0 until a.length()).map { clean(a.getJSONObject(it).optString("name")) }.filter { it.isNotEmpty() })
                }
            }
            if (title.isEmpty()) return null
            var url = "https://openlibrary.org/search.json?title=${enc(title)}&limit=5&fields=title,author_name"
            if (authors.isNotEmpty()) url += "&author=${enc(authors.joinToString(" "))}"
            val docs = getJson(url).optJSONArray("docs") ?: return null
            for (i in 0 until docs.length()) {
                val d = docs.getJSONObject(i)
                val names = d.optJSONArray("author_name")
                if (d.optString("title").isNotEmpty() && names != null && names.length() > 0) {
                    return Found(clean(d.getString("title")),
                        (0 until names.length()).map { clean(names.getString(it)) }.filter { it.isNotEmpty() })
                }
            }
        } catch (e: Exception) {
        }
        return null
    }

    /** Looks the book up; if the full title finds nothing, retries with just the part before any "+", ":", " - " or bracket. */
    private fun onlineLookup(title: String, authors: List<String>, isbn: String): Found? {
        val short = title.split(Regex("\\s*(?:\\+|:|\\s-\\s|\\(|\\[)\\s*"))[0].trim()
        val tries = if (short.isNotEmpty()) listOf(title, short).distinct() else listOf(title)
        for (t in tries) openLibraryLookup(t, authors, isbn)?.let { return it }
        return null
    }

    /** difflib.SequenceMatcher.ratio() on lower-cased alphanumerics. */
    fun similar(a: String, b: String): Double {
        val norm = { s: String -> s.lowercase().replace(Regex("[^a-z0-9 ]"), "") }
        val x = norm(a)
        val y = norm(b)
        if (x.isEmpty() && y.isEmpty()) return 1.0
        return 2.0 * matching(x, y) / (x.length + y.length)
    }

    private fun matching(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        var best = 0
        var ai = 0
        var bi = 0
        var prev = IntArray(b.length + 1)
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            for (j in 1..b.length) {
                if (a[i - 1] == b[j - 1]) {
                    cur[j] = prev[j - 1] + 1
                    if (cur[j] > best) {
                        best = cur[j]
                        ai = i - best
                        bi = j - best
                    }
                }
            }
            prev = cur
        }
        if (best == 0) return 0
        return best + matching(a.substring(0, ai), b.substring(0, bi)) +
            matching(a.substring(ai + best), b.substring(bi + best))
    }

    // --- putting it together ----------------------------------------------------------------------

    fun decide(raw: RawMeta, fileName: String, useOnline: Boolean): Found {
        val title = raw.title
        val authors = raw.authors
        val (fTitle, fAuthors) = titleFromFilename(fileName)
        val qTitle: String
        val qAuthors: List<String>
        if (authors.isEmpty() && fAuthors.isNotEmpty()) {
            // TXT, PDF... often carry no real metadata; a name like "Author - Title.txt" tells more.
            qTitle = fTitle
            qAuthors = fAuthors
        } else if (looksWrong(title, authors)) {
            qTitle = if (title.isNotEmpty() && !looksWrong(title, listOf("x"))) title else fTitle
            qAuthors = if (authors.isNotEmpty() && authors[0].lowercase() !in BAD_AUTHORS) authors else fAuthors
        } else {
            qTitle = title
            qAuthors = authors
        }
        var result: Found? = null
        if (useOnline) {
            result = onlineLookup(qTitle, qAuthors, raw.isbn)
            if (result != null) {
                // Only believe the lookup when it is clearly the same book (a matching ISBN settles it).
                val main = { t: String -> t.substringBefore(":") }
                val same = max(similar(main(result.title), main(qTitle)), similar(main(result.title), main(fTitle))) >= 0.6
                if (!same && raw.isbn.isEmpty()) result = null
            }
        }
        var finalTitle: String
        var finalAuthors: List<String>
        if (result != null) {
            finalTitle = result.title
            finalAuthors = result.authors
            val base = qTitle.replace(Regex("\\s*[(\\[][^)\\]]*[)\\]]\\s*$"), "")
            if (base.equals(finalTitle, ignoreCase = true)) finalTitle = base   // lookups often change the capitals
            if (authors.isNotEmpty() && !looksWrong("x", authors) && finalAuthors.size > authors.size &&
                similar(finalAuthors[0], authors[0]) >= 0.6) {
                finalAuthors = finalAuthors.take(authors.size)                   // an edition that tacks on co-authors
            }
        } else {
            finalTitle = qTitle.ifEmpty { fTitle }
            finalAuthors = qAuthors.ifEmpty { fAuthors }
        }
        finalAuthors = finalAuthors.map { fixAuthor(it) }
        finalTitle = clean(finalTitle).replace(
            Regex("\\s*[:\\-]\\s*(a|an|the)\\s+(novel|memoir|thriller|mystery|story|stories)$", RegexOption.IGNORE_CASE), "")
        return Found(clean(finalTitle), finalAuthors)
    }

    fun authorString(authors: List<String>, limit: Int = 2): String = when {
        authors.isEmpty() -> "Unknown Author"
        authors.size > limit -> "${authors[0]} et al."
        else -> authors.joinToString(" & ")
    }

    fun safeName(s: String, maxLen: Int = 120): String {
        var t = s.replace(Regex("\\s*:\\s+"), " - ")      // a colon isn't allowed in file names
        t = t.replace(Regex("[<>:\"/\\\\|?*\\u0000-\\u001f]"), "")
        t = t.replace(Regex("\\s+"), " ").trim(' ', '.')
        t = t.take(maxLen).trimEnd(' ', '.')
        return t.ifEmpty { "Book" }
    }

    fun stem(found: Found): String = safeName("${found.title} - ${authorString(found.authors)}")
}
