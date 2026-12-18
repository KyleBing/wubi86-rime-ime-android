package cn.kylebing.meifeng.wubi.data

import cn.kylebing.meifeng.wubi.engine.RimeNative
import cn.kylebing.meifeng.wubi.engine.RimeQueue
import java.io.File

data class EngineCandidate(val text: String, val comment: String)

/**
 * 与 iOS RimeEngineLibrime 同一条 librime 路径：process_key、全量候选、独立查词会话、部署。
 * 四码唯一和空码清空也按 iOS 键盘在引擎外处理，方案里 auto_select 保持关闭。
 */
class WubiEngine private constructor() {
    data class CandidatePaint(
        val preedit: String,
        val texts: List<String>,
        val comments: List<String>,
        val specialCount: Int,
    )

    @Volatile var isReady = false
        private set

    // 备注索引在后台建完后刷新候选栏
    var onDictionaryReady: (() -> Unit)? = null

    fun notifyDictionaryReady() {
        onDictionaryReady?.invoke()
    }

    private var lastCommit: String = ""
    /// 四码打满且无候选时，Rime 不再收字母；多出来的英文攒在这里，标点时一并上屏
    private var unmatchedOverflow: String = ""

    fun post(block: () -> Unit) = RimeQueue.post(block)

    fun <T> call(block: () -> T): T = RimeQueue.call(block)

    fun start(forceFullCheck: Boolean = false) {
        if (isReady) return
        val user = AppPaths.userDir
        RimeResourceDeployer.syncBundledIfNeeded(AppPaths.context)
        RimeResourceDeployer.disableSchemaAutoSelectIfNeeded(user)
        val logDir = File(AppPaths.context.cacheDir, "rime-log").apply { mkdirs() }
        val version = runCatching {
            AppPaths.context.packageManager.getPackageInfo(AppPaths.context.packageName, 0).versionName
        }.getOrNull().orEmpty().ifEmpty { "1.0.0" }
        val error = RimeNative.start(
            sharedDir = user.absolutePath,
            userDir = user.absolutePath,
            logDir = logDir.absolutePath,
            version = version,
            forceFull = forceFullCheck,
        )
        isReady = error == null && RimeNative.isStarted()
    }

    fun ensureStarted(forceFullCheck: Boolean) {
        if (isReady) {
            if (forceFullCheck) redeploy()
            return
        }
        start(forceFullCheck)
    }

    fun stop() {
        if (RimeNative.isStarted()) RimeNative.shutdown()
        isReady = false
        lastCommit = ""
        unmatchedOverflow = ""
    }

    fun redeploy(): Boolean {
        DictIndex.shared.invalidate()
        WubiDictEncoder.clearCache()
        if (!isReady) {
            start(forceFullCheck = true)
            return isReady
        }
        val ok = RimeNative.deploy()
        isReady = ok && RimeNative.isStarted()
        return isReady
    }

    fun processKey(keyCode: Int, modifiers: Int = 0): Boolean {
        if (!isReady) return false
        return RimeNative.processKey(keyCode, modifiers)
    }

    fun processLetter(ch: Char): Boolean {
        if (!isReady) return false
        val c = ch.lowercaseChar()
        if (c !in 'a'..'z') return false
        val before = rawInput()
        processKey(c.code)
        applyEmptyCodeClear()
        applyUniqueFourCodeSelect()
        absorbRejectedLetter(c, before)
        return true
    }

    fun processSpace(): Boolean {
        if (!isReady || !isComposing) return false
        return processKey(0x20)
    }

    fun processDelete(): Boolean {
        if (unmatchedOverflow.isNotEmpty()) {
            unmatchedOverflow = unmatchedOverflow.dropLast(1)
            return true
        }
        if (!isReady || preedit().isEmpty()) return false
        return processKey(0xff08)
    }

    fun select(index: Int): Boolean {
        if (!isReady || index < 0) return false
        return RimeNative.selectCandidateAbsolute(index)
    }

    fun commitText(): String? {
        if (!isReady) return null
        val text = RimeNative.context(takeCommit = true)?.commitText.orEmpty()
        if (text.isEmpty()) return null
        lastCommit = text
        return text
    }

    fun commitRaw(): String? {
        val overflow = unmatchedOverflow
        unmatchedOverflow = ""
        if (!isReady) return overflow.ifEmpty { null }
        val snap = RimeNative.context(takeCommit = false)
        val composing = snap?.composing == true || !snap?.preedit.isNullOrEmpty()
        if (!composing && overflow.isEmpty()) return null
        val preedit = if (composing) typedCode(snap?.preedit.orEmpty()) else ""
        if (composing) {
            processKey(0xff0d)
            val committed = commitText()
            if (!committed.isNullOrEmpty()) {
                val text = committed + overflow
                lastCommit = text
                return text
            }
            clearCompositionKeepingOverflow()
        }
        val combined = preedit + overflow
        if (combined.isEmpty()) return null
        lastCommit = combined
        return combined
    }

    fun flushUnmatchedIfNeeded(): String? {
        if (!isUnmatched && unmatchedOverflow.isEmpty()) return null
        return commitRaw() ?: ""
    }

    val hasOverflow: Boolean get() = unmatchedOverflow.isNotEmpty()

    val isUnmatched: Boolean
        get() {
            if (!isReady) return false
            val snap = RimeNative.context(takeCommit = false) ?: return false
            if (!snap.composing && snap.preedit.isEmpty()) return false
            if (DateTimeCandidates.candidates(snap.preedit) != null) return false
            return snap.texts.isEmpty() && rimeCandidates().isEmpty()
        }

    fun clearComposition() {
        unmatchedOverflow = ""
        clearCompositionKeepingOverflow()
    }

    private fun clearCompositionKeepingOverflow() {
        if (!isReady) return
        RimeNative.clearComposition()
    }

    fun noteLastCommit(text: String) {
        if (text.isNotEmpty()) lastCommit = text
    }

    fun preedit(): String {
        if (!isReady) return ""
        return RimeNative.context(takeCommit = false)?.preedit.orEmpty()
    }

    fun rawInput(): String = if (isReady) RimeNative.rawInput() else ""

    val isComposing: Boolean
        get() {
            if (!isReady) return false
            val snap = RimeNative.context(takeCommit = false) ?: return false
            return snap.composing || snap.preedit.isNotEmpty()
        }

    fun rimeCandidates(): List<EngineCandidate> {
        if (!isReady) return emptyList()
        return (RimeNative.allCandidates() ?: emptyArray()).map {
            EngineCandidate(it.text, it.comment)
        }
    }

    fun allCandidates(): List<EngineCandidate> = paint().let { paint ->
        paint.texts.zip(paint.comments) { text, comment -> EngineCandidate(text, comment) }
    }

    fun paint(): CandidatePaint {
        if (!isReady) return CandidatePaint("", emptyList(), emptyList(), 0)
        val snap = RimeNative.context(takeCommit = false)
        val preedit = displayPreedit(snap?.preedit.orEmpty())
        val rime = rimeCandidates()
        val special = DateTimeCandidates.candidates(preedit)
        if (special != null) {
            val texts = special + rime.map { it.text }
            return CandidatePaint(preedit, texts, List(texts.size) { "" }, special.size)
        }
        val code = typedCode(preedit)
        if (isSoloZ(code) && lastCommit.isNotEmpty()) {
            val restTexts = mutableListOf<String>()
            val restComments = mutableListOf<String>()
            val notes = commentsFor(preedit, rime)
            rime.forEachIndexed { index, cand ->
                if (cand.text == lastCommit) return@forEachIndexed
                restTexts.add(cand.text)
                restComments.add(notes.getOrElse(index) { "" })
            }
            return CandidatePaint(
                preedit,
                listOf(lastCommit) + restTexts,
                listOf("") + restComments,
                1,
            )
        }
        val notes = commentsFor(preedit, rime)
        return CandidatePaint(preedit, rime.map { it.text }, notes, 0)
    }

    fun lookupTexts(code: String): List<String> {
        if (!isReady || code.isEmpty()) return emptyList()
        return (RimeNative.lookupTexts(code) ?: emptyArray()).toList()
    }

    fun restore(code: String) {
        if (!isReady) return
        clearComposition()
        code.forEach { ch ->
            val value = ch.code
            if (value in 0x20..0x7E) processKey(value)
        }
    }

    fun shouldClearEmptyCode(): Boolean = false

    private fun applyEmptyCodeClear() {
        if (!KeyboardPrefs.clearEmptyCode || !isReady) return
        val snap = RimeNative.context(takeCommit = false) ?: return
        if (!snap.composing) return
        val preedit = snap.preedit
        if (!isFullFourCode(typedCode(preedit))) return
        if (DateTimeCandidates.candidates(preedit) != null) return
        if (snap.texts.isNotEmpty()) return
        if (rimeCandidates().isNotEmpty()) return
        unmatchedOverflow = ""
        clearCompositionKeepingOverflow()
    }

    private fun applyUniqueFourCodeSelect() {
        if (!KeyboardPrefs.autoSelectUniqueFourCode || !isReady) return
        val snap = RimeNative.context(takeCommit = false) ?: return
        if (!snap.composing) return
        val preedit = snap.preedit
        if (!isFullFourCode(typedCode(preedit))) return
        if (DateTimeCandidates.candidates(preedit) != null) return
        if (rimeCandidates().size != 1) return
        RimeNative.selectCandidate(0)
    }

    private fun typedCode(preedit: String): String {
        val typed = rawInput()
        return if (typed.isEmpty()) preedit else typed
    }

    private fun displayPreedit(preedit: String): String {
        if (unmatchedOverflow.isEmpty()) return preedit
        return typedCode(preedit) + unmatchedOverflow
    }

    private fun absorbRejectedLetter(letter: Char, beforeRaw: String) {
        val after = rawInput()
        if (after != beforeRaw) {
            if (!isUnmatched) unmatchedOverflow = ""
            return
        }
        if (isUnmatched) unmatchedOverflow += letter
    }

    private fun commentsFor(preedit: String, rime: List<EngineCandidate>): List<String> {
        if (rime.isEmpty()) return emptyList()
        if (!KeyboardPrefs.showCommentInPanel || DateTimeCandidates.candidates(preedit) != null) {
            return List(rime.size) { "" }
        }
        val input = typedCode(preedit)
        // 索引没好就先出字，备注等后台建完再补
        val notes = runCatching { DictIndex.shared.notesIfLoaded(rime.map { it.text }, input) }
            .getOrNull()
        return rime.indices.map { index ->
            val value = rime[index].comment.trim()
            if (value.isNotEmpty()) value else notes?.getOrElse(index) { "" }.orEmpty()
        }
    }

    companion object {
        val shared = WubiEngine()

        fun isSoloZ(code: String): Boolean = code.length == 1 && code.equals("z", ignoreCase = true)

        fun isFullFourCode(code: String): Boolean {
            if (code.length != 4 || code.first().equals('z', ignoreCase = true)) return false
            return code.all { it in 'a'..'z' || it in 'A'..'Z' }
        }
    }
}
