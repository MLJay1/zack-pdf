package dev.pdfviewer

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.zip.Inflater

/**
 * A small reader for the structure of a PDF: enough for the table of contents and for copying pages
 * into a new file. Android offers neither. It never draws anything.
 *
 * PDF values are represented as: null, Boolean, [Name], [Raw] (numbers and strings, kept as written),
 * [Ref], List, [Dict] and [Stream].
 *
 * With [repair], a file with a broken index is searched from start to end, which takes a while for big ones.
 */
class PdfFile(private val data: ByteBuffer, repair: Boolean = true) {
    data class Name(val raw: String)
    class Raw(val bytes: ByteArray) {
        val text get() = String(bytes, Charsets.ISO_8859_1)
        val int get() = text.toDoubleOrNull()?.toInt()
        val isString get() = bytes.isNotEmpty() && (bytes[0] == '('.code.toByte() || bytes[0] == '<'.code.toByte())
    }
    data class Ref(val num: Int, val gen: Int)
    class Dict(val map: LinkedHashMap<String, Any?>) {
        operator fun get(key: String) = map[key]
    }
    class Stream(val dict: Dict, val start: Int, val length: Int)
    class Page(val ref: Ref?, val dict: Dict)
    class OutlineItem(val title: String, val level: Int, val page: Int)
    class Unsupported(message: String) : Exception(message)

    private class Entry(val offset: Int, val container: Int = -1)

    private val entries = HashMap<Int, Entry>()
    private val containers = HashMap<Int, Map<Int, Any?>>()
    private var trailer = Dict(LinkedHashMap())
    private var base = 0

    val isProtected get() = trailer["Encrypt"] != null

    init {
        base = find("%PDF-", 0, minOf(data.limit(), 1024)).coerceAtLeast(0)
        try {
            readXrefs()
            if (root["Pages"] == null) throw Unsupported("no pages")
        } catch (e: Exception) {
            if (!repair) throw e
            rebuild()
        }
    }

    private val root: Dict get() = resolve(trailer["Root"]) as? Dict ?: throw Unsupported("no root")

    // ---- Pages ----

    val pages: List<Page> by lazy {
        val out = ArrayList<Page>()
        val seen = HashSet<Ref>()
        fun walk(node: Any?, inherited: Map<String, Any?>, depth: Int) {
            if (node is Ref && !seen.add(node)) return
            val dict = resolve(node) as? Dict ?: return
            if (depth > 200) throw Unsupported("page tree too deep")
            val here = inherited + INHERITED.mapNotNull { key -> dict[key]?.let { key to it } }
            val kids = resolve(dict["Kids"]) as? List<*>
            if (kids != null && (dict["Type"] as? Name)?.raw != "Page") {
                kids.forEach { walk(it, here, depth + 1) }
            } else {
                out += Page(node as? Ref, Dict(LinkedHashMap(here + dict.map)))
            }
        }
        walk(root["Pages"], emptyMap(), 0)
        out
    }

    /** Width and height in points, worked out the way Android's renderer does it; null if that is not certain. */
    fun pageSize(index: Int): Pair<Int, Int>? {
        val page = pages[index].dict
        val media = box(page["MediaBox"]) ?: floatArrayOf(0f, 0f, 612f, 792f)
        val crop = box(page["CropBox"]) ?: media
        val width = minOf(media[2], crop[2]) - maxOf(media[0], crop[0])
        val height = minOf(media[3], crop[3]) - maxOf(media[1], crop[1])
        if (!(width >= 1f && height >= 1f)) return null
        val sideways = ((resolve(page["Rotate"]) as? Raw)?.int ?: 0) / 90 % 2 != 0
        return if (sideways) height.toInt() to width.toInt() else width.toInt() to height.toInt()
    }

    /** Left, bottom, right, top; null if missing or empty. */
    private fun box(value: Any?): FloatArray? {
        val sides = (resolve(value) as? List<*>)?.map { (resolve(it) as? Raw)?.text?.toFloatOrNull() ?: 0f }
        if (sides == null || sides.size != 4) return null
        val (x0, y0, x1, y1) = sides
        val box = floatArrayOf(minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1))
        return box.takeIf { it[2] > it[0] && it[3] > it[1] }
    }

    // ---- Table of contents ----

    /** Cheap check, without walking through the file. */
    val hasOutline get() = !isProtected && (resolve(root["Outlines"]) as? Dict)?.get("First") != null

    fun outline(): List<OutlineItem> {
        if (!hasOutline) return emptyList()
        val pageOf = HashMap<Ref, Int>()
        pages.forEachIndexed { i, page -> page.ref?.let { pageOf[it] = i } }
        val names by lazy { namedDestinations() }

        fun target(value: Any?, hops: Int = 0): Int? = when (val dest = resolve(value)) {
            is List<*> -> when (val page = dest.firstOrNull()) {
                is Ref -> pageOf[page]
                is Raw -> page.int
                else -> null
            }
            is Name -> if (hops > 5) null else target((resolve(root["Dests"]) as? Dict)?.get(dest.raw), hops + 1)
            is Raw -> if (hops > 5) null else target(names[text(dest)], hops + 1)
            is Dict -> if (hops > 5) null else target(dest["D"], hops + 1)
            else -> null
        }

        val out = ArrayList<OutlineItem>()
        val seen = HashSet<Ref>()
        fun walk(first: Any?, level: Int) {
            var next = first
            while (next is Ref && seen.add(next) && out.size < 20_000) {
                val item = resolve(next) as? Dict ?: return
                val action = resolve(item["A"]) as? Dict
                val page = item["Dest"]?.let { target(it) } ?: action?.get("D")?.let { target(it) }
                val title = (resolve(item["Title"]) as? Raw)?.let(::text)?.trim().orEmpty()
                if (page != null && page in pages.indices && title.isNotEmpty()) out += OutlineItem(title, level, page)
                if (level < 30) walk(item["First"], level + 1)
                next = item["Next"]
            }
        }
        walk((resolve(root["Outlines"]) as Dict)["First"], 0)
        return out
    }

    private fun namedDestinations(): Map<String, Any?> {
        val out = HashMap<String, Any?>()
        val seen = HashSet<Any>()
        fun walk(node: Any?) {
            if (node is Ref && !seen.add(node)) return
            val dict = resolve(node) as? Dict ?: return
            (resolve(dict["Names"]) as? List<*>)?.chunked(2)?.forEach { pair ->
                (resolve(pair[0]) as? Raw)?.let { out[text(it)] = pair.getOrNull(1) }
            }
            (resolve(dict["Kids"]) as? List<*>)?.forEach(::walk)
        }
        walk((resolve(root["Names"]) as? Dict)?.get("Dests"))
        return out
    }

    // ---- Copying pages ----

    /** Writes a new PDF with only [wanted] (0-based) pages. Page content is copied as is, not redrawn. */
    fun writePages(wanted: List<Int>, target: OutputStream) {
        if (isProtected) throw Unsupported("protected")
        val out = Counting(target.buffered(1 shl 16))
        val chosen = wanted.map { pages[it] }
        val newNumber = HashMap<Any, Int>() // Ref, or the Page itself
        val offsets = ArrayList<Long>() // index 0 is object 1
        val todo = ArrayDeque<Ref>()
        fun reserve(): Int { offsets += 0L; return offsets.size }
        val catalog = reserve()
        val tree = reserve()
        val pageNumbers = chosen.map { page -> reserve().also { newNumber[page.ref ?: page] = it } }
        val allPages = pages.mapNotNullTo(HashSet()) { it.ref }

        fun write(value: Any?) {
            when (value) {
                null -> out.text("null")
                is Boolean -> out.text(value.toString())
                is Name -> out.text("/${value.raw}")
                is Raw -> out.write(value.bytes)
                is Ref -> {
                    // Links to pages that are left out lead nowhere; this also keeps those pages from being copied.
                    val number = newNumber[value] ?: if (value in allPages || entries[value.num] == null) null else reserve().also {
                        newNumber[value] = it
                        todo += value
                    }
                    out.text(if (number == null) "null" else "$number 0 R")
                }
                is List<*> -> {
                    out.text("[")
                    value.forEach { write(it); out.text(" ") }
                    out.text("]")
                }
                is Dict -> {
                    out.text("<<")
                    value.map.forEach { (key, v) -> out.text("/$key "); write(v); out.text("\n") }
                    out.text(">>")
                }
                else -> throw Unsupported("nested stream")
            }
        }
        fun obj(number: Int, body: () -> Unit) {
            offsets[number - 1] = out.count
            out.text("$number 0 obj\n")
            body()
            out.text("\nendobj\n")
        }

        out.text("%PDF-1.7\n%\u00e2\u00e3\u00cf\u00d3\n")
        val fields = ArrayList<Ref>()
        val widgets = HashMap<Ref, Dict>()
        chosen.forEachIndexed { i, page ->
            (resolve(page.dict["Annots"]) as? List<*>)?.filterIsInstance<Ref>()?.forEach { ref ->
                val annotation = resolve(ref) as? Dict
                if ((annotation?.get("Subtype") as? Name)?.raw == "Widget") {
                    widgets[ref] = standalone(annotation)
                    fields += ref
                }
            }
            obj(pageNumbers[i]) {
                val map = LinkedHashMap(page.dict.map)
                DROPPED_FROM_PAGE.forEach(map::remove)
                map["Type"] = Name("Page")
                map["Parent"] = New(tree)
                writeWithNew(map, out, ::write)
            }
        }
        obj(tree) {
            out.text("<</Type/Pages/Count ${chosen.size}/Kids[${pageNumbers.joinToString(" ") { "$it 0 R" }}]>>")
        }
        obj(catalog) {
            out.text("<</Type/Catalog/Pages $tree 0 R")
            // Without this, layers that are switched off would become visible.
            root["OCProperties"]?.let { out.text("/OCProperties "); write(it) }
            if (fields.isNotEmpty()) {
                val form = resolve(root["AcroForm"]) as? Dict
                out.text("/AcroForm<</Fields ")
                write(fields)
                listOf("DR", "DA", "NeedAppearances").forEach { key -> form?.get(key)?.let { out.text("/$key "); write(it) } }
                out.text(">>")
            }
            out.text(">>")
        }
        while (todo.isNotEmpty()) {
            val ref = todo.removeFirst()
            val value = widgets[ref] ?: load(ref.num)
            obj(newNumber.getValue(ref)) {
                if (value is Stream) {
                    val map = LinkedHashMap(value.dict.map)
                    map["Length"] = Raw(value.length.toString().toByteArray())
                    write(Dict(map))
                    out.text("\nstream\n")
                    copy(value.start, value.length, out)
                    out.text("\nendstream")
                } else {
                    write(value)
                }
            }
        }
        val xref = out.count
        out.text("xref\n0 ${offsets.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { out.text("%010d 00000 n \n".format(java.util.Locale.ROOT, it)) }
        out.text("trailer\n<</Size ${offsets.size + 1}/Root $catalog 0 R>>\nstartxref\n$xref\n%%EOF\n")
        out.flush()
    }

    /** Already renumbered reference, only used while writing. */
    private class New(val number: Int)

    private fun writeWithNew(map: Map<String, Any?>, out: Counting, write: (Any?) -> Unit) {
        out.text("<<")
        map.forEach { (key, v) ->
            out.text("/$key ")
            if (v is New) out.text("${v.number} 0 R") else write(v)
            out.text("\n")
        }
        out.text(">>")
    }

    /** A form field without its parent, which would pull in the fields of every other page. */
    private fun standalone(widget: Dict): Dict {
        val map = LinkedHashMap(widget.map)
        var parent = resolve(map.remove("Parent")) as? Dict
        var hops = 0
        while (parent != null && hops++ < 20) {
            FIELD_KEYS.forEach { key -> if (key !in map) parent!![key]?.let { map[key] = it } }
            parent = resolve(parent["Parent"]) as? Dict
        }
        return Dict(map)
    }

    private fun copy(start: Int, length: Int, out: OutputStream) {
        val view = data.duplicate()
        view.position(start)
        val chunk = ByteArray(1 shl 16)
        var left = length
        while (left > 0) {
            val n = minOf(left, chunk.size)
            view.get(chunk, 0, n)
            out.write(chunk, 0, n)
            left -= n
        }
    }

    private class Counting(private val out: OutputStream) : OutputStream() {
        var count = 0L
        override fun write(b: Int) { out.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
        override fun flush() = out.flush()
        fun text(s: String) = write(s.toByteArray(Charsets.ISO_8859_1))
    }

    // ---- Objects ----

    fun resolve(value: Any?): Any? {
        var v = value
        var hops = 0
        while (v is Ref) {
            if (hops++ > 30) return null
            v = load(v.num)
        }
        return v
    }

    private fun load(num: Int): Any? {
        val entry = entries[num] ?: return null
        if (entry.container >= 0) return containers.getOrPut(entry.container) { unpack(entry.container) }[num]
        return Parser(base + entry.offset).indirect(num)
    }

    private fun unpack(container: Int): Map<Int, Any?> {
        val entry = entries[container]
        if (entry == null || entry.container >= 0) return emptyMap()
        val stream = Parser(base + entry.offset).indirect(container) as? Stream ?: return emptyMap()
        val bytes = decode(stream)
        val count = (resolve(stream.dict["N"]) as? Raw)?.int ?: return emptyMap()
        val first = (resolve(stream.dict["First"]) as? Raw)?.int ?: return emptyMap()
        val inner = ByteBuffer.wrap(bytes)
        val header = Parser(0, inner)
        val index = List(count) { (header.value() as Raw).int!! to (header.value() as Raw).int!! }
        return index.associate { (num, offset) -> num to Parser(first + offset, inner).value() }
    }

    private fun decode(stream: Stream): ByteArray {
        val filter = resolve(stream.dict["Filter"]).let { if (it is List<*>) resolve(it.singleOrNull() ?: throw Unsupported("filters")) else it }
        val raw = ByteArray(stream.length).also { val v = data.duplicate(); v.position(stream.start); v.get(it) }
        if (filter == null) return raw
        if ((filter as? Name)?.raw !in listOf("FlateDecode", "Fl")) throw Unsupported("filter")
        val inflater = Inflater()
        val out = ByteArrayOutputStream(raw.size * 4)
        try {
            inflater.setInput(raw)
            val chunk = ByteArray(1 shl 14)
            while (!inflater.finished()) {
                val n = inflater.inflate(chunk)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                out.write(chunk, 0, n)
                if (out.size() > MAX_DECODED) throw Unsupported("too large")
            }
        } finally {
            inflater.end()
        }
        val parms = resolve(stream.dict["DecodeParms"]).let { if (it is List<*>) resolve(it.firstOrNull()) else it } as? Dict
        fun parm(key: String, default: Int) = (resolve(parms?.get(key)) as? Raw)?.int ?: default
        val predictor = parm("Predictor", 1)
        if (predictor == 1) return out.toByteArray()
        if (predictor < 10) throw Unsupported("predictor")
        return unpredict(out.toByteArray(), parm("Columns", 1) * parm("Colors", 1) * parm("BitsPerComponent", 8) / 8)
    }

    private fun unpredict(input: ByteArray, row: Int): ByteArray {
        val rows = input.size / (row + 1)
        val out = ByteArray(rows * row)
        for (r in 0 until rows) {
            val kind = input[r * (row + 1)].toInt()
            for (c in 0 until row) {
                val x = input[r * (row + 1) + 1 + c].toInt() and 255
                val left = if (c > 0) out[r * row + c - 1].toInt() and 255 else 0
                val up = if (r > 0) out[(r - 1) * row + c].toInt() and 255 else 0
                val corner = if (r > 0 && c > 0) out[(r - 1) * row + c - 1].toInt() and 255 else 0
                val guess = when (kind) {
                    1 -> left
                    2 -> up
                    3 -> (left + up) / 2
                    4 -> {
                        val p = left + up - corner
                        val a = kotlin.math.abs(p - left); val b = kotlin.math.abs(p - up); val d = kotlin.math.abs(p - corner)
                        if (a <= b && a <= d) left else if (b <= d) up else corner
                    }
                    else -> 0
                }
                out[r * row + c] = (x + guess).toByte()
            }
        }
        return out
    }

    // ---- Cross-reference data ----

    private fun readXrefs() {
        val tail = (data.limit() - 2048).coerceAtLeast(0)
        val at = findLast("startxref", tail)
        if (at < 0) throw Unsupported("no startxref")
        var next: Int? = (Parser(at + 9).value() as Raw).int
        val seen = HashSet<Int>()
        var newest: Dict? = null
        while (next != null && seen.add(next)) {
            val parser = Parser(base + next)
            val dict = if (parser.keyword("xref")) readTable(parser) else readXrefStream(parser)
            if (newest == null) newest = dict
            (dict["XRefStm"] as? Raw)?.int?.let { if (seen.add(it)) readXrefStream(Parser(base + it)) }
            next = (dict["Prev"] as? Raw)?.int
        }
        trailer = newest ?: throw Unsupported("no trailer")
    }

    private fun readTable(parser: Parser): Dict {
        while (!parser.keyword("trailer")) {
            val start = (parser.value() as Raw).int!!
            val count = (parser.value() as Raw).int!!
            for (i in 0 until count) {
                val offset = (parser.value() as Raw).int!!
                parser.value()
                if (parser.keyword("n")) entries.putIfAbsent(start + i, Entry(offset)) else if (!parser.keyword("f")) throw Unsupported("xref")
            }
        }
        return parser.value() as Dict
    }

    private fun readXrefStream(parser: Parser): Dict {
        val stream = parser.indirect(null) as? Stream ?: throw Unsupported("xref stream")
        val bytes = decode(stream)
        val (w0, w1, w2) = (stream.dict["W"] as List<*>).map { (it as Raw).int!! }
        val size = (stream.dict["Size"] as Raw).int!!
        val index = (stream.dict["Index"] as? List<*>)?.map { (it as Raw).int!! } ?: listOf(0, size)
        var at = 0
        fun field(width: Int): Int { var v = 0L; repeat(width) { v = (v shl 8) or (bytes[at++].toLong() and 255) }; return v.toInt() }
        for ((start, count) in index.chunked(2).map { it[0] to it[1] }) {
            for (num in start until start + count) {
                if (at + w0 + w1 + w2 > bytes.size) break
                val type = if (w0 == 0) 1 else field(w0)
                val a = field(w1)
                field(w2)
                when (type) {
                    1 -> entries.putIfAbsent(num, Entry(a))
                    2 -> entries.putIfAbsent(num, Entry(0, container = a))
                    else -> Unit
                }
            }
        }
        return stream.dict
    }

    /** For files with a broken index: looks for the objects themselves. */
    private fun rebuild() {
        entries.clear()
        containers.clear()
        base = 0
        val packed = ArrayList<Int>()
        var found: Dict? = null
        var at = find("obj", 0, data.limit())
        while (at >= 0) {
            objectBefore(at)?.let { (num, start) -> entries[num] = Entry(start) }
            at = find("obj", at + 3, data.limit())
        }
        for ((num, entry) in entries.toList()) {
            val head = String(ByteArray(minOf(400, data.limit() - entry.offset)) { data.get(entry.offset + it) }, Charsets.ISO_8859_1)
            if ("/ObjStm" in head) packed += num
            if ("/Catalog" in head) found = Dict(linkedMapOf("Root" to Ref(num, 0)))
        }
        for (container in packed) {
            val content = try { unpack(container) } catch (e: Exception) { continue }
            containers[container] = content
            content.forEach { (num, value) ->
                entries.putIfAbsent(num, Entry(0, container))
                if (((value as? Dict)?.get("Type") as? Name)?.raw == "Catalog" && found == null) found = Dict(linkedMapOf("Root" to Ref(num, 0)))
            }
        }
        if (find("/Encrypt", 0, data.limit()) >= 0) found?.map?.put("Encrypt", true)
        trailer = found ?: throw Unsupported("not a readable PDF")
    }

    /** Reads backwards from "obj" over "12 0 ". */
    private fun objectBefore(at: Int): Pair<Int, Int>? {
        var i = at - 1
        fun spaces(): Boolean { val from = i; while (i >= 0 && isSpace(data.get(i).toInt())) i--; return i < from }
        fun digits(): String { val end = i; while (i >= 0 && data.get(i) in ZERO..NINE) i--; return String(ByteArray(end - i) { data.get(i + 1 + it) }) }
        if (!spaces()) return null
        if (digits().isEmpty() || !spaces()) return null
        val num = digits()
        return num.toIntOrNull()?.let { it to i + 1 }
    }

    private fun find(word: String, from: Int, to: Int): Int {
        val w = word.toByteArray()
        outer@ for (i in from..to - w.size) {
            for (j in w.indices) if (data.get(i + j) != w[j]) continue@outer
            return i
        }
        return -1
    }

    private fun findLast(word: String, from: Int): Int {
        var last = -1
        var at = find(word, from, data.limit())
        while (at >= 0) { last = at; at = find(word, at + 1, data.limit()) }
        return last
    }

    // ---- Syntax ----

    private inner class Parser(var pos: Int, val src: ByteBuffer = data) {
        init { if (pos < 0 || pos >= src.limit()) throw Unsupported("bad offset") }

        private fun peek(ahead: Int = 0) = if (pos + ahead < src.limit()) src.get(pos + ahead).toInt() and 255 else -1

        private fun skipSpace() {
            while (true) {
                val c = peek()
                if (c == '%'.code) while (peek() != 10 && peek() != 13 && peek() != -1) pos++ else if (isSpace(c)) pos++ else return
            }
        }

        fun keyword(word: String): Boolean {
            skipSpace()
            for (i in word.indices) if (peek(i) != word[i].code) return false
            val after = peek(word.length)
            if (after != -1 && !isSpace(after) && !isDelimiter(after)) return false
            pos += word.length
            return true
        }

        fun indirect(expected: Int?): Any? {
            val num = (value(false) as? Raw)?.int ?: throw Unsupported("object")
            value(false)
            if (!keyword("obj")) throw Unsupported("obj")
            if (expected != null && num != expected) throw Unsupported("wrong object")
            val value = value()
            if (value !is Dict || !keyword("stream")) return value
            if (peek() == 13) pos++
            if (peek() == 10) pos++
            val start = pos
            val length = (resolve(value["Length"]) as? Raw)?.int
            if (length != null && length >= 0 && start + length.toLong() < src.limit()) {
                pos = start + length
                if (keyword("endstream")) return Stream(value, start, length)
            }
            val end = find("endstream", start, src.limit())
            if (end < 0) throw Unsupported("stream without end")
            return Stream(value, start, end - start)
        }

        fun value(allowRef: Boolean = true, depth: Int = 0): Any? {
            if (depth > 100) throw Unsupported("too deep")
            skipSpace()
            val start = pos
            when (val c = peek()) {
                -1 -> throw Unsupported("end")
                '/'.code -> {
                    pos++
                    while (peek() != -1 && !isSpace(peek()) && !isDelimiter(peek())) pos++
                    return Name(String(slice(start + 1), Charsets.ISO_8859_1))
                }
                '('.code -> {
                    var open = 0
                    do {
                        when (peek()) {
                            -1 -> throw Unsupported("string")
                            '\\'.code -> pos++
                            '('.code -> open++
                            ')'.code -> open--
                        }
                        pos++
                    } while (open > 0)
                    return Raw(slice(start))
                }
                '['.code -> {
                    pos++
                    val list = ArrayList<Any?>()
                    while (true) {
                        skipSpace()
                        if (peek() == ']'.code) { pos++; return list }
                        list += value(true, depth + 1)
                    }
                }
                '<'.code -> {
                    if (peek(1) != '<'.code) {
                        while (peek() != '>'.code) { if (peek() == -1) throw Unsupported("hex"); pos++ }
                        pos++
                        return Raw(slice(start))
                    }
                    pos += 2
                    val map = LinkedHashMap<String, Any?>()
                    while (true) {
                        skipSpace()
                        if (peek() == '>'.code && peek(1) == '>'.code) { pos += 2; return Dict(map) }
                        val key = value(true, depth + 1) as? Name ?: throw Unsupported("key")
                        map[key.raw] = value(true, depth + 1)
                    }
                }
                else -> {
                    while (peek() != -1 && !isSpace(peek()) && !isDelimiter(peek())) pos++
                    if (pos == start) throw Unsupported("unexpected '${c.toChar()}'")
                    val word = slice(start)
                    val text = String(word, Charsets.ISO_8859_1)
                    if (text == "true") return true
                    if (text == "false") return false
                    if (text == "null") return null
                    if (text[0] !in "+-.0123456789") throw Unsupported("keyword $text")
                    if (allowRef && text.all { it in '0'..'9' }) reference(text)?.let { return it }
                    return Raw(word)
                }
            }
        }

        private fun reference(num: String): Ref? {
            val back = pos
            skipSpace()
            val from = pos
            while (peek() in '0'.code..'9'.code) pos++
            if (pos > from && pos - from < 6) {
                val gen = String(slice(from)).toInt()
                if (keyword("R")) return Ref(num.toIntOrNull() ?: throw Unsupported("ref"), gen)
            }
            pos = back
            return null
        }

        private fun slice(from: Int) = ByteArray(pos - from) { src.get(from + it) }
    }

    companion object {
        private val INHERITED = listOf("Resources", "MediaBox", "CropBox", "Rotate")
        private val DROPPED_FROM_PAGE = listOf("Parent", "StructParents", "B", "Metadata", "PieceInfo", "Thumb")
        private val FIELD_KEYS = listOf("FT", "V", "DV", "Ff", "DA", "Q", "MaxLen", "Opt", "T", "I", "TI")
        private const val MAX_DECODED = 200 shl 20
        private const val ZERO = '0'.code.toByte()
        private const val NINE = '9'.code.toByte()

        private fun isSpace(c: Int) = c == 32 || c == 10 || c == 13 || c == 9 || c == 12 || c == 0
        private fun isDelimiter(c: Int) = c >= 0 && c.toChar() in "()<>[]{}/%"

        /** Decodes a PDF text string. */
        fun text(raw: Raw): String {
            val bytes = unescape(raw.bytes)
            fun at(i: Int) = bytes.getOrElse(i) { 0 }.toInt() and 255
            return when {
                at(0) == 0xFE && at(1) == 0xFF -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
                at(0) == 0xFF && at(1) == 0xFE -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
                at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF -> String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
                else -> buildString { bytes.forEach { append(DOC_ENCODING[it.toInt() and 255] ?: (it.toInt() and 255).toChar()) } }
            }
        }

        private val DOC_ENCODING: Map<Int, Char> =
            "•†‡…—–ƒ⁄‹›−‰„“”‘’‚™ﬁﬂŁŒŠŸŽıłœšž".withIndex().associate { (i, c) -> 0x80 + i to c } + (0xA0 to '€')

        private fun unescape(raw: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(raw.size)
            if (raw[0] == '<'.code.toByte()) {
                val digits = raw.map { Character.digit(it.toInt().toChar(), 16) }.filter { it >= 0 }
                digits.chunked(2).forEach { out.write(it[0] * 16 + it.getOrElse(1) { 0 }) }
                return out.toByteArray()
            }
            var i = 1
            while (i < raw.size - 1) {
                val c = raw[i++].toInt() and 255
                if (c != '\\'.code) { out.write(c); continue }
                when (val e = (raw[i++].toInt() and 255).toChar()) {
                    'n' -> out.write(10)
                    'r' -> out.write(13)
                    't' -> out.write(9)
                    'b' -> out.write(8)
                    'f' -> out.write(12)
                    '\r' -> if (raw[i] == 10.toByte()) i++
                    '\n' -> Unit
                    in '0'..'7' -> {
                        var v = e - '0'
                        repeat(2) { if (i < raw.size - 1 && raw[i] in ZERO..'7'.code.toByte()) v = v * 8 + (raw[i++] - ZERO) }
                        out.write(v)
                    }
                    else -> out.write(e.code)
                }
            }
            return out.toByteArray()
        }

        /** The opposite of [parsePages]: "1-3, 5". */
        fun formatPages(pages: List<Int>): String {
            val runs = ArrayList<IntRange>()
            pages.forEach { p -> if (runs.lastOrNull()?.last == p - 1) runs += runs.removeAt(runs.lastIndex).first..p else runs += p..p }
            return runs.joinToString(", ") { if (it.first == it.last) "${it.first + 1}" else "${it.first + 1}-${it.last + 1}" }
        }

        /** Reads "1-3, 5, 8-" (1-based) as 0-based page numbers in file order; null if it makes no sense. */
        fun parsePages(input: String, count: Int): List<Int>? {
            val out = sortedSetOf<Int>()
            for (part in input.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }) {
                val ends = part.split('-', '–').map { it.trim() }
                if (ends.size > 2) return null
                val from = if (ends[0].isEmpty() && ends.size == 2) 1 else ends[0].toIntOrNull() ?: return null
                val to = if (ends.size == 1) from else if (ends[1].isEmpty()) count else ends[1].toIntOrNull() ?: return null
                if (from < 1 || to > count || from > to) return null
                (from..to).forEach { out += it - 1 }
            }
            return out.toList().ifEmpty { null }
        }
    }
}
