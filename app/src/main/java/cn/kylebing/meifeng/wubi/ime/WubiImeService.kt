package cn.kylebing.meifeng.wubi.ime

import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.content.Intent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputMethodManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import cn.kylebing.meifeng.wubi.data.AppPaths
import cn.kylebing.meifeng.wubi.data.CandidateRankWeight
import cn.kylebing.meifeng.wubi.data.DateTimeCandidates
import cn.kylebing.meifeng.wubi.data.DictIndex
import cn.kylebing.meifeng.wubi.data.KeyboardPrefs
import cn.kylebing.meifeng.wubi.data.PunctuationPrefs
import cn.kylebing.meifeng.wubi.data.RecentHanziStore
import cn.kylebing.meifeng.wubi.data.UserDictEntry
import cn.kylebing.meifeng.wubi.data.UserDictWriter
import cn.kylebing.meifeng.wubi.data.WubiDictEncoder
import cn.kylebing.meifeng.wubi.data.WubiEngine

class WubiImeService : InputMethodService(), KeyboardListener {
    private lateinit var keyboard: KeyboardView
    private lateinit var inputRoot: FrameLayout
    private val engine = WubiEngine.shared
    private val handler = Handler(Looper.getMainLooper())
    private var deleteRepeat: Runnable? = null
    private val quotePair = PunctuationPrefs.PairState()
    private var punctSymbols = listOf<String>()
    private var displayed = listOf<String>()
    private var displayedComments = listOf<String>()
    private var specialCount = 0
    private var caretTail = ""
    private var rankRows = mutableListOf<RankEdit>()
    private var rankDirty = false
    private var rankCode = ""
    private var rankDeployWasPending = false
    private val rankReverts = mutableListOf<RankRevert>()
    private var addWordInsert = 0
    private var lastSyncedInputType: Int? = null

    data class RankEdit(
        var text: String,
        var comment: String,
        var weight: Int,
        var hasWeight: Boolean,
        val fileName: String,
        val lineIndex: Int,
        var edited: Boolean = false
    )

    override fun onCreate() {
        super.onCreate()
        AppPaths.init(this)
        engine.onDictionaryReady = {
            if (::keyboard.isInitialized && !keyboard.rankVisible) publish()
        }
        DictIndex.shared.preload()
        engine.post { engine.start() }
    }

    override fun onDestroy() {
        stopDeleteRepeat()
        engine.onDictionaryReady = null
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            DictIndex.shared.invalidate()
            WubiDictEncoder.clearCache()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        DictIndex.shared.invalidate()
        WubiDictEncoder.clearCache()
    }

    override fun onCreateInputView(): View {
        // 根容器必须占满输入法区域，否则触点会穿过键面落到宿主 App
        inputRoot = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            isClickable = true
            isFocusable = true
        }
        keyboard = KeyboardView(this).also { it.listener = this }
        keyboard.needsGlobe = shouldOfferSwitchingToNextInputMethod()
        keyboard.isClickable = true
        keyboard.isFocusable = true
        inputRoot.addView(
            keyboard,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                keyboard.contentHeight
            )
        )
        // 能读到导航条 inset 时自动垫高；小米手势条常为 0，再靠设置里的手动垫高
        ViewCompat.setOnApplyWindowInsetsListener(inputRoot) { _, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            keyboard.systemBottomInset = nav.bottom
            insets
        }
        refreshCandidates()
        return inputRoot
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        quotePair.reset()
        keyboard.reloadPhoneLayoutFromPrefs()
        keyboard.reloadGeometryFromPrefs()
        ViewCompat.requestApplyInsets(inputRoot)
        syncReturnKey(info)
        syncEnglishModeForHostField(info)
        keyboard.applyNight()
        keyboard.needsGlobe = shouldOfferSwitchingToNextInputMethod()
        syncKeyboardHeight()
        cn.kylebing.meifeng.wubi.sync.UserDictAutoSync.activate()
        engine.post {
            val force = UserDictWriter.consumeNeedsDeploy()
            engine.ensureStarted(force)
            if (force && !engine.isReady) UserDictWriter.markNeedsDeploy()
            publish()
        }
    }

    // 沿用系统默认：窗口上半空白穿透，只有底部输入区接收触点。
    // 以前把 contentTopInsets 设成键盘高度，等于把键面也标成穿透区。
    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        if (!::inputRoot.isInitialized || !inputRoot.isShown) return
        val loc = IntArray(2)
        inputRoot.getLocationInWindow(loc)
        val top = loc[1]
        outInsets.contentTopInsets = top
        outInsets.visibleTopInsets = top
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_CONTENT
    }

    private fun syncKeyboardHeight() {
        if (!::keyboard.isInitialized) return
        val h = keyboard.contentHeight
        val lp = keyboard.layoutParams
        if (lp != null && lp.height != h) {
            lp.height = h
            keyboard.layoutParams = lp
        }
        keyboard.requestLayout()
    }

    private fun returnTitle(info: EditorInfo?): String {
        val ime = info?.imeOptions ?: return "换行"
        if (ime and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) return "换行"
        return when (ime and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_GO -> "前往"
            EditorInfo.IME_ACTION_SEARCH -> "搜索"
            EditorInfo.IME_ACTION_SEND -> "发送"
            EditorInfo.IME_ACTION_NEXT -> "下一项"
            EditorInfo.IME_ACTION_PREVIOUS -> "上一项"
            EditorInfo.IME_ACTION_DONE -> "完成"
            else -> "换行"
        }
    }

    private fun returnFill(info: EditorInfo?, hasComposition: Boolean): KeyFill {
        val ime = info?.imeOptions ?: return KeyFill.Standard
        if (ime and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) return KeyFill.Standard
        val isAction = when (ime and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_GO,
            EditorInfo.IME_ACTION_SEARCH,
            EditorInfo.IME_ACTION_SEND,
            EditorInfo.IME_ACTION_NEXT,
            EditorInfo.IME_ACTION_PREVIOUS,
            EditorInfo.IME_ACTION_DONE -> true
            else -> false
        }
        if (!isAction) return KeyFill.Standard
        // 对齐 iOS：主操作键在空内容且未组词时灰显
        return if (!hasComposition && !hasFieldText()) KeyFill.Disabled else KeyFill.Primary
    }

    private fun hasFieldText(): Boolean {
        val ic = currentInputConnection ?: return false
        val before = ic.getTextBeforeCursor(1, 0)
        val after = ic.getTextAfterCursor(1, 0)
        return !before.isNullOrEmpty() || !after.isNullOrEmpty()
    }

    private fun syncReturnKey(info: EditorInfo? = currentInputEditorInfo) {
        if (!::keyboard.isInitialized) return
        keyboard.updateReturnKey(returnTitle(info), returnFill(info, keyboard.preedit.isNotEmpty()))
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        lastSyncedInputType = null
        super.onFinishInputView(finishingInput)
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        syncReturnKey()
    }

    /// 邮箱、网址框自动英文直出；同一框内用户手动切中文后不再强制
    private fun syncEnglishModeForHostField(info: EditorInfo?) {
        if (!::keyboard.isInitialized) return
        val type = info?.inputType ?: InputType.TYPE_CLASS_TEXT
        if (lastSyncedInputType != type) {
            lastSyncedInputType = type
            keyboard.setHostInputType(type)
        }
        val wantsEnglish = wantsEnglish(info)
        if (keyboard.english == wantsEnglish) return
        if (keyboard.rankVisible) finishRank(reload = rankDirty)
        if (keyboard.pickingHanzi) keyboard.endPick()
        if (keyboard.addWord) keyboard.endAddWord()
        keyboard.setEnglishMode(wantsEnglish)
        engine.post {
            // 切到英文时编码上屏；切回中文一般无组字
            if (wantsEnglish && (engine.isComposing || engine.hasOverflow)) {
                val text = engine.commitRaw()
                val paint = engine.paint()
                handler.post {
                    if (!text.isNullOrEmpty()) insertCommitted(text)
                    applyPaint(paint)
                }
            } else if (engine.isComposing) {
                engine.clearComposition()
                publish()
            } else {
                publish()
            }
        }
    }

    private fun wantsEnglish(info: EditorInfo?): Boolean {
        val type = info?.inputType ?: return false
        if (type and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return false
        return when (type and InputType.TYPE_MASK_VARIATION) {
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_URI -> true
            else -> false
        }
    }

    override fun onTouchKey(sound: KeyClickSound) {
        KeyHaptic.tap(keyboard)
        // 后台线程播放，不阻塞按键
        if (KeyboardPrefs.keySoundEnabled) {
            sound.play(this)
        }
    }

    override fun onKey(spec: KeySpec) {
        when (spec.action) {
            KeyAction.Character -> handleCharacter(spec.payload.ifEmpty { spec.title })
            KeyAction.Literal -> handleLiteral(spec.payload.ifEmpty { spec.title })
            KeyAction.SelectCandidate -> handleSelectCandidate(spec.payload.toIntOrNull() ?: return)
            KeyAction.Space -> handleSpace()
            KeyAction.Return -> handleReturn()
            KeyAction.Delete -> handleDelete()
            KeyAction.ToggleLanguage -> engine.post {
                // 切英文时把未完成的编码上屏，而不是丢掉
                if (engine.isComposing || engine.hasOverflow) {
                    val text = engine.commitRaw()
                    val paint = engine.paint()
                    handler.post {
                        if (!text.isNullOrEmpty()) insertCommitted(text)
                        applyPaint(paint)
                    }
                } else {
                    publish()
                }
            }
            KeyAction.NextInput -> switchToNextInput()
            KeyAction.Dismiss -> requestHideSelf(0)
            KeyAction.Tab -> commitToHost("\t")
            else -> {}
        }
    }

    private fun switchToNextInput() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            switchToNextInputMethod(false)
        } else {
            @Suppress("DEPRECATION")
            imm.switchToNextInputMethod(window.window?.attributes?.token, false)
        }
    }

    override fun onDeleteRepeatStart() {
        stopDeleteRepeat()
        val interval = KeyboardPrefs.deleteRepeatIntervalMs()
        deleteRepeat = object : Runnable {
            override fun run() {
                handleDelete()
                onTouchKey(KeyClickSound.Delete)
                handler.postDelayed(this, interval)
            }
        }
        handler.postDelayed(deleteRepeat!!, interval)
    }

    override fun onDeleteRepeatStop() = stopDeleteRepeat()

    private fun stopDeleteRepeat() {
        deleteRepeat?.let { handler.removeCallbacks(it) }
        deleteRepeat = null
    }

    override fun onMoveCursor(offset: Int) {
        if (keyboard.pickingHanzi) return
        engine.post {
            if (engine.isComposing) {
                engine.clearComposition()
                publish()
            }
        }
        currentInputConnection?.commitText("", 0)
        val code = if (offset > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        currentInputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        currentInputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        caretTail = ""
    }

    override fun onSelectCandidate(index: Int) = selectDisplayed(index)
    override fun onSelectExpanded(index: Int) {
        keyboard.expandVisible = false
        selectDisplayed(index)
    }

    override fun onExpand() {
        if (displayed.isEmpty()) return
        if (!keyboard.canExpand()) return
        keyboard.expandVisible = !keyboard.expandVisible
        // 展开后首行固定，禁止横滑
        if (keyboard.expandVisible) keyboard.resetCandidateScroll()
        keyboard.invalidate()
    }

    override fun onTapCode() {
        if (displayed.isNotEmpty()) selectDisplayed(0) else commitRaw()
    }

    override fun onAddWord() {
        if (keyboard.rankVisible) {
            finishRank(reload = rankDirty)
            return
        }
        val initial = displayed.firstOrNull().orEmpty()
        val shown = keyboard.preedit
        engine.post {
            val pre = shown.ifEmpty { engine.preedit() }
            if (pre.isNotEmpty()) {
                engine.clearComposition()
                val paint = engine.paint()
                handler.post {
                    applyPaint(paint)
                    keyboard.beginAddWord(pre.lowercase(), initial)
                }
            } else {
                handler.post {
                    val chars = RecentHanziStore.characters.map { it.toString() }
                    if (chars.isNotEmpty()) keyboard.beginPick(chars)
                }
            }
        }
    }

    override fun onFinishPickHanzi(text: String) {
        val word = text.trim()
        keyboard.endPick()
        if (word.isEmpty()) {
            refreshCandidates()
            return
        }
        keyboard.beginAddWord(WubiDictEncoder.encode(word), word)
    }

    override fun onCancelAddWord() {
        keyboard.endAddWord()
        engine.post {
            engine.clearComposition()
            publish()
        }
    }

    override fun onSaveAddWord() {
        val code = keyboard.addWordCode
        val text = keyboard.addWordText
        val insertAt = keyboard.sameInsert
        if (code.isEmpty() || text.isEmpty()) return
        keyboard.endAddWord()
        engine.post {
            val weights = sameCodeWeights(code, text)
            val weight = if (weights.isEmpty()) null
            else CandidateRankWeight.inserted(insertAt, weights, KeyboardPrefs.candidateRankStep)
            val saved = runCatching { UserDictWriter.addEntry(UserDictEntry(code, text, weight)) }.isSuccess
            if (saved) {
                val deployed = engine.redeploy()
                UserDictWriter.consumeNeedsDeploy()
                if (!deployed) UserDictWriter.markNeedsDeploy()
                DictIndex.shared.preload()
            }
            engine.clearComposition()
            publish()
        }
    }

    override fun onAddWordChanged() {
        if (!keyboard.addWord) {
            keyboard.sameCode = emptyList()
            keyboard.sameWeights = emptyList()
            addWordInsert = 0
            return
        }
        val code = keyboard.addWordCode
        val highlight = keyboard.addWordText
        engine.post {
            val peers = sameCodePeers(code, highlight)
            handler.post {
                if (!keyboard.addWord) return@post
                keyboard.sameCode = peers.map { it.first }
                keyboard.sameWeights = peers.map { it.second }
                if (addWordInsert > peers.size) addWordInsert = peers.size
                keyboard.sameInsert = addWordInsert
                keyboard.sameHighlight = highlight
                onHeightChanged(keyboard.contentHeight)
                keyboard.invalidate()
            }
        }
    }

    override fun onChooseInsert(index: Int) {
        addWordInsert = index.coerceIn(0, keyboard.sameCode.size)
        keyboard.sameInsert = addWordInsert
        keyboard.invalidate()
    }

    override fun onOpenSection(id: String) {
        cn.kylebing.meifeng.wubi.ui.MenuNav.pending = id
        val intent = Intent(this, cn.kylebing.meifeng.wubi.ui.MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("menu", id)
        }
        startActivity(intent)
        keyboard.menuVisible = false
    }

    // 同码词按权重从高到低。正在改的用户词不算占位
    private fun sameCodePeers(code: String, replacing: String): List<Pair<String, Int>> {
        val word = replacing.trim()
        return DictIndex.shared.exact(code).mapNotNull { entry ->
            if (word.isNotEmpty() && entry.text == word && entry.fileName == "wubi86_jidian_user.dict.yaml") {
                null
            } else {
                entry.text to if (entry.weight > 0) entry.weight else 0
            }
        }
    }

    private fun sameCodeWeights(code: String, replacing: String) = sameCodePeers(code, replacing).map { it.second }

    override fun onRank() {
        if (keyboard.rankVisible) return
        beginRank()
    }

    override fun onReorder(from: Int, to: Int) {
        if (from !in rankRows.indices || from == to) return
        val source = rankRows[from]
        if (source.fileName.isEmpty()) {
            publishRank("「${source.text}」不在词库里，不能改权重。", RankStatusTone.Warning)
            return
        }
        val step = KeyboardPrefs.candidateRankStep
        val weights = rankRows.map { it.weight }
        val newWeight = CandidateRankWeight.placed(weights, from, to, step) ?: return
        val oldWeight = source.weight
        val hadWeight = source.hasWeight
        if (newWeight == oldWeight && hadWeight) {
            publishRank("幅度 $step 没有拉开「${source.text}」和旁边候选的差距。", RankStatusTone.Warning)
            return
        }
        val moving = rankRows.removeAt(from)
        rememberRankRevert(moving)
        moving.weight = newWeight
        moving.hasWeight = true
        moving.edited = true
        val others = rankRows.map { it.weight }
        val index = CandidateRankWeight.index(newWeight, others)
        rankRows.add(index, moving)
        DictIndex.shared.updateWeight(
            cn.kylebing.meifeng.wubi.data.DictHit(
                moving.text, rankCode, newWeight, moving.comment, moving.fileName, moving.lineIndex
            ),
            newWeight
        )
        rankDirty = true
        if (index == to) {
            val shownOld = if (hadWeight) oldWeight.toString() else "无"
            publishRank("「${moving.text}」权重 $shownOld → $newWeight。点确认后重新加载词库。")
        } else {
            publishRank(
                "幅度 $step 大于和旁边候选的差距，「${moving.text}」现在是第 ${index + 1} 位，权重 $newWeight。",
                RankStatusTone.Warning
            )
        }
    }

    override fun onFinishRank() = finishRank(reload = rankDirty)

    override fun onCancelRank() = cancelRank()

    override fun onHeightChanged(height: Int) {
        syncKeyboardHeight()
        // 高度变化后立刻重算 insets，避免短暂穿透
        updateFullscreenMode()
    }

    private fun handleSelectCandidate(index: Int) {
        if (keyboard.addWord && keyboard.editingCode) return
        if (keyboard.english) return
        selectDisplayed(index)
    }

    private fun handleLiteral(text: String) {
        if (keyboard.pickingHanzi) return
        if (punctSymbols.isNotEmpty()) {
            handleCharacter(text)
            return
        }
        if (keyboard.addWord && keyboard.editingCode) {
            engine.post {
                engine.clearComposition()
                publish()
            }
            keyboard.appendAddWordCode(text)
            return
        }
        engine.post {
            val flushed = engine.flushUnmatchedIfNeeded()
            if (engine.isComposing) engine.clearComposition()
            val paint = engine.paint()
            handler.post {
                if (!flushed.isNullOrEmpty()) insertCommitted(flushed)
                applyPaint(paint)
                // 数字行上的小数点始终半角，不走标点里的句号
                if (text == ".") insertCommitted(text)
                else if (shouldPunct(text)) applyPunct(text)
                else if (commitPair(text)) Unit
                else if (keyboard.addWord) keyboard.appendAddWordText(text)
                else insertCommitted(text)
            }
        }
    }

    private fun handleCharacter(text: String) {
        if (keyboard.pickingHanzi) return
        if (punctSymbols.isNotEmpty()) {
            if (text.length == 1 && text[0].isDigit()) {
                val n = text.toInt()
                if (n in 1..9 && n - 1 in punctSymbols.indices) {
                    commitPunct(punctSymbols[n - 1])
                    return
                }
            }
            if (shouldPunct(text)) {
                applyPunct(text)
                return
            }
            punctSymbols = emptyList()
        }
        val english = keyboard.english
        val addWord = keyboard.addWord
        val editingCode = keyboard.editingCode
        val onSym = keyboard.page != KeyboardPage.Letters
        val upper = (keyboard.shift || keyboard.caps) && text.any { it.isLetter() }
        if (addWord && editingCode) {
            engine.post {
                engine.clearComposition()
                publish()
            }
            keyboard.appendAddWordCode(text)
            return
        }
        if (english) {
            insertCommitted(text)
            maybeCloseSymbol(text)
            return
        }
        engine.post {
            val composing = engine.isComposing
            val digit = text.length == 1 && text[0].isDigit()
            if (digit && (onSym || !composing)) {
                if (composing) engine.clearComposition()
                val paint = engine.paint()
                handler.post {
                    applyPaint(paint)
                    insertCommitted(text)
                    maybeCloseSymbol(text)
                }
                return@post
            }
            if (upper) {
                if (composing) engine.clearComposition()
                val paint = engine.paint()
                handler.post {
                    applyPaint(paint)
                    insertCommitted(text.uppercase())
                    maybeCloseSymbol(text)
                }
                return@post
            }
            if (PunctuationPrefs.item(text) != null) {
                val flushed = engine.flushUnmatchedIfNeeded()
                if (flushed != null) {
                    val paint = engine.paint()
                    handler.post {
                        if (flushed.isNotEmpty()) insertCommitted(flushed)
                        applyPaint(paint)
                        applyPunct(text)
                    }
                    return@post
                }
                if (!composing) {
                    handler.post { applyPunct(text) }
                    return@post
                }
            }
            val ch = text.firstOrNull()
            if (ch != null && ch.isLetter() && ch.code < 127) {
                engine.processLetter(ch)
                deliverCommit(onSym, text)
                return@post
            }
            if (digit && composing) {
                engine.processKey(text[0].code)
                deliverCommit(false, text)
                return@post
            }
            val pair = PunctuationPrefs.pairedCommit(text)
            if (pair != null && composing) engine.clearComposition()
            val paint = if (pair != null && composing) engine.paint() else null
            handler.post {
                if (paint != null) applyPaint(paint)
                if (!commitPair(text)) {
                    insertCommitted(text)
                    maybeCloseSymbol(text)
                }
            }
        }
    }

    // 成对符号一次写下左右，光标退到中间。造词没有独立光标，整对写进词条
    private fun commitPair(text: String): Boolean {
        if (keyboard.english) return false
        if (text.length == 1 && text[0].isLetterOrDigit()) return false
        val pair = PunctuationPrefs.pairedCommit(text) ?: return false
        val back = if (keyboard.addWord) 0 else pair.second.length
        commitPunct(pair.first + pair.second, cursorBack = back)
        return true
    }

    private fun shouldPunct(text: String, composing: Boolean = false): Boolean {
        if (keyboard.english) return false
        if (PunctuationPrefs.item(text) == null) return false
        if (keyboard.addWord && keyboard.editingCode) return false
        if (composing) return false
        return true
    }

    private fun applyPunct(key: String) {
        val symbols = PunctuationPrefs.symbols(key)
        val mode = PunctuationPrefs.mode(key)
        halfWidth(key, symbols.firstOrNull() ?: key)?.let { (t, replace) ->
            commitPunct(t, replace, stay = keyboard.page == KeyboardPage.Numbers && !replace && (key == "." || key == ":"))
            return
        }
        if (mode == PunctuationPrefs.Mode.Pair) {
            val pair = PunctuationPrefs.pairSymbols(key, symbols)
            if (pair != null) {
                val back = if (keyboard.addWord) 0 else pair.second.length
                commitPunct(pair.first + pair.second, cursorBack = back)
                return
            }
        }
        if (mode == PunctuationPrefs.Mode.Direct || mode == PunctuationPrefs.Mode.Pair || keyboard.addWord) {
            commitPunct(quotePair.directSymbol(key, symbols))
            return
        }
        punctSymbols = symbols
        displayed = symbols
        displayedComments = emptyList()
        specialCount = symbols.size
        keyboard.preedit = ""
        keyboard.candidates = symbols
        keyboard.comments = emptyList()
        keyboard.rankAvailable = false
        keyboard.invalidate()
    }

    private fun halfWidth(key: String, primary: String): Pair<String, Boolean>? {
        val rules = listOf("。" to ".", "，" to ",", "：" to ":")
        val rule = rules.firstOrNull { it.first == primary } ?: return null
        val prefix = contextBefore(2) ?: return null
        val last = prefix.lastOrNull() ?: return null
        if (last.isDigit() || last in '０'..'９') return rule.second to false
        if (last.toString() == rule.second && prefix.length >= 2) {
            val prev = prefix[prefix.length - 2]
            if (prev.isDigit() || prev in '０'..'９') return rule.first to true
        }
        return null
    }

    private fun contextBefore(limit: Int): String? {
        if (keyboard.addWord && !keyboard.editingCode) return keyboard.addWordText.takeLast(limit)
        val before = currentInputConnection?.getTextBeforeCursor(8, 0)?.toString()
        if (!before.isNullOrEmpty()) {
            caretTail = before.takeLast(8)
            return before.takeLast(limit)
        }
        return if (caretTail.isNotEmpty()) caretTail.takeLast(limit) else null
    }

    private fun commitPunct(text: String, replace: Boolean = false, stay: Boolean = false, cursorBack: Int = 0) {
        punctSymbols = emptyList()
        // 拨号盘留在当前页，方便连续输入数字
        val leave = keyboard.page == KeyboardPage.Numbers || keyboard.page == KeyboardPage.Symbols
        if (replace) {
            if (keyboard.addWord && !keyboard.editingCode) keyboard.deleteAddWord()
            else {
                currentInputConnection?.deleteSurroundingText(1, 0)
                if (caretTail.isNotEmpty()) caretTail = caretTail.dropLast(1)
            }
        }
        insertCommitted(text)
        // 成对符号上屏后，光标从末尾退回后半段之前
        if (cursorBack > 0 && !keyboard.addWord) {
            val drop = minOf(cursorBack, caretTail.length)
            if (drop > 0) caretTail = caretTail.dropLast(drop)
            val back = cursorBack
            handler.post {
                val ic = currentInputConnection ?: return@post
                val extracted = ic.getExtractedText(ExtractedTextRequest().apply { hintMaxChars = 100000 }, 0)
                val start = extracted?.selectionStart ?: -1
                if (start >= back) ic.setSelection(start - back, start - back)
            }
        }
        refreshCandidates()
        if (leave && !stay) maybeCloseSymbol(text)
    }

    private fun maybeCloseSymbol(text: String) {
        if (!KeyboardPrefs.closesSymbolPageAfterInput) return
        // 纯数字拨号盘不自动回字母；数字页上的小数点和冒号也留在本页
        if (keyboard.page != KeyboardPage.Numbers && keyboard.page != KeyboardPage.Symbols) return
        if (keyboard.page == KeyboardPage.Numbers && (text == "." || text == ":")) return
        handler.post { keyboard.setPage(KeyboardPage.Letters) }
    }

    private fun handleSpace() {
        if (punctSymbols.isNotEmpty()) {
            commitPunct(punctSymbols[0]); return
        }
        if (keyboard.addWord && keyboard.editingCode) return
        if (keyboard.english) {
            insertCommitted(" "); return
        }
        val addWord = keyboard.addWord
        engine.post {
            val paint = engine.paint()
            if (engine.isComposing && paint.specialCount > 0 && paint.texts.isNotEmpty()) {
                val text = paint.texts[0]
                engine.clearComposition()
                engine.noteLastCommit(text)
                val next = engine.paint()
                handler.post {
                    insertCommitted(text)
                    applyPaint(next)
                }
                return@post
            }
            if (engine.isComposing) {
                engine.processSpace()
                deliverCommit(false, "")
            } else if (addWord) {
                handler.post { keyboard.appendAddWordText(" ") }
            } else {
                handler.post { insertCommitted(" ") }
            }
        }
    }

    private fun handleReturn() {
        if (punctSymbols.isNotEmpty()) {
            punctSymbols = emptyList()
            refreshCandidates()
        }
        val addWord = keyboard.addWord
        val clears = KeyboardPrefs.enterClearsCode
        engine.post {
            if (clears && engine.isComposing) {
                engine.clearComposition()
                publish()
                return@post
            }
            if (engine.isComposing || engine.hasOverflow) {
                val text = engine.commitRaw()
                val paint = engine.paint()
                handler.post {
                    if (!text.isNullOrEmpty()) insertCommitted(text)
                    applyPaint(paint)
                }
            } else if (addWord) {
                handler.post { onSaveAddWord() }
            } else {
                handler.post { performReturn() }
            }
        }
    }

    private fun performReturn() {
        val ic = currentInputConnection ?: return
        val info = currentInputEditorInfo
        val action = info?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
        if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED &&
            (info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0
        ) {
            ic.performEditorAction(action)
        } else insertCommitted("\n")
    }

    private fun handleDelete() {
        if (punctSymbols.isNotEmpty()) {
            punctSymbols = emptyList()
            refreshCandidates()
            return
        }
        if (keyboard.pickingHanzi) {
            keyboard.undoPick(); return
        }
        val editingCode = keyboard.addWord && keyboard.editingCode
        val addWord = keyboard.addWord
        if (editingCode) {
            engine.post {
                engine.clearComposition()
                publish()
            }
            keyboard.deleteAddWord()
            return
        }
        engine.post {
            if (engine.hasOverflow || engine.preedit().isNotEmpty()) {
                engine.processDelete()
                deliverCommit(false, "")
            } else if (addWord) {
                handler.post { keyboard.deleteAddWord() }
            } else {
                handler.post {
                    currentInputConnection?.deleteSurroundingText(1, 0)
                    if (caretTail.isNotEmpty()) caretTail = caretTail.dropLast(1)
                }
            }
        }
    }

    private fun insertCommitted(text: String) {
        if (keyboard.addWord) {
            if (keyboard.editingCode) keyboard.editingCode = false
            keyboard.appendAddWordText(text)
        } else commitToHost(text)
    }

    private fun commitToHost(text: String) {
        currentInputConnection?.commitText(text, 1)
        caretTail = (caretTail + text).takeLast(8)
        RecentHanziStore.append(text)
        syncReturnKey()
    }

    private fun deliverCommit(closeSymbol: Boolean, symbolText: String) {
        val commit = engine.commitText()
        val paint = engine.paint()
        handler.post {
            if (!commit.isNullOrEmpty()) insertCommitted(commit)
            applyPaint(paint)
            if (closeSymbol) maybeCloseSymbol(symbolText)
        }
    }

    private fun publish() {
        val paint = engine.paint()
        handler.post { applyPaint(paint) }
    }

    private fun commitRaw() {
        engine.post {
            val text = engine.commitRaw() ?: return@post
            val paint = engine.paint()
            handler.post {
                insertCommitted(text)
                applyPaint(paint)
            }
        }
    }

    private fun selectDisplayed(index: Int) {
        if (punctSymbols.isNotEmpty()) {
            if (index in punctSymbols.indices) commitPunct(punctSymbols[index])
            return
        }
        if (index < 0 || index >= displayed.size) return
        val special = specialCount
        val chosen = displayed[index]
        if (index < special) {
            engine.post {
                engine.clearComposition()
                engine.noteLastCommit(chosen)
                val paint = engine.paint()
                handler.post {
                    insertCommitted(chosen)
                    applyPaint(paint)
                }
            }
            return
        }
        val rimeIndex = index - special
        engine.post {
            engine.select(rimeIndex)
            deliverCommit(false, "")
        }
    }

    private fun refreshCandidates() {
        if (punctSymbols.isNotEmpty()) return
        engine.post { publish() }
    }

    private fun applyPaint(paint: WubiEngine.CandidatePaint) {
        if (punctSymbols.isNotEmpty()) return
        displayed = paint.texts
        displayedComments = paint.comments
        specialCount = paint.specialCount
        keyboard.preedit = paint.preedit
        keyboard.candidates = paint.texts
        keyboard.comments = paint.comments
        keyboard.rankAvailable = canRank()
        keyboard.recentAvailable = RecentHanziStore.characters.isNotEmpty()
        if (paint.texts.isEmpty()) keyboard.expandVisible = false
        syncReturnKey()
        keyboard.invalidate()
    }

    private fun canRank(): Boolean {
        if (punctSymbols.isNotEmpty() || specialCount > 0) return false
        if (keyboard.english || keyboard.addWord || keyboard.pickingHanzi) return false
        if (displayed.size < 2 || keyboard.preedit.isEmpty()) return false
        if (DateTimeCandidates.candidates(keyboard.preedit) != null) return false
        val compact = keyboard.preedit.lowercase().filter { it.isLetter() || it == '\'' }
        if (compact.matches(Regex("^z[a-z]*'?$"))) return false
        return true
    }

    private fun beginRank() {
        if (!canRank()) return
        rankDirty = false
        rankDeployWasPending = AppPaths.prefs.getBoolean(UserDictWriter.NEEDS_DEPLOY_KEY, false)
        rankReverts.clear()
        rankCode = keyboard.preedit
        rankRows.clear()
        val trimmed = displayed.map { it.trim() }
        val hitsByText = DictIndex.shared.preferredHits(trimmed, rankCode)
        trimmed.forEachIndexed { i, text ->
            if (text.isEmpty()) return@forEachIndexed
            val hit = hitsByText[text]
            rankRows.add(
                RankEdit(
                    text = text,
                    comment = displayedComments.getOrNull(i).orEmpty().ifEmpty { hit?.note.orEmpty() },
                    weight = hit?.weight ?: 0,
                    hasWeight = hit?.weight != null,
                    fileName = hit?.fileName.orEmpty(),
                    lineIndex = hit?.lineIndex ?: -1
                )
            )
        }
        keyboard.rankVisible = true
        keyboard.expandVisible = false
        keyboard.rankCode = rankCode
        val adjustable = rankRows.count { it.fileName.isNotEmpty() }
        when {
            rankRows.isEmpty() -> publishRank("没有可以排序的候选。", RankStatusTone.Warning)
            adjustable == 0 -> publishRank("这些候选不在词库里，不能改权重。", RankStatusTone.Warning)
            else -> publishRank("")
        }
    }

    private fun publishRank(status: String, tone: RankStatusTone = RankStatusTone.Neutral) {
        keyboard.rankRows = rankRows.map {
            RankRow(it.text, if (KeyboardPrefs.showCommentInPanel) it.comment else "", if (it.hasWeight) it.weight.toString() else "—", it.fileName.isNotEmpty(), it.edited)
        }
        keyboard.rankStatus = status
        keyboard.rankStatusTone = tone
        keyboard.rankCode = rankCode
        keyboard.invalidate()
    }

    // 同一行只记第一次拖动前的原文，取消时整行写回去
    private fun rememberRankRevert(row: RankEdit) {
        if (row.fileName.isEmpty() || row.lineIndex < 0) return
        val file = java.io.File(AppPaths.userDir, row.fileName)
        if (rankReverts.any { it.file.path == file.path && it.lineIndex == row.lineIndex }) return
        val line = runCatching { DictIndex.shared.readLineAt(file, row.lineIndex) }.getOrNull() ?: return
        rankReverts.add(RankRevert(file, row.lineIndex, line))
    }

    private fun cancelRank() {
        val reverts = rankReverts.toList()
        rankReverts.clear()
        if (reverts.isNotEmpty()) {
            reverts.groupBy { it.file }.forEach { (file, items) ->
                val updates = items.associate { it.lineIndex to it.line }
                runCatching { DictIndex.shared.replaceLines(file, updates) }
            }
            DictIndex.shared.invalidate()
            if (!rankDeployWasPending) UserDictWriter.consumeNeedsDeploy()
        }
        rankDirty = false
        finishRank(reload = false)
    }

    private fun finishRank(reload: Boolean) {
        val code = rankCode
        rankDirty = false
        rankReverts.clear()
        rankRows.clear()
        keyboard.rankVisible = false
        engine.post {
            if (reload) {
                val ok = engine.redeploy()
                UserDictWriter.consumeNeedsDeploy()
                if (!ok) UserDictWriter.markNeedsDeploy()
                DictIndex.shared.reload()
                engine.clearComposition()
                engine.restore(code)
            }
            publish()
        }
    }
}

private data class RankRevert(val file: java.io.File, val lineIndex: Int, val line: String)
