package cn.kylebing.meifeng.wubi.data

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 码表备注和调权用的 YAML 索引。打字和部署走 librime，不从这里出候选。
 * 常驻只缓存带第四列备注的少量词条；同码查询、排序和改权按需流式扫描 UTF-8 字节，
 * 不在堆上保留全量五笔/拼音前缀倒排表，也不在加词时全表重排。
 */
class DictIndex private constructor() {
    data class Entry(
        val text: String,
        val code: String,
        val weight: Int,
        val note: String,
        val source: Int, // 3 用户 / 2 扩展 / 1 主 / 0 拼音
        val fileName: String,
        val lineIndex: Int,
        // 收集顺序：import_tables 在前，主词库正文在后；同权重时靠它稳住词序
        val ordinal: Long
    )

    private data class NoteEntry(
        val code: String,
        val weight: Int,
        val note: String,
        val ordinal: Long
    )

    private data class DictSlice(val file: File, val source: Int, val band: Int)

    private data class CachedHeader(
        val path: String = "",
        val stamp: String = "",
        val sortByWeight: Boolean = true,
        val importFileNames: List<String> = emptyList()
    )

    private class LineCols {
        var c0Start = 0
        var c0End = 0
        var c1Start = 0
        var c1End = 0
        var hasNonEmptyFourth = false
    }

    private val lock = Any()
    private val preloadRunning = AtomicBoolean(false)
    @Volatile private var loaded = false
    private var notesStamp = ""
    private var notesByText = HashMap<String, MutableList<NoteEntry>>()
    private var mainHeader = CachedHeader()

    fun ensureLoaded() {
        synchronized(lock) {
            reloadNotesIfNeededLocked()
            loaded = true
        }
    }

    // 备注索引和 librime 装码表同时进行，打字线程不再等它
    fun preload() {
        if (loaded) return
        if (!preloadRunning.compareAndSet(false, true)) return
        Thread({
            try {
                ensureLoaded()
                WubiEngine.shared.post { WubiEngine.shared.notifyDictionaryReady() }
            } finally {
                preloadRunning.set(false)
            }
        }, "dict-index").start()
    }

    // 索引还在建时返回 null，调用方先显示没有备注的候选；若刚被清理则异步补建
    fun notesIfLoaded(texts: List<String>, preedit: String): List<String>? {
        if (texts.isEmpty()) return emptyList()
        if (!loaded) {
            preload()
            return null
        }
        return displayNotes(texts, preedit)
    }

    // 释放可重建缓存（重部署前或系统低内存时调用）
    fun invalidate() {
        synchronized(lock) {
            loaded = false
            notesStamp = ""
            notesByText = HashMap()
            mainHeader = CachedHeader()
        }
    }

    fun reload() {
        synchronized(lock) {
            loaded = false
            notesStamp = ""
            notesByText = HashMap()
            mainHeader = CachedHeader()
            reloadNotesIfNeededLocked()
            loaded = true
        }
    }

    // 用户词变动后只清轻量缓存，不再全表遍历/排序数万个前缀列表
    fun reloadUser() {
        invalidate()
    }

    fun exact(code: String): List<Entry> {
        val key = code.lowercase()
        val target = key.toByteArray(Charsets.UTF_8)
        if (target.isEmpty()) return emptyList()

        val (slices, sortByWeight) = synchronized(lock) { currentSlicesLocked() }
        val result = ArrayList<Entry>()
        val seenTexts = HashSet<String>()
        val cols = LineCols()

        for (slice in slices) {
            val baseOrdinal = slice.band.toLong() * ORDINAL_BAND
            var bodyIndex = 0L
            scanBodyLines(slice.file) { buf, len, lineIndex ->
                val ordinal = baseOrdinal + bodyIndex++
                if (!extractColumns(buf, len, cols)) return@scanBodyLines true
                val matches = asciiLowerEquals(buf, cols.c1Start, cols.c1End, target) ||
                    asciiLowerEquals(buf, cols.c0Start, cols.c0End, target)
                if (!matches) return@scanBodyLines true
                val line = String(buf, 0, len, Charsets.UTF_8)
                val parsed = UserDictWriter.parseEntryLine(line) ?: return@scanBodyLines true
                if (parsed.code != key) return@scanBodyLines true
                // 同一词条+编码只保留收集顺序更早的一条
                if (!seenTexts.add(parsed.text)) return@scanBodyLines true
                result.add(
                    Entry(
                        text = parsed.text,
                        code = parsed.code,
                        weight = parsed.weight ?: 0,
                        note = parsed.note,
                        source = slice.source,
                        fileName = slice.file.name,
                        lineIndex = lineIndex,
                        ordinal = ordinal
                    )
                )
                true
            }
        }

        if (sortByWeight) {
            result.sortWith(
                compareByDescending<Entry> { rankWeight(it.weight) }
                    .thenBy { it.ordinal }
            )
        }
        return result
    }

    fun preferredHit(text: String, preedit: String): DictHit? {
        if (text.isEmpty()) return null
        return preferredHits(listOf(text), preedit)[text]
    }

    // 批量查多个候选的最佳命中，一次流式扫描码表（候选排序面板用）
    fun preferredHits(texts: List<String>, preedit: String): Map<String, DictHit> {
        val unique = ArrayList<String>(texts.size)
        val targetSet = HashSet<String>(texts.size * 2)
        val targetBytes = ArrayList<ByteArray>(texts.size)
        for (text in texts) {
            if (text.isNotEmpty() && targetSet.add(text)) {
                unique.add(text)
                targetBytes.add(text.toByteArray(Charsets.UTF_8))
            }
        }
        if (targetBytes.isEmpty()) return emptyMap()

        val fullCode = preedit.lowercase().filter { it.isLetter() }
        val shortCode = if (fullCode.length > 4) fullCode.take(4) else fullCode
        val minPrefixBytes = shortCode.toByteArray(Charsets.UTF_8)

        val (slices, _) = synchronized(lock) { currentSlicesLocked() }
        val matched = HashMap<String, MutableList<Entry>>()
        val seenPairs = HashSet<String>()
        val cols = LineCols()

        for (slice in slices) {
            val baseOrdinal = slice.band.toLong() * ORDINAL_BAND
            var bodyIndex = 0L
            scanBodyLines(slice.file) { buf, len, lineIndex ->
                val ordinal = baseOrdinal + bodyIndex++
                if (!extractColumns(buf, len, cols)) return@scanBodyLines true
                var textHit = false
                for (i in 0 until targetBytes.size) {
                    val target = targetBytes[i]
                    if (bytesEqual(buf, cols.c0Start, cols.c0End, target) ||
                        bytesEqual(buf, cols.c1Start, cols.c1End, target)
                    ) {
                        textHit = true
                        break
                    }
                }
                if (!textHit) return@scanBodyLines true
                if (minPrefixBytes.isNotEmpty()) {
                    val prefixHit = asciiLowerStartsWith(buf, cols.c1Start, cols.c1End, minPrefixBytes) ||
                        asciiLowerStartsWith(buf, cols.c0Start, cols.c0End, minPrefixBytes)
                    if (!prefixHit) return@scanBodyLines true
                }
                val line = String(buf, 0, len, Charsets.UTF_8)
                val parsed = UserDictWriter.parseEntryLine(line) ?: return@scanBodyLines true
                if (parsed.text !in targetSet) return@scanBodyLines true
                if (shortCode.isNotEmpty() && !parsed.code.startsWith(shortCode)) return@scanBodyLines true
                // 同一词条+编码只保留收集顺序更早的一条
                if (!seenPairs.add(parsed.text + "\t" + parsed.code)) return@scanBodyLines true
                matched.getOrPut(parsed.text) { ArrayList(4) }.add(
                    Entry(
                        text = parsed.text,
                        code = parsed.code,
                        weight = parsed.weight ?: 0,
                        note = parsed.note,
                        source = slice.source,
                        fileName = slice.file.name,
                        lineIndex = lineIndex,
                        ordinal = ordinal
                    )
                )
                true
            }
        }

        val out = HashMap<String, DictHit>(matched.size)
        for (text in unique) {
            val list = matched[text] ?: continue
            val hasFull = fullCode.length > shortCode.length && list.any { it.code.startsWith(fullCode) }
            val activePrefix = if (hasFull) fullCode else shortCode
            var best: Entry? = null
            for (entry in list) {
                if (activePrefix.isNotEmpty() && !entry.code.startsWith(activePrefix)) continue
                val current = best
                if (current == null || ranksBefore(entry, current)) best = entry
            }
            if (best != null) {
                out[text] = DictHit(best.text, best.code, best.weight, best.note, best.fileName, best.lineIndex)
            }
        }
        return out
    }

    fun updateWeight(hit: DictHit, newWeight: Int) {
        val file = File(AppPaths.userDir, hit.fileName)
        if (!file.exists() || hit.lineIndex < 0) return
        val rawLine = readLineAt(file, hit.lineIndex) ?: return
        val old = UserDictWriter.parseEntryLine(rawLine) ?: return
        val note = old.note
        val replacement = if (note.isEmpty()) {
            "${old.text}\t${old.code}\t$newWeight"
        } else {
            "${old.text}\t${old.code}\t$newWeight\t$note"
        }
        if (replaceLines(file, mapOf(hit.lineIndex to replacement))) {
            UserDictWriter.markNeedsDeploy()
            invalidate()
        }
    }

    // 流式读取指定 0-based 行（不含行尾 \r/\n），避免把 1.3MB 主词库全读成 String 列表
    fun readLineAt(file: File, targetLine: Int): String? {
        if (!file.exists() || targetLine < 0) return null
        var currentLine = 0
        val out = ByteArrayOutputStream(128)
        BufferedInputStream(FileInputStream(file), IO_BUFFER_SIZE).use { input ->
            val chunk = ByteArray(IO_BUFFER_SIZE)
            while (true) {
                val read = input.read(chunk)
                if (read <= 0) break
                for (i in 0 until read) {
                    val b = chunk[i]
                    if (b == LF) {
                        if (currentLine == targetLine) {
                            return stripTrailingCr(out)
                        }
                        currentLine++
                        if (currentLine > targetLine) return null
                    } else if (currentLine == targetLine) {
                        out.write(b.toInt())
                    }
                }
            }
        }
        return if (currentLine == targetLine && out.size() > 0) stripTrailingCr(out) else null
    }

    // 流式替换指定 0-based 行并保留原有行尾换行符，原子写回
    fun replaceLines(file: File, updates: Map<Int, String>): Boolean {
        if (!file.exists() || updates.isEmpty()) return false
        val parent = file.parentFile ?: return false
        val tmp = File(parent, "${file.name}.tmp.${System.nanoTime()}")
        var currentLine = 0
        var modified = false
        val lineBuf = ByteArrayOutputStream(128)
        var ok = false
        try {
            BufferedInputStream(FileInputStream(file), IO_BUFFER_SIZE).use { input ->
                BufferedOutputStream(FileOutputStream(tmp), IO_BUFFER_SIZE).use { output ->
                    fun flushLine(hasLf: Boolean) {
                        val replacement = updates[currentLine]
                        if (replacement != null) {
                            val hadCr = lineBuf.size() > 0 && lineBuf.toByteArray()[lineBuf.size() - 1] == CR
                            output.write(replacement.toByteArray(Charsets.UTF_8))
                            if (hadCr) output.write(CR.toInt())
                            modified = true
                        } else {
                            lineBuf.writeTo(output)
                        }
                        if (hasLf) output.write(LF.toInt())
                        lineBuf.reset()
                        currentLine++
                    }

                    val chunk = ByteArray(IO_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(chunk)
                        if (read <= 0) break
                        var segStart = 0
                        for (i in 0 until read) {
                            if (chunk[i] == LF) {
                                val count = i - segStart
                                if (count > 0) lineBuf.write(chunk, segStart, count)
                                flushLine(hasLf = true)
                                segStart = i + 1
                            }
                        }
                        val tail = read - segStart
                        if (tail > 0) lineBuf.write(chunk, segStart, tail)
                    }
                    if (lineBuf.size() > 0) {
                        flushLine(hasLf = false)
                    }
                }
            }
            if (!modified) {
                tmp.delete()
                return false
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            ok = true
            return true
        } finally {
            if (!ok) tmp.delete()
        }
    }

    fun displayNotes(texts: List<String>, preedit: String): List<String> {
        if (texts.isEmpty()) return emptyList()
        synchronized(lock) {
            reloadNotesIfNeededLocked()
            loaded = true
            if (notesByText.isEmpty()) return List(texts.size) { "" }
            val prefix = preedit.lowercase().filter { it.isLetter() }
            val shortPrefix = if (prefix.length > 4) prefix.take(4) else prefix
            return texts.map { text ->
                val list = notesByText[text] ?: return@map ""
                val hasFull = prefix.isNotEmpty() && list.any { it.code.startsWith(prefix) }
                val active = when {
                    hasFull -> prefix
                    shortPrefix.isNotEmpty() && list.any { it.code.startsWith(shortPrefix) } -> shortPrefix
                    else -> ""
                }
                if (prefix.isNotEmpty() && active.isEmpty()) return@map ""
                var best: NoteEntry? = null
                for (entry in list) {
                    if (active.isNotEmpty() && !entry.code.startsWith(active)) continue
                    val current = best
                    if (current == null || ranksBeforeNote(entry, current)) best = entry
                }
                best?.note.orEmpty()
            }
        }
    }

    private fun reloadNotesIfNeededLocked() {
        val (slices, _) = currentSlicesLocked()
        val nextStamp = buildString {
            for (slice in slices) {
                append(slice.file.absolutePath)
                append('|')
                append(slice.file.lastModified())
                append('|')
                append(slice.file.length())
                append('\n')
            }
        }
        if (nextStamp == notesStamp) return

        // 先释放旧表再重建
        notesByText = HashMap()
        notesStamp = ""

        val notes = HashMap<String, MutableList<NoteEntry>>()
        val seenPairs = HashSet<String>()
        val cols = LineCols()
        for (slice in slices) {
            val baseOrdinal = slice.band.toLong() * ORDINAL_BAND
            var bodyIndex = 0L
            scanBodyLines(slice.file) { buf, len, _ ->
                val ordinal = baseOrdinal + bodyIndex++
                if (!extractColumns(buf, len, cols) || !cols.hasNonEmptyFourth) return@scanBodyLines true
                val line = String(buf, 0, len, Charsets.UTF_8)
                val parsed = UserDictWriter.parseEntryLine(line) ?: return@scanBodyLines true
                if (parsed.note.isEmpty()) return@scanBodyLines true
                if (!seenPairs.add(parsed.text + "\t" + parsed.code)) return@scanBodyLines true
                notes.getOrPut(parsed.text) { ArrayList(2) }.add(
                    NoteEntry(parsed.code, parsed.weight ?: 0, parsed.note, ordinal)
                )
                true
            }
        }
        notesByText = notes
        notesStamp = nextStamp
        if (!AppPaths.charMapFile.exists()) {
            runCatching { WubiDictEncoder.rebuildCharMap() }
        }
    }

    private fun currentSlicesLocked(): Pair<List<DictSlice>, Boolean> {
        val main = AppPaths.mainDictFile
        val dir = main.parentFile ?: AppPaths.userDir
        val header = if (main.exists()) {
            val stamp = "${main.lastModified()}|${main.length()}"
            if (mainHeader.path == main.absolutePath && mainHeader.stamp == stamp) {
                mainHeader
            } else {
                val parsed = readMainHeader(main)
                mainHeader = parsed
                parsed
            }
        } else {
            CachedHeader()
        }
        val slices = ArrayList<DictSlice>(header.importFileNames.size + 1)
        header.importFileNames.forEachIndexed { band, name ->
            val file = File(dir, name)
            if (file.exists()) slices.add(DictSlice(file, dictSource(file), band))
        }
        if (main.exists()) slices.add(DictSlice(main, 1, header.importFileNames.size))
        return slices to header.sortByWeight
    }

    // 只读主词库 YAML 头（到 `...` 或 `columns:` 为止）
    private fun readMainHeader(main: File): CachedHeader {
        var sortByWeight = true
        val names = ArrayList<String>()
        var inList = false
        runCatching {
            main.bufferedReader().useLines { lines ->
                for (raw in lines) {
                    val line = raw.trim()
                    if (line == "..." || line.startsWith("columns:")) break
                    if (line.startsWith("sort:")) {
                        val value = line.removePrefix("sort:").substringBefore("#").trim()
                        sortByWeight = value != "original"
                        inList = false
                        continue
                    }
                    if (line.startsWith("import_tables:")) {
                        inList = true
                        continue
                    }
                    if (!inList || line.isEmpty() || line.startsWith("#")) continue
                    if (line.startsWith("-")) {
                        val name = line.trimStart('-').substringBefore("#").trim()
                        if (name.isNotEmpty()) {
                            names.add(if (name.endsWith(".dict.yaml")) name else "$name.dict.yaml")
                        }
                        continue
                    }
                    inList = false
                }
            }
        }
        return CachedHeader(
            path = main.absolutePath,
            stamp = "${main.lastModified()}|${main.length()}",
            sortByWeight = sortByWeight,
            importFileNames = names
        )
    }

    private fun dictSource(file: File): Int {
        val name = file.name
        return when {
            name.contains("user") -> 3
            name.contains("extra") -> 2
            else -> 1
        }
    }

    private fun ranksBefore(a: Entry, b: Entry): Boolean {
        if (a.code.length != b.code.length) return a.code.length < b.code.length
        val weightA = rankWeight(a.weight)
        val weightB = rankWeight(b.weight)
        if (weightA != weightB) return weightA > weightB
        return a.ordinal < b.ordinal
    }

    private fun ranksBeforeNote(a: NoteEntry, b: NoteEntry): Boolean {
        if (a.code.length != b.code.length) return a.code.length < b.code.length
        val weightA = rankWeight(a.weight)
        val weightB = rankWeight(b.weight)
        if (weightA != weightB) return weightA > weightB
        return a.ordinal < b.ordinal
    }

    private fun rankWeight(weight: Int): Int = if (weight > 0) weight else 0

    // MARK: - 字节级流式扫描（仅命中行才解码 String）

    private fun scanBodyLines(
        file: File,
        onLine: (buf: ByteArray, len: Int, lineIndex: Int) -> Boolean
    ) {
        if (!file.exists()) return
        var lineBuf = ByteArray(256)
        var lineLen = 0
        var lineIndex = 0
        var inBody = false
        var sawFrontMatter = false

        fun processCurrentLine(): Boolean {
            val idx = lineIndex++
            var len = lineLen
            lineLen = 0
            if (len > 0 && lineBuf[len - 1] == CR) len--
            if (len == 0) return true

            var lo = 0
            var hi = len
            while (lo < hi && (lineBuf[lo] == SPACE || lineBuf[lo] == TAB)) lo++
            while (hi > lo && (lineBuf[hi - 1] == SPACE || lineBuf[hi - 1] == TAB)) hi--
            if (lo >= hi) return true

            if (!inBody) {
                if (hi - lo == 3 && lineBuf[lo] == DOT && lineBuf[lo + 1] == DOT && lineBuf[lo + 2] == DOT) {
                    inBody = true
                    return true
                }
                if (hi - lo == 3 && lineBuf[lo] == DASH && lineBuf[lo + 1] == DASH && lineBuf[lo + 2] == DASH) {
                    sawFrontMatter = true
                    return true
                }
                if (sawFrontMatter) return true
                if (lineBuf[lo] == HASH) {
                    if (hi - lo >= 2 && lineBuf[lo + 1] == HASH) {
                        inBody = true
                    }
                    return true
                }
                if (!looksLikeYamlHeader(lineBuf, lo, hi)) {
                    inBody = true
                } else {
                    return true
                }
            }

            if (lineBuf[lo] == HASH) return true
            return onLine(lineBuf, len, idx)
        }

        BufferedInputStream(FileInputStream(file), IO_BUFFER_SIZE).use { input ->
            val chunk = ByteArray(IO_BUFFER_SIZE)
            while (true) {
                val read = input.read(chunk)
                if (read <= 0) break
                var segStart = 0
                for (i in 0 until read) {
                    if (chunk[i] == LF) {
                        val count = i - segStart
                        if (count > 0) {
                            if (lineLen + count > lineBuf.size) {
                                lineBuf = lineBuf.copyOf(maxOf(lineBuf.size * 2, lineLen + count))
                            }
                            System.arraycopy(chunk, segStart, lineBuf, lineLen, count)
                            lineLen += count
                        }
                        if (!processCurrentLine()) return
                        segStart = i + 1
                    }
                }
                val tail = read - segStart
                if (tail > 0) {
                    if (lineLen + tail > lineBuf.size) {
                        lineBuf = lineBuf.copyOf(maxOf(lineBuf.size * 2, lineLen + tail))
                    }
                    System.arraycopy(chunk, segStart, lineBuf, lineLen, tail)
                    lineLen += tail
                }
            }
        }
        if (lineLen > 0) {
            processCurrentLine()
        }
    }

    private fun looksLikeYamlHeader(buf: ByteArray, lo: Int, hi: Int): Boolean {
        for (i in lo until hi) {
            if (buf[i] == TAB) return false
        }
        if (buf[lo] == DASH) return hi - lo == 1 || buf[lo + 1] == SPACE
        for (i in lo until hi) {
            val b = buf[i]
            if (b == SPACE) return false
            if (b == COLON) return i + 1 == hi || buf[i + 1] == SPACE
        }
        return false
    }

    private fun extractColumns(buf: ByteArray, len: Int, out: LineCols): Boolean {
        var firstTab = -1
        for (i in 0 until len) {
            if (buf[i] == TAB) {
                firstTab = i
                break
            }
        }
        if (firstTab >= 0) {
            out.c0Start = 0
            out.c0End = firstTab
            val c1Start = firstTab + 1
            var secondTab = -1
            for (i in c1Start until len) {
                if (buf[i] == TAB) {
                    secondTab = i
                    break
                }
            }
            out.c1Start = c1Start
            out.c1End = if (secondTab >= 0) secondTab else len
            var hasFourth = false
            if (secondTab >= 0) {
                var thirdTab = -1
                for (i in secondTab + 1 until len) {
                    if (buf[i] == TAB) {
                        thirdTab = i
                        break
                    }
                }
                if (thirdTab >= 0) {
                    for (i in thirdTab + 1 until len) {
                        val b = buf[i]
                        if (b != SPACE && b != TAB && b != CR) {
                            hasFourth = true
                            break
                        }
                    }
                }
            }
            out.hasNonEmptyFourth = hasFourth
            return true
        }

        // 兼容空格分隔行
        var p = 0
        while (p < len && buf[p] == SPACE) p++
        val c0s = p
        while (p < len && buf[p] != SPACE) p++
        val c0e = p
        if (c0e <= c0s) return false

        while (p < len && buf[p] == SPACE) p++
        val c1s = p
        while (p < len && buf[p] != SPACE) p++
        val c1e = p
        if (c1e <= c1s) return false

        while (p < len && buf[p] == SPACE) p++
        val c2s = p
        while (p < len && buf[p] != SPACE) p++
        val c2e = p
        var hasFourth = false
        if (c2e > c2s) {
            while (p < len && buf[p] == SPACE) p++
            hasFourth = p < len
        }
        out.c0Start = c0s
        out.c0End = c0e
        out.c1Start = c1s
        out.c1End = c1e
        out.hasNonEmptyFourth = hasFourth
        return true
    }

    private fun bytesEqual(buf: ByteArray, start: Int, end: Int, target: ByteArray): Boolean {
        if (end - start != target.size) return false
        for (i in 0 until target.size) {
            if (buf[start + i] != target[i]) return false
        }
        return true
    }

    private fun asciiLowerEquals(buf: ByteArray, start: Int, end: Int, target: ByteArray): Boolean {
        if (end - start != target.size) return false
        for (i in 0 until target.size) {
            var b = buf[start + i].toInt()
            if (b in 65..90) b += 32
            if (b != target[i].toInt()) return false
        }
        return true
    }

    private fun asciiLowerStartsWith(buf: ByteArray, start: Int, end: Int, prefix: ByteArray): Boolean {
        if (end - start < prefix.size) return false
        for (i in 0 until prefix.size) {
            var b = buf[start + i].toInt()
            if (b in 65..90) b += 32
            if (b != prefix[i].toInt()) return false
        }
        return true
    }

    private fun stripTrailingCr(out: ByteArrayOutputStream): String {
        val bytes = out.toByteArray()
        val len = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == CR) bytes.size - 1 else bytes.size
        return String(bytes, 0, len, Charsets.UTF_8)
    }

    companion object {
        val shared = DictIndex()
        private const val ORDINAL_BAND = 10_000_000L
        private const val IO_BUFFER_SIZE = 32 * 1024
        private const val TAB: Byte = '\t'.code.toByte()
        private const val LF: Byte = '\n'.code.toByte()
        private const val CR: Byte = '\r'.code.toByte()
        private const val SPACE: Byte = ' '.code.toByte()
        private const val HASH: Byte = '#'.code.toByte()
        private const val DOT: Byte = '.'.code.toByte()
        private const val DASH: Byte = '-'.code.toByte()
        private const val COLON: Byte = ':'.code.toByte()
    }
}
