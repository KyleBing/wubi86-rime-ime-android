package cn.kylebing.meifeng.wubi.data

import android.content.Context
import java.io.File

/** 词库与偏好的本地目录，对齐 iOS App Group 用户数据目录 */
object AppPaths {
    lateinit var filesDir: File
        private set
    lateinit var prefs: android.content.SharedPreferences
        private set
    private lateinit var appContext: Context

    fun init(context: Context) {
        appContext = context.applicationContext
        filesDir = appContext.filesDir
        prefs = appContext.getSharedPreferences("meifeng_wubi", Context.MODE_PRIVATE)
        userDir.mkdirs()
        RimeResourceDeployer.syncBundledIfNeeded(appContext)
    }

    val context: Context get() = appContext

    val userDir: File get() = File(filesDir, "rime")

    val userDictFile: File get() = File(userDir, "wubi86_jidian_user.dict.yaml")
    val extraDictFile: File get() = File(userDir, "wubi86_jidian_extra.dict.yaml")
    val mainDictFile: File get() = File(userDir, WubiDictEncoder.selectedMainDictName)
    val charMapFile: File get() = File(userDir, WubiDictEncoder.CHAR_MAP_NAME)
}

/** 首次启动把内置方案拷到用户目录。用户词和扩展词库已存在时不覆盖。 */
object RimeResourceDeployer {
    private const val STAMP = "rime.bundled.stamp"
    private const val STAMP_VALUE = 3
    const val SCHEMA_ID = "wubi86_jidian"
    private val keepIfExists = setOf(
        "wubi86_jidian_user.dict.yaml",
        "wubi86_jidian_extra.dict.yaml",
    )

    fun syncBundledIfNeeded(context: Context): Boolean {
        val dest = AppPaths.userDir
        dest.mkdirs()
        val ready = AppPaths.prefs.getInt(STAMP, 0) == STAMP_VALUE &&
            File(dest, "wubi86_jidian.schema.yaml").exists() &&
            File(dest, "wubi86_jidian.dict.yaml").exists() &&
            File(dest, "default.custom.yaml").exists()
        if (ready) {
            disableSchemaAutoSelectIfNeeded(dest)
            retireHamsterDict(dest)
            return false
        }
        copyBundled(context, overwriteUserDict = false)
        disableSchemaAutoSelectIfNeeded(dest)
        retireHamsterDict(dest)
        AppPaths.prefs.edit().putInt(STAMP, STAMP_VALUE).apply()
        return true
    }

    // 旧主词库还引用 iOS 仓词库。去掉引用；里面若还有词条，先并进用户词，再删掉这份文件。
    fun retireHamsterDict(root: File) {
        var changed = false
        root.listFiles()?.forEach { item ->
            if (!item.name.endsWith(".dict.yaml")) return@forEach
            val text = runCatching { item.readText() }.getOrNull() ?: return@forEach
            if (!text.contains("wubi86_jidian_user_hamster")) return@forEach
            val updated = removingHamsterImport(text)
            if (updated != text) {
                item.writeText(updated)
                changed = true
            }
        }
        val hamster = File(root, "wubi86_jidian_user_hamster.dict.yaml")
        if (hamster.exists()) {
            val entries = UserDictWriter.loadDocument(hamster).allEntries
            if (entries.isNotEmpty()) {
                mergeHamsterEntries(entries, File(root, "wubi86_jidian_user.dict.yaml"))
            }
            hamster.delete()
            changed = true
        }
        if (changed) UserDictWriter.markNeedsDeploy()
    }

    // 只删 import_tables 里的 hamster 项，正文和其它引用保持不动
    fun removingHamsterImport(text: String): String {
        val hadCrlf = text.contains("\r\n")
        val lines = text.replace("\r\n", "\n").split('\n')
        val kept = ArrayList<String>(lines.size)
        var inSection = false
        var removed = false
        val header = Regex("^import_tables[ \\t]*:")
        val nextKey = Regex("^[A-Za-z0-9_]+[ \\t]*:")
        val item = Regex("^[ \\t]+-[ \\t]+([A-Za-z0-9_.-]+)")
        for (line in lines) {
            if (!inSection) {
                if (header.containsMatchIn(line)) inSection = true
                kept.add(line)
                continue
            }
            if (nextKey.containsMatchIn(line)) {
                inSection = false
                kept.add(line)
                continue
            }
            val match = item.find(line)
            if (match != null && match.groupValues[1] == "wubi86_jidian_user_hamster") {
                removed = true
                continue
            }
            kept.add(line)
        }
        if (!removed) return text
        val joined = kept.joinToString("\n")
        return if (hadCrlf) joined.replace("\n", "\r\n") else joined
    }

    // 用户词里还没有的仓词条，追加到第一组
    private fun mergeHamsterEntries(entries: List<UserDictEntry>, file: File) {
        val doc = if (file.exists()) UserDictWriter.loadDocument(file) else UserDictDocument.empty()
        val seen = doc.allEntries.map { "${it.text}\t${it.code}" }.toMutableSet()
        val fresh = entries.filter { seen.add("${it.text}\t${it.code}") }
        if (fresh.isEmpty()) return
        if (doc.groups.isEmpty()) {
            doc.groups.add(UserDictGroup(name = "", entries = fresh.toMutableList()))
        } else {
            doc.groups[0].entries.addAll(fresh)
        }
        UserDictWriter.saveDocument(doc, file)
    }

    fun copyBundled(context: Context, overwriteUserDict: Boolean) {
        val dest = AppPaths.userDir
        dest.mkdirs()
        val names = context.assets.list("rime") ?: return
        for (name in names) {
            val target = File(dest, name)
            if (!overwriteUserDict && name in keepIfExists && target.exists()) continue
            context.assets.open("rime/$name").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        }
        // 复位或补文件后，清掉已废弃的 iOS 仓词库
        retireHamsterDict(dest)
    }

    fun disableSchemaAutoSelectIfNeeded(root: File): Boolean {
        val file = File(root, "wubi86_jidian.schema.yaml")
        if (!file.exists()) return false
        val text = file.readText()
        if (!text.contains("auto_select: true")) return false
        file.writeText(text.replace("auto_select: true", "auto_select: false"))
        UserDictWriter.markNeedsDeploy()
        return true
    }

    fun resetToFactory(context: Context) {
        RimeConfigDeploy.resetToFactory().getOrThrow()
    }
}
