package cn.kylebing.meifeng.wubi.data

import java.io.File
import java.util.ArrayDeque
import java.util.PriorityQueue
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * 码表备注和调权用的 YAML 索引。打字和部署走 librime，不从这里出候选。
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

    private val lock = Any()
    private val preloadStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var loaded = false
    private val byPrefix = HashMap<String, MutableList<Entry>>(65536)
    private val pinyinByPrefix = HashMap<String, MutableList<Entry>>(65536)
    private var userEntries = emptyList<Entry>()
    // 主码表 sort:；导入表各自的 sort 不单独生效，和 librime 编进同一张表一样
    private var tableSortByWeight = true
    private var pinyinSortByWeight = true
    private var tableImports = emptyList<File>()
    // 前缀表先不排序，第一次查到这个编码再排，避免启动时把 8 万个列表都排一遍
    private val wubiSorted = HashSet<String>()
    private val pinyinSorted = HashSet<String>()

    fun ensureLoaded() {
        // 排序算法升级后强制重建索引，避免常驻 IME 进程继续用旧词序
        if (loaded && AppPaths.prefs.getInt(SORT_VERSION_KEY, 0) == SORT_VERSION) return
        synchronized(lock) {
            if (loaded && AppPaths.prefs.getInt(SORT_VERSION_KEY, 0) == SORT_VERSION) return
            loadAllLocked()
            loaded = true
            AppPaths.prefs.edit().putInt(SORT_VERSION_KEY, SORT_VERSION).commit()
        }
    }

    // 备注索引和 librime 装码表同时进行，打字线程不再等它
    fun preload() {
        if (loaded && AppPaths.prefs.getInt(SORT_VERSION_KEY, 0) == SORT_VERSION) return
        if (!preloadStarted.compareAndSet(false, true)) return
        Thread({
            ensureLoaded()
            WubiEngine.shared.post { WubiEngine.shared.notifyDictionaryReady() }
        }, "dict-index").start()
    }

    // 索引还在建时返回 null，调用方先显示没有备注的候选
    fun notesIfLoaded(texts: List<String>, preedit: String): List<String>? {
        if (!loaded || AppPaths.prefs.getInt(SORT_VERSION_KEY, 0) != SORT_VERSION) return null
        return displayNotes(texts, preedit)
    }

    fun reload() {
        synchronized(lock) {
            loaded = false
            byPrefix.clear()
            pinyinByPrefix.clear()
            loadAllLocked()
            loaded = true
            AppPaths.prefs.edit().putInt(SORT_VERSION_KEY, SORT_VERSION).commit()
        }
    }

    fun reloadUser() {
        synchronized(lock) {
            ensureLoadedUnlocked()
            // 去掉旧用户词，按 import_tables 里的原位置再灌入
            byPrefix.values.forEach { list -> list.removeAll { it.source == 3 } }
            userEntries = emptyList()
            tableImports.forEachIndexed { band, file ->
                if (dictSource(file) != 3 || !file.exists()) return@forEachIndexed
                val entries = loadFile(file, 3, band)
                userEntries = userEntries + entries
                entries.forEach { put(byPrefix, it) }
            }
            sortAll(byPrefix, tableSortByWeight)
            wubiSorted.clear()
            wubiSorted.addAll(byPrefix.keys)
        }
    }

    private fun ensureLoadedUnlocked() {
        if (!loaded) {
            loadAllLocked()
            loaded = true
        }
    }

    fun lookup(code: String, limit: Int = 200): List<Entry> {
        ensureLoaded()
        val key = code.lowercase()
        if (key.isEmpty()) return emptyList()
        if (key.startsWith("z") && key.length > 1) {
            val py = key.drop(1)
            return synchronized(lock) { sorted(pinyinByPrefix, pinyinSorted, py, pinyinSortByWeight)?.take(limit) ?: emptyList() }
        }
        return synchronized(lock) { sorted(byPrefix, wubiSorted, key, tableSortByWeight)?.take(limit) ?: emptyList() }
    }

    fun exact(code: String): List<Entry> {
        ensureLoaded()
        val key = code.lowercase()
        return synchronized(lock) {
            (sorted(byPrefix, wubiSorted, key, tableSortByWeight) ?: emptyList()).filter { it.code == key }
        }
    }

    fun preferredHit(text: String, preedit: String): DictHit? {
        ensureLoaded()
        val code = preedit.lowercase().filter { it.isLetter() }
        val hit = synchronized(lock) {
            val key = if (byPrefix.containsKey(code)) code else code.take(4)
            val list = byPrefix[key] ?: return@synchronized null
            if (!tableSortByWeight) {
                sorted(byPrefix, wubiSorted, key, false)?.firstOrNull { it.text == text }
            } else {
                // 权重序可以直接比，不必先把这个前缀下的词全部排完
                var best: Entry? = null
                for (entry in list) {
                    if (entry.text != text) continue
                    val current = best
                    if (current == null || ranksBefore(entry, current)) best = entry
                }
                best
            }
        }
        return hit?.let {
            DictHit(it.text, it.code, it.weight, it.note, it.fileName, it.lineIndex)
        }
    }

    fun updateWeight(hit: DictHit, newWeight: Int) {
        val file = File(AppPaths.userDir, hit.fileName)
        if (!file.exists()) return
        val lines = file.readLines().toMutableList()
        if (hit.lineIndex !in lines.indices) return
        val old = UserDictWriter.parseEntryLine(lines[hit.lineIndex]) ?: return
        val updated = old.copy(weight = newWeight)
        val note = updated.note
        lines[hit.lineIndex] = if (note.isEmpty()) {
            "${updated.text}\t${updated.code}\t$newWeight"
        } else {
            "${updated.text}\t${updated.code}\t$newWeight\t$note"
        }
        file.writeText(lines.joinToString("\n", postfix = "\n"))
        UserDictWriter.markNeedsDeploy()
    }

    fun displayNotes(texts: List<String>, preedit: String): List<String> {
        return texts.map { text -> preferredHit(text, preedit)?.note ?: "" }
    }

    private data class DictSlice(val file: File, val source: Int, val band: Int)

    private class BodyLines(val lines: List<String>, val from: Int)

    private data class ParsePart(
        val sliceIndex: Int,
        val source: Int,
        val band: Int,
        val from: Int,
        val entries: List<Entry>
    )

    private fun loadAllLocked() {
        byPrefix.clear()
        pinyinByPrefix.clear()
        val main = AppPaths.mainDictFile
        // 跟 librime DictCompiler 一样：整张表只看主词库的 sort
        tableSortByWeight = readSortByWeight(main)
        tableImports = importTableFiles(main)
        userEntries = emptyList()
        val slices = ArrayList<DictSlice>()
        tableImports.forEachIndexed { band, file ->
            if (file.exists()) slices.add(DictSlice(file, dictSource(file), band))
        }
        if (main.exists()) slices.add(DictSlice(main, 1, tableImports.size))
        val py = File(AppPaths.userDir, "pinyin_simp.dict.yaml")
        val pySort = if (py.exists()) readSortByWeight(py) else true
        // 这台机器 8 个核。按文件读、再按编码首字母分片，避免索引只跑在一个核上
        val cores = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        val pool = Executors.newFixedThreadPool(cores) { runnable ->
            Thread(runnable, "dict-index-worker").apply { isDaemon = true }
        }
        try {
            val wubiParts = slices.map { slice ->
                slice to readBody(slice.file)
            }
            val pinyinLines = if (py.exists()) readBody(py) else null
            // 每个文件再切成多段，8 个核一起解析，而不是一个文件占一个核
            val parseJobs = ArrayList<Callable<ParsePart>>()
            wubiParts.forEachIndexed { sliceIndex, (slice, body) ->
                chunkRanges(body.from, body.lines.size, cores).forEach { (from, to) ->
                    parseJobs.add(Callable {
                        ParsePart(sliceIndex, slice.source, slice.band, from, parseBody(body, from, to, slice.source, slice.file.name))
                    })
                }
            }
            val pinyinBase = wubiParts.size
            if (pinyinLines != null) {
                chunkRanges(pinyinLines.from, pinyinLines.lines.size, cores).forEach { (from, to) ->
                    parseJobs.add(Callable {
                        ParsePart(pinyinBase, 0, 0, from, parseBody(pinyinLines, from, to, 0, py.name))
                    })
                }
            }
            val parsed = pool.invokeAll(parseJobs)
            val wubiBuckets = Array(wubiParts.size) { ArrayList<ParsePart>() }
            val pinyinBuckets = ArrayList<ParsePart>()
            for (future in parsed) {
                val part = future.get()
                if (part.sliceIndex == pinyinBase) pinyinBuckets.add(part) else wubiBuckets[part.sliceIndex].add(part)
            }
            val wubiEntries = ArrayList<Entry>()
            val user = ArrayList<Entry>()
            wubiBuckets.forEachIndexed { index, parts ->
                val slice = wubiParts[index].first
                val entries = stitch(parts, slice.band)
                if (slice.source == 3) user.addAll(entries)
                wubiEntries.addAll(entries)
            }
            userEntries = user
            val pinyinEntries = stitch(pinyinBuckets, 0)
            pinyinSortByWeight = pySort
            wubiSorted.clear()
            pinyinSorted.clear()
            // 先按首字母并行放进前缀表。整表排序留到真正查这个前缀时再做
            val jobs = ArrayList<Callable<Pair<Boolean, HashMap<String, MutableList<Entry>>>>>(54)
            shardEntries(wubiEntries).forEach { group ->
                jobs.add(Callable { true to buildShard(group) })
            }
            shardEntries(pinyinEntries).forEach { group ->
                jobs.add(Callable { false to buildShard(group) })
            }
            val built = pool.invokeAll(jobs)
            for (future in built) {
                val (wubi, map) = future.get()
                if (wubi) byPrefix.putAll(map) else pinyinByPrefix.putAll(map)
            }
        } finally {
            pool.shutdown()
        }
        if (!AppPaths.charMapFile.exists()) {
            runCatching { WubiDictEncoder.rebuildCharMap() }
        }
    }

    // 同一首字母的前缀互不相交，分片结果和单线程逐条放入一致
    private fun shardEntries(entries: List<Entry>): Array<ArrayList<Entry>> {
        val shards = Array(27) { ArrayList<Entry>() }
        for (entry in entries) {
            val code = entry.code
            if (code.isEmpty() || code.length > 16) continue
            val slot = if (code[0] in 'a'..'z') code[0] - 'a' else 26
            shards[slot].add(entry)
        }
        return shards
    }

    private fun buildShard(group: List<Entry>): HashMap<String, MutableList<Entry>> {
        val map = HashMap<String, MutableList<Entry>>(group.size.coerceAtLeast(16))
        for (entry in group) put(map, entry)
        // 同一词条只留先收集到的那条；排序留到查询时
        for (list in map.values) {
            if (list.size >= 2) dedupeFirst(list)
        }
        return map
    }

    // 查词序时才排这一条前缀
    private fun sorted(
        map: HashMap<String, MutableList<Entry>>,
        ready: HashSet<String>,
        key: String,
        byWeight: Boolean
    ): MutableList<Entry>? {
        val list = map[key] ?: return null
        if (ready.add(key) && list.size >= 2) {
            dedupeFirst(list)
            if (list.size >= 2) {
                if (byWeight) {
                    list.sortWith(
                        compareBy<Entry> { it.code.length }
                            .thenByDescending { rankWeight(it.weight) }
                            .thenBy { it.ordinal }
                    )
                } else {
                    sortOriginal(list)
                }
            }
        }
        return list
    }

    private fun ranksBefore(a: Entry, b: Entry): Boolean {
        if (a.code.length != b.code.length) return a.code.length < b.code.length
        val weightA = rankWeight(a.weight)
        val weightB = rankWeight(b.weight)
        if (weightA != weightB) return weightA > weightB
        return a.ordinal < b.ordinal
    }

    private fun loadFile(file: File, source: Int, band: Int): List<Entry> {
        if (!file.exists()) return emptyList()
        val body = readBody(file)
        val entries = parseBody(body, body.from, body.lines.size, source, file.name)
        return stitch(listOf(ParsePart(0, source, band, body.from, entries)), band)
    }

    // 正文起点：`...` 的下一行，或第一行带制表符的词条
    private fun readBody(file: File): BodyLines {
        val lines = file.readLines()
        var from = lines.size
        for (i in lines.indices) {
            val raw = lines[i]
            val trimmed = raw.trim()
            if (trimmed == "...") {
                from = i + 1
                break
            }
            if (trimmed.startsWith("---")) continue
            if (raw.contains('\t') && !trimmed.startsWith("#") && !trimmed.startsWith("name:")) {
                from = i
                break
            }
        }
        return BodyLines(lines, from)
    }

    // 把 [from, size) 切成不超过 cores 段
    private fun chunkRanges(from: Int, size: Int, cores: Int): List<Pair<Int, Int>> {
        if (from >= size) return emptyList()
        val pieces = cores.coerceAtLeast(1)
        val span = (size - from + pieces - 1) / pieces
        val out = ArrayList<Pair<Int, Int>>(pieces)
        var pos = from
        while (pos < size) {
            val end = minOf(pos + span, size)
            out.add(pos to end)
            pos = end
        }
        return out
    }

    private fun parseBody(body: BodyLines, from: Int, to: Int, source: Int, fileName: String): List<Entry> {
        val out = ArrayList<Entry>()
        for (index in from until to) {
            val raw = body.lines[index]
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val entry = UserDictWriter.parseEntryLine(raw) ?: continue
            out.add(
                Entry(
                    text = entry.text,
                    code = entry.code.lowercase(),
                    weight = entry.weight ?: 0,
                    note = entry.note,
                    source = source,
                    fileName = fileName,
                    lineIndex = index,
                    ordinal = 0
                )
            )
        }
        return out
    }

    // 按文件里的先后拼回去，ordinal 仍是收集顺序
    private fun stitch(parts: List<ParsePart>, band: Int): ArrayList<Entry> {
        val out = ArrayList<Entry>()
        var n = 0L
        val base = band.toLong() * ORDINAL_BAND
        for (part in parts.sortedBy { it.from }) {
            for (entry in part.entries) {
                out.add(entry.copy(ordinal = base + n))
                n++
            }
        }
        return out
    }

    // 主词库 import_tables，顺序就是 Rime 收集词条的顺序
    private fun importTableFiles(main: File): List<File> {
        if (!main.exists()) return emptyList()
        val dir = main.parentFile ?: return emptyList()
        val names = ArrayList<String>()
        var inList = false
        main.bufferedReader().useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
                if (line == "..." || line.startsWith("columns:")) break
                if (line.startsWith("import_tables:")) {
                    inList = true
                    continue
                }
                if (!inList || line.isEmpty() || line.startsWith("#")) continue
                if (line.startsWith("- ")) {
                    val name = line.removePrefix("- ").substringBefore("#").trim()
                    if (name.isNotEmpty()) names.add(name)
                    continue
                }
                break
            }
        }
        return names.map { name ->
            val fileName = if (name.endsWith(".dict.yaml")) name else "$name.dict.yaml"
            File(dir, fileName)
        }
    }

    // 没写 sort，或不是 original，Rime 都按权重排
    private fun readSortByWeight(file: File): Boolean {
        if (!file.exists()) return true
        file.bufferedReader().useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
                if (line == "...") return true
                if (!line.startsWith("sort:")) continue
                val value = line.removePrefix("sort:").substringBefore("#").trim()
                return value != "original"
            }
        }
        return true
    }

    // 3 用户 / 2 扩展 / 1 主。只用来标记来源，不参与词序
    private fun dictSource(file: File): Int {
        val name = file.name
        return when {
            name.contains("user") -> 3
            name.contains("extra") -> 2
            else -> 1
        }
    }

    private fun put(map: HashMap<String, MutableList<Entry>>, entry: Entry) {
        val code = entry.code
        if (code.isEmpty() || code.length > 16) return
        var i = 1
        while (i <= code.length) {
            val prefix = code.substring(0, i)
            map.getOrPut(prefix) { ArrayList() }.add(entry)
            i++
        }
    }

    // 对齐 librime：短码整段在前，同长度里才比权重；sort: original 时同码保持收集顺序
    private fun sortAll(map: HashMap<String, MutableList<Entry>>, byWeight: Boolean) {
        map.values.forEach { list ->
            if (list.size < 2) return@forEach
            // librime 对同一字、同一编码只保留先收集到的那条
            dedupeFirst(list)
            if (list.size < 2) return@forEach
            if (byWeight) {
                list.sortWith(
                    compareBy<Entry> { it.code.length }
                        .thenByDescending { rankWeight(it.weight) }
                        .thenBy { it.ordinal }
                )
            } else {
                sortOriginal(list)
            }
        }
    }

    // 同一词条+编码只留收集顺序更早的一条，后面的定义丢掉
    private fun dedupeFirst(list: MutableList<Entry>) {
        val best = HashMap<String, Long>(list.size)
        for (entry in list) {
            val key = entry.text + "\t" + entry.code
            val old = best[key]
            if (old == null || entry.ordinal < old) best[key] = entry.ordinal
        }
        if (best.size == list.size) return
        list.removeAll { entry -> best[entry.text + "\t" + entry.code] != entry.ordinal }
    }

    // 非正权重在 Rime 里都变成同一个 log(epsilon)，彼此不分高低
    private fun rankWeight(weight: Int): Int = if (weight > 0) weight else 0

    // sort: original：每个编码内部按收集顺序走，不同编码按当前词条权重交错
    private fun sortOriginal(list: MutableList<Entry>) {
        val byCode = LinkedHashMap<String, ArrayDeque<Entry>>()
        for (entry in list.sortedBy { it.ordinal }) {
            byCode.getOrPut(entry.code) { ArrayDeque() }.add(entry)
        }
        val byLen = sortedMapOf<Int, MutableList<ArrayDeque<Entry>>>()
        for (queue in byCode.values) {
            val len = queue.first().code.length
            byLen.getOrPut(len) { ArrayList() }.add(queue)
        }
        val merged = ArrayList<Entry>(list.size)
        val newerFirst = compareByDescending<ArrayDeque<Entry>> { rankWeight(it.first().weight) }
            .thenBy { it.first().ordinal }
        for (queues in byLen.values) {
            val heap = PriorityQueue(newerFirst)
            queues.forEach { heap.add(it) }
            while (heap.isNotEmpty()) {
                val queue = heap.poll() ?: break
                merged.add(queue.removeFirst())
                if (queue.isNotEmpty()) heap.add(queue)
            }
        }
        list.clear()
        list.addAll(merged)
    }

    companion object {
        val shared = DictIndex()
        // 词序改成跟 librime 同一套；升版本会触发 ensureLoaded 重建
        private const val SORT_VERSION = 3
        private const val SORT_VERSION_KEY = "dict.index.sortVersion"
        private const val ORDINAL_BAND = 10_000_000L
    }
}
