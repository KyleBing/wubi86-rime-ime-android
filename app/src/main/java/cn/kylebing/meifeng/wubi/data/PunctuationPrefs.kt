package cn.kylebing.meifeng.wubi.data

/** 标点由键盘自己处理。括号和引号默认成对上屏，光标停在中间 */
object PunctuationPrefs {
    enum class Mode(val raw: String, val title: String) {
        Direct("direct", "直接上屏"),
        Candidates("candidates", "候选列表"),
        Pair("pair", "成对输出");

        companion object {
            fun from(raw: String?) = entries.firstOrNull { it.raw == raw } ?: Direct
        }
    }

    data class Item(val key: String, val symbols: List<String>, val defaultMode: Mode = Mode.Direct)

    val items = listOf(
        Item(",", listOf("，")),
        Item(".", listOf("。")),
        Item("<", listOf("《"), Mode.Pair),
        Item(">", listOf("》"), Mode.Pair),
        Item("/", listOf("/")),
        Item("?", listOf("？")),
        Item(";", listOf("；")),
        Item(":", listOf("：")),
        Item("'", listOf("‘", "’"), Mode.Pair),
        Item("\"", listOf("“", "”"), Mode.Pair),
        Item("\\", listOf("、")),
        Item("|", listOf("|")),
        Item("`", listOf("`"), Mode.Pair),
        Item("~", listOf("~")),
        Item("!", listOf("！")),
        Item("@", listOf("@")),
        Item("#", listOf("#")),
        Item("%", listOf("%", "％", "°", "℃")),
        Item("$", listOf("￥")),
        Item("^", listOf("……")),
        Item("&", listOf("&")),
        Item("*", listOf("*")),
        Item("(", listOf("（"), Mode.Pair),
        Item(")", listOf("）"), Mode.Pair),
        Item("-", listOf("-")),
        Item("_", listOf("——")),
        Item("+", listOf("+")),
        Item("=", listOf("=")),
        Item("[", listOf("【"), Mode.Pair),
        Item("]", listOf("】"), Mode.Pair),
        Item("{", listOf("「"), Mode.Pair),
        Item("}", listOf("」"), Mode.Pair)
    )

    fun item(forKey: String) = items.firstOrNull { it.key == forKey }

    fun mode(key: String): Mode {
        migratePairDefaultsIfNeeded()
        val stored = AppPaths.prefs.getString("punct.mode.$key", null)
        return if (stored != null) Mode.from(stored) else item(key)?.defaultMode ?: Mode.Direct
    }

    fun setMode(mode: Mode, key: String) {
        AppPaths.prefs.edit().putString("punct.mode.$key", mode.raw).commit()
    }

    fun symbols(key: String): List<String> {
        val stored = AppPaths.prefs.getString("punct.symbols.$key", null)
        if (!stored.isNullOrBlank()) {
            val list = parseSymbols(stored)
            if (list.isNotEmpty()) return list
        }
        return item(key)?.symbols ?: listOf(key)
    }

    fun setSymbols(symbols: List<String>, key: String) {
        val cleaned = symbols.map { it.trim() }.filter { it.isNotEmpty() }
        val e = AppPaths.prefs.edit()
        if (cleaned.isEmpty()) e.remove("punct.symbols.$key")
        else e.putString("punct.symbols.$key", cleaned.joinToString(" "))
        e.commit()
    }

    fun restoreDefaults() {
        val e = AppPaths.prefs.edit()
        items.forEach {
            e.remove("punct.mode.${it.key}")
            e.remove("punct.symbols.${it.key}")
        }
        e.commit()
    }

    fun parseSymbols(text: String) = text.split(Regex("\\s+")).filter { it.isNotEmpty() }

    // 字母页是 "("，数字页可能直接是 "（"。两种都能找到设置项
    fun prefsKey(input: String): String? {
        if (item(input) != null) return input
        items.firstOrNull { symbols(it.key).contains(input) }?.let { return it.key }
        return items.firstOrNull { it.symbols.contains(input) }?.key
    }

    // 当前是成对输出时返回左右符号
    fun pairedCommit(input: String): Pair<String, String>? {
        val key = prefsKey(input) ?: return null
        if (mode(key) != Mode.Pair) return null
        return pairSymbols(key, symbols(key))
    }

    // 两项及以上取前两项；只有一侧时按已知括号补上另一半
    fun pairSymbols(key: String, symbols: List<String>): Pair<String, String>? {
        if (symbols.size >= 2) return symbols[0] to symbols[1]
        val token = symbols.firstOrNull() ?: key
        return wrappingPairs.firstOrNull { it.first == token || it.second == token }
    }

    private val wrappingPairs = listOf(
        "（" to "）", "《" to "》", "【" to "】", "「" to "」", "『" to "』", "〈" to "〉",
        "“" to "”", "‘" to "’",
        "(" to ")", "[" to "]", "{" to "}", "<" to ">",
        "\"" to "\"", "'" to "'", "`" to "`"
    )

    // 旧版本把成对符号存成了直接上屏。清掉这些记录后，默认成对才会生效
    private var didMigratePairDefaults = false

    private fun migratePairDefaultsIfNeeded() {
        if (didMigratePairDefaults) return
        didMigratePairDefaults = true
        val prefs = AppPaths.prefs
        if (prefs.getBoolean("punct.pairDefault.v1", false)) return
        val edit = prefs.edit()
        items.filter { it.defaultMode == Mode.Pair }.forEach { item ->
            if (prefs.getString("punct.mode.${item.key}", null) == Mode.Direct.raw) {
                edit.remove("punct.mode.${item.key}")
            }
        }
        edit.putBoolean("punct.pairDefault.v1", true).commit()
    }

    class PairState {
        private val closingNext = mutableMapOf<String, Boolean>()
        fun reset() { closingNext.clear() }
        fun directSymbol(key: String, symbols: List<String>): String {
            val primary = symbols.firstOrNull() ?: key
            if (symbols.size < 2 || (key != "\"" && key != "'")) return primary
            val closing = closingNext[key] == true
            closingNext[key] = !closing
            return if (closing) symbols[1] else primary
        }
    }
}
