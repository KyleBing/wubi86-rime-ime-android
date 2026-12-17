package cn.kylebing.meifeng.wubi.ime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.drawable.DrawableCompat
import cn.kylebing.meifeng.wubi.R
import cn.kylebing.meifeng.wubi.data.CandidateCodeStyle
import cn.kylebing.meifeng.wubi.data.CandidateRankWeight
import cn.kylebing.meifeng.wubi.data.KeyboardPrefs
import cn.kylebing.meifeng.wubi.data.PhoneKeyboardLayout
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

interface KeyboardListener {
    // 触点落下即反馈；sound 按按键类型选系统音效
    fun onTouchKey(sound: KeyClickSound = KeyClickSound.Standard)
    fun onKey(spec: KeySpec)
    fun onDeleteRepeatStart()
    fun onDeleteRepeatStop()
    fun onMoveCursor(offset: Int)
    fun onSelectCandidate(index: Int)
    fun onExpand()
    fun onTapCode()
    fun onAddWord()
    fun onRank()
    fun onCancelAddWord()
    fun onSaveAddWord()
    fun onSelectExpanded(index: Int)
    fun onReorder(from: Int, to: Int)
    fun onFinishRank()
    fun onCancelRank()
    fun onChooseInsert(index: Int)
    fun onOpenSection(id: String)
    fun onFinishPickHanzi(text: String)
    fun onAddWordChanged()
    fun onHeightChanged(height: Int)
}

data class RankRow(
    val text: String,
    val comment: String,
    val weightText: String,
    val adjustable: Boolean,
    val edited: Boolean
)

enum class RankStatusTone { Neutral, Warning, Error }

/** 仿 iOS 系统三页键盘：候选栏 + 四行键区 */
class KeyboardView(context: Context) : View(context) {
    var listener: KeyboardListener? = null
    var page = KeyboardPage.Letters
        private set
    var english = false
        private set
    var shift = false
        private set
    var caps = false
        private set
    var returnTitle = "换行"
        private set
    var returnFill = KeyFill.Standard
        private set

    fun updateReturnKey(title: String, fill: KeyFill) {
        if (returnTitle == title && returnFill == fill) return
        returnTitle = title
        returnFill = fill
        rebuild()
    }

    var needsGlobe = true
        set(value) {
            if (field == value) return
            field = value
            rebuild()
        }

    private var hostInputType = InputType.TYPE_CLASS_TEXT
    private var appliedPhoneLayout = PhoneKeyboardLayout.System
    private var altLatched = false
    private var altLocked = false
    private var lastAltAt = 0L
    private var altHoldFired = false
    private var altConsumedPress = false
    private val isAltActive get() = altLatched || altLocked
    private val usesQ10 get() = KeyboardPrefs.phoneLayout == PhoneKeyboardLayout.BlackberryQ10
    private val usesPhysical get() = KeyboardPrefs.phoneLayout == PhoneKeyboardLayout.Physical

    fun setHostInputType(type: Int) {
        if (hostInputType == type) return
        hostInputType = type
        if (english && (usesPhysical || usesQ10)) rebuild()
    }

    fun reloadPhoneLayoutFromPrefs() {
        val layout = KeyboardPrefs.phoneLayout
        if (layout == appliedPhoneLayout) return
        appliedPhoneLayout = layout
        rebuild()
    }

    // 设置页改了垫高/拉伸后，下次弹出键盘时重算高度
    fun reloadGeometryFromPrefs() {
        notifyHeight()
        rebuild()
    }

    fun setEnglishMode(value: Boolean) {
        if (english == value) return
        english = value
        shift = false
        caps = false
        if (english) {
            expandVisible = false
            rankVisible = false
        }
        rebuild()
    }

    var preedit = ""
        set(value) {
            if (field == value) return
            field = value
            resetCandidateScroll()
        }
    var candidates = listOf<String>()
        set(value) {
            if (field == value) return
            field = value
            if (value.isNotEmpty()) menuVisible = false
            resetCandidateScroll()
        }
    var comments = listOf<String>()
    var expandVisible = false
    var rankVisible = false
        set(value) {
            if (field == value) return
            field = value
            if (value) rankScrollY = 0f
        }
    var rankRows = listOf<RankRow>()
    var rankStatus = ""
    var rankStatusTone = RankStatusTone.Neutral
    var rankCode = ""
    var addWord = false
    var editingCode = false
    var addWordCode = ""
    var addWordText = ""
    var pickingHanzi = false
    var pickChars = listOf<String>()
    var pickSelected = mutableSetOf<Int>()
    var sameCode = listOf<String>()
    var sameWeights = listOf<Int>()
    var sameInsert = 0
    var sameHighlight = ""
    var menuVisible = false
    var rankAvailable = false
    var recentAvailable = false
    /** 候选是否溢出栏宽（展开按钮可点） */
    var expandEnabled = false
        private set
    /** 栏内能放下的候选数（对齐 iOS visibleCount） */
    var visibleCount = 0
        private set

    private var theme = KeyboardTheme.current(context)
    private val keys = mutableListOf<PlacedKey>()
    // 数字置于最上面时，这一行离开键区，画在候选栏上方
    private val prefixKeys = mutableListOf<PlacedKey>()
    private var prefixIndex = -1
    private var prefixFlick = false
    private var prefixDownY = 0f
    private val candidateRects = mutableListOf<RectF>()
    private val expandRects = mutableListOf<Pair<RectF, Int>>()
    // 工具胶囊：0 展开 / 1 排序 / 2 造词 / 3 取消造词 / 4 保存 / 5 完成选字 / 6 菜单 / 7 确认调序 / 8 取消调序
    private val toolHitRects = mutableListOf<Pair<RectF, Int>>()
    private var toolCapsuleRect = RectF()
    // 按下的工具按钮。抬起仍在这颗上才执行，滑开则取消
    private var toolDownAction = -1
    private var toolPressed = false
    private var pressedIndex = -1
    private var lastShiftAt = 0L
    private val handler = Handler(Looper.getMainLooper())
    private var deleteArmed = false
    private var spaceCursor = false
    private var lastSpaceX = 0f
    private var keyDownY = 0f
    private var flickSecondary = false
    // 123 已长按或上划进拨号盘，抬起不再切到符号数字页
    private var numpadHoldFired = false
    private var holdRunnable: Runnable? = null
    private val face = RectF()
    private val shadow = RectF()
    private val glyphBounds = Rect()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    // 候选横向滚动（收起且溢出时）
    private var candidateScrollX = 0f
    private var maxCandidateScroll = 0f
    private var barTracking = false
    private var barMoved = false
    private var barDownX = 0f
    private var barDownY = 0f
    private var barDownScroll = 0f
    private var pendingBarTapX = Float.NaN
    private var pendingBarTapY = Float.NaN
    // 造词左侧「编码 → 词条」热区，和右侧按钮分开
    private var addWordCodeRect = RectF()
    private var addWordTextRect = RectF()
    private var loneCodeRect = RectF()
    private var firstCodeRect = RectF()
    // 展开面板：按词宽流式排布，可纵/横滑
    private var expandScrollX = 0f
    private var expandScrollY = 0f
    private var maxExpandScrollX = 0f
    private var maxExpandScrollY = 0f
    private var expandTracking = false
    private var expandMoved = false
    private var expandAxis = 0
    private var expandDownX = 0f
    private var expandDownY = 0f
    private var expandDownScrollX = 0f
    private var expandDownScrollY = 0f
    private var pendingExpandX = 0f
    private var pendingExpandY = 0f
    // 同码条纵向滚动
    private var sameScrollY = 0f
    private var maxSameScroll = 0f
    private var sameTracking = false
    private var sameMoved = false
    private var sameDownY = 0f
    private var sameDownScroll = 0f
    // 按住新词拖到别的词前面
    private var sameDrag = false
    private var sameDragOrigin = 0
    private var sameDragX = 0f
    private var sameDragY = 0f
    private var sameDragW = 0f
    private var sameDragH = 0f
    private var sameHold: Runnable? = null
    private val sameRects = mutableListOf<RectF>()
    // 同码格子：>=0 点选名次，-1 新词空位，-2 移到末尾
    private val sameHits = mutableListOf<Int>()
    // 滑选：按下后滑动连续选中
    private var pickAnchor = -1
    private var pickDragMoved = false
    private val pickIndexForRect = mutableListOf<Int>()
    // 排序列表滚动；长按才拖动，避免和滚动抢手势
    private var rankListTop = 0f
    private var rankViewportBottom = 0f
    private var rankScrollY = 0f
    private var maxRankScroll = 0f
    private var rankTracking = false
    private var rankScrolling = false
    private var rankDownY = 0f
    private var rankLastY = 0f
    private var rankDownScroll = 0f
    private var rankPotential = -1
    private var rankHold: Runnable? = null
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    // 排序拖动
    private var rankDragFrom = -1
    private var rankDragTarget = -1
    private var rankDragOffsetY = 0f
    private var rankDragFingerY = 0f
    private val rankStepRects = mutableListOf<Pair<RectF, Int>>()
    private var rankDoneRect = RectF()
    private val rankRowRects = mutableListOf<RectF>()

    // 与 iOS SystemLikeKeyboardView 一致：候选栏 52 + 键区 212，键区可按比例拉伸
    private val barH get() = KeyboardTheme.dp(context, 52f)
    // 候选栏内容在纵向居中后再整体下移
    private val barContentDy = 6f
    private val baseKeyArea get() =
        KeyboardTheme.dp(context, 212f * KeyboardPrefs.heightScalePercent / 100f)
    private val numberRowOn get() = KeyboardPrefs.phoneNumberRowEnabled
    private val digitsAbove get() = numberRowOn && KeyboardPrefs.phoneDigitsAboveCandidates
    // 数字行在键区里时整块加高，单行高度不变；放到候选上方时单独占一行
    private val keyAreaH get() = baseKeyArea * (if (numberRowOn && !digitsAbove) 1.25f else 1f)
    private val topPrefixH get() = if (digitsAbove) baseKeyArea / 4f else 0f
    // 系统导航条占用的像素，手势条 inset 为 0 时靠用户垫高
    var systemBottomInset: Int = 0
        set(value) {
            val v = value.coerceAtLeast(0)
            if (field == v) return
            field = v
            notifyHeight()
        }
    private val bottomPadH get() =
        systemBottomInset + KeyboardTheme.dp(context, KeyboardPrefs.bottomPadDp.toFloat())
    private val phoneH get() = topPrefixH + barH + keyAreaH
    // 造词同码条加在键面上方：无词只留一行提示，有词固定高度并在内部滚动
    private val sameH get() = when {
        !addWord -> 0f
        sameCode.isEmpty() -> dp(34f)
        else -> dp(92f)
    }
    val contentHeight: Int get() = (phoneH + sameH + bottomPadH).toInt()
    // 键面下沿，垫高区域不放键
    // 数字行画在候选上方时，键区坐标仍从候选栏算起，高度里要扣掉那一行
    private val keysBottom get() = (height - bottomPadH - topPrefixH).coerceAtLeast(barH)
    private val toolCapsuleH get() = KeyboardTheme.dp(context, 30f)
    private val toolCapsuleMargin get() = KeyboardTheme.dp(context, 8f)

    fun resetCandidateScroll() {
        candidateScrollX = 0f
        expandScrollX = 0f
        expandScrollY = 0f
    }

    private fun dp(v: Float) = KeyboardTheme.dp(context, v)

    fun canExpand(): Boolean = expandEnabled || expandVisible

    data class PlacedKey(val spec: KeySpec, val cell: RectF)

    fun applyNight() {
        theme = KeyboardTheme.current(context)
        invalidate()
    }

    fun setPage(p: KeyboardPage) {
        if (page == p) return
        page = p
        menuVisible = false
        if (p != KeyboardPage.Letters) { shift = false; caps = false }
        clearAltLatch()
        rebuild()
    }

    fun toggleLanguage() {
        setEnglishMode(!english)
    }

    fun toggleShift() {
        val now = SystemClock.uptimeMillis()
        val dbl = now - lastShiftAt < 350
        lastShiftAt = now
        when {
            caps -> { caps = false; shift = false }
            dbl -> { caps = true; shift = true }
            else -> shift = !shift
        }
        rebuild()
    }

    fun consumeOneShotShift() {
        if (shift && !caps) { shift = false; rebuild() }
    }

    fun toggleAlt() {
        val now = SystemClock.uptimeMillis()
        val dbl = now - lastAltAt < 350
        lastAltAt = now
        when {
            altLocked -> { altLocked = false; altLatched = false }
            dbl -> { altLocked = true; altLatched = true }
            else -> altLatched = !altLatched
        }
        invalidate()
    }

    fun lockAlt() {
        altLocked = true
        altLatched = true
        invalidate()
    }

    fun consumeOneShotAlt() {
        if (altLatched && !altLocked) {
            altLatched = false
            invalidate()
        }
    }

    fun clearAltLatch() {
        if (!altLatched && !altLocked) return
        altLatched = false
        altLocked = false
        invalidate()
    }

    fun beginAddWord(code: String, text: String) {
        addWord = true
        addWordCode = code
        addWordText = text
        editingCode = false
        pickingHanzi = false
        expandVisible = false
        rankVisible = false
        sameScrollY = 0f
        listener?.onAddWordChanged()
        notifyHeight()
        invalidate()
    }

    fun endAddWord() {
        addWord = false
        addWordCode = ""
        addWordText = ""
        editingCode = false
        sameCode = emptyList()
        sameWeights = emptyList()
        sameInsert = 0
        listener?.onAddWordChanged()
        notifyHeight()
        invalidate()
    }

    fun appendAddWordText(t: String) { addWordText += t; listener?.onAddWordChanged(); invalidate() }
    fun appendAddWordCode(t: String) {
        val c = t.lowercase().filter { it.isLetter() }
        if (addWordCode.length + c.length <= 4) addWordCode += c
        listener?.onAddWordChanged(); invalidate()
    }
    fun deleteAddWord() {
        if (editingCode) {
            if (addWordCode.isNotEmpty()) addWordCode = addWordCode.dropLast(1)
        } else if (addWordText.isNotEmpty()) addWordText = addWordText.dropLast(1)
        listener?.onAddWordChanged(); invalidate()
    }

    fun beginPick(chars: List<String>) {
        pickingHanzi = true
        pickChars = chars
        pickSelected.clear()
        expandVisible = false
        rankVisible = false
        invalidate()
    }

    fun endPick() {
        pickingHanzi = false
        pickChars = emptyList()
        pickSelected.clear()
        invalidate()
    }

    fun undoPick() {
        if (pickSelected.isNotEmpty()) {
            pickSelected.remove(pickSelected.maxOrNull()!!)
            invalidate()
        } else endPick()
    }

    fun commitPick() {
        val text = pickChars.indices.filter { it in pickSelected }.joinToString("") { pickChars[it] }
        listener?.onFinishPickHanzi(text)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, contentHeight)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        rebuild()
    }

    private fun notifyHeight() {
        listener?.onHeightChanged(contentHeight)
        requestLayout()
    }

    private fun rebuild() {
        keys.clear()
        if (width <= 0) return
        appliedPhoneLayout = KeyboardPrefs.phoneLayout
        var rows = applyNumberRow(layout())
        prefixKeys.clear()
        if (digitsAbove && rows.isNotEmpty()) {
            placePrefix(rows.first())
            rows = rows.drop(1)
        }
        val prefixed = numberRowOn && !digitsAbove && page != KeyboardPage.Numpad
        val top = barH + sameH
        val rowH = (keysBottom - top).coerceAtLeast(1f) / rows.size.coerceAtLeast(1).toFloat()
        rows.forEachIndexed { ri, row ->
            val y = top + ri * rowH
            val staggerIndex = if (prefixed) ri - 1 else ri
            // 拨号盘和多出来的数字行都等宽，不走字母错位
            if (page == KeyboardPage.Numpad || (prefixed && ri == 0)) {
                val count = row.size.coerceAtLeast(1)
                val cellW = width / count.toFloat()
                var x = 0f
                row.forEach { spec ->
                    keys.add(PlacedKey(spec, RectF(x + 0.5f, y, x + cellW - 0.5f, y + rowH)))
                    x += cellW
                }
                return@forEachIndexed
            }
            if (staggerIndex <= 2 || usesQ10) {
                val plan = phoneRowPlan(row, staggerIndex.coerceAtLeast(0))
                var x = plan.first * width
                row.forEachIndexed { i, spec ->
                    val cellW = plan.second[i] * width
                    keys.add(PlacedKey(spec, RectF(x + 0.5f, y, x + cellW - 0.5f, y + rowH)))
                    x += cellW
                }
            } else {
                val total = row.sumOf { it.widthFactor.toDouble() }.toFloat().coerceAtLeast(0.01f)
                var x = 0f
                row.forEach { spec ->
                    val cellW = width * (spec.widthFactor / total)
                    keys.add(PlacedKey(spec, RectF(x + 0.5f, y, x + cellW - 0.5f, y + rowH)))
                    x += cellW
                }
            }
        }
        invalidate()
    }

    // 与 iOS phoneRowPlan 一致：系统式第二排半格；实体错位按 Magic Keyboard 偏移
    private fun phoneRowPlan(specs: List<KeySpec>, rowIndex: Int): Pair<Float, List<Float>> {
        val unit = 0.1f
        if (usesQ10) {
            if (rowIndex <= 2) {
                val each = 1f / max(specs.size, 1)
                return 0f to specs.map { each }
            }
            val total = specs.sumOf { it.widthFactor.toDouble() }.toFloat().coerceAtLeast(0.01f)
            val scale = 0.8f / total
            return 0.1f to specs.map { it.widthFactor * scale }
        }
        fun isLetter(spec: KeySpec) = spec.action == KeyAction.Character
        val letterCount = specs.count { isLetter(it) }
        if (!usesPhysical) {
            val leadingPad = if (rowIndex == 1) unit * 0.5f else 0f
            val specials = specs.size - letterCount
            val remain = max(1f - leadingPad - letterCount * unit, 0.01f)
            val specialWidth = if (specials > 0) remain / specials else unit
            return leadingPad to specs.map { if (isLetter(it)) unit else specialWidth }
        }
        val stagger = phoneStaggerUnits(rowIndex) * unit
        val leadingSpecials = specs.takeWhile { !isLetter(it) }.size
        val trailingSpecials = specs.size - leadingSpecials - letterCount
        val midTrailing = max(trailingSpecials - 1, 0)
        val lettersWidth = (letterCount + midTrailing) * unit
        val remain = max(1f - stagger - lettersWidth, 0.01f)
        val widths = ArrayList<Float>(specs.size)
        if (leadingSpecials > 0) {
            val each = stagger / leadingSpecials
            repeat(leadingSpecials) { widths.add(each) }
        }
        val rest = specs.drop(leadingSpecials)
        rest.forEachIndexed { offset, spec ->
            val isLast = offset == rest.lastIndex
            widths.add(
                if (isLetter(spec) || (!isLast && !isLetter(spec) && trailingSpecials > 1)) unit
                else remain
            )
        }
        val leadingPad = if (leadingSpecials == 0) stagger else 0f
        return leadingPad to widths
    }

    // 数字行打开时在现有键面上面加一行。关掉时布局和原来一样
    private fun applyNumberRow(rows: List<List<KeySpec>>): List<List<KeySpec>> {
        if (!numberRowOn) return rows
        val extra = when {
            page == KeyboardPage.Letters -> phoneDigitRow()
            page == KeyboardPage.Numpad -> symbolKeys(listOf("±", "√", "^", "π", ":", "°"))
            usesQ10 && page == KeyboardPage.Symbols ->
                symbolKeys(listOf("～", "〈", "〉", "〔", "〕", "〖", "〗", "——", "•", "‰"))
            usesQ10 && page == KeyboardPage.Numbers ->
                symbolKeys(listOf("√", "π", "≈", "≤", "≥", "←", "→", "′", "″", "№"))
            page == KeyboardPage.Numbers -> symbolKeys(numberPageExtra())
            else -> symbolKeys(symbolPageExtra())
        }
        return listOf(extra) + rows
    }

    private fun placePrefix(row: List<KeySpec>) {
        val h = topPrefixH
        if (h <= 0f || width <= 0 || row.isEmpty()) return
        val cellW = width / row.size.toFloat()
        var x = 0f
        row.forEach { spec ->
            prefixKeys.add(PlacedKey(spec, RectF(x + 0.5f, 0f, x + cellW - 0.5f, h)))
            x += cellW
        }
    }

    // 10 键对齐字母顶排。小数点放在 5 的上划，直出半角点
    private fun phoneDigitRow(): List<KeySpec> {
        val marks = mapOf("5" to ".", "6" to "+", "7" to "-", "8" to "×", "9" to "÷", "0" to "=")
        return listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0").map { digit ->
            KeySpec(digit, KeyAction.Character, digit, secondary = marks[digit])
        }
    }

    private fun symbolKeys(items: List<String>) = items.map { KeySpec(it, KeyAction.Character, it) }

    private fun numberPageExtra(): List<String> = if (english) {
        listOf("`", "!", "^", "°", "•", "€", "£", "¥", "©", "®")
    } else {
        listOf("～", "〈", "〉", "〔", "〕", "〖", "〗", "…", "——", "·")
    }

    private fun symbolPageExtra(): List<String> = if (english) {
        listOf("√", "π", "≈", "≤", "≥", "←", "→", "‰", "‹", "›")
    } else {
        listOf("√", "π", "≈", "≤", "≥", "←", "→", "‰", "￥", "′")
    }

    private fun phoneStaggerUnits(rowIndex: Int): Float = when (rowIndex) {
        1 -> 1.88f - 1.6f
        2 -> 2.465f - 1.6f
        else -> 0f
    }

    private fun layout(): List<List<KeySpec>> {
        val current = page
        // 纯数字拨号盘与 Q10 / 系统式共用同一套，不跟字母错位
        if (current == KeyboardPage.Numpad) return numpadLayout()
        if (usesQ10) return when (current) {
            KeyboardPage.Letters -> q10LetterLayout()
            KeyboardPage.Symbols -> q10SymbolLayout(pageTwo = false)
            KeyboardPage.Numbers -> q10SymbolLayout(pageTwo = true)
            KeyboardPage.Numpad -> numpadLayout()
        }
        return when (current) {
            KeyboardPage.Letters -> letterLayout()
            KeyboardPage.Numbers -> numberLayout()
            KeyboardPage.Symbols -> symbolLayout()
            KeyboardPage.Numpad -> numpadLayout()
        }
    }

    private fun letterLayout(): List<List<KeySpec>> {
        val upper = if (english) shift || caps else true
        val bold = !english && (shift || caps)
        val physical = usesPhysical
        // 系统式 / 实体：上划小字一律右上；左右分边只在 Q10
        fun chars(s: String) = s.map { c ->
            val raw = c.toString()
            val text = if (upper) raw.uppercase() else raw.lowercase()
            val payload = if (english) text else raw.lowercase()
            KeySpec(text, KeyAction.Character, payload, bold = bold, secondary = letterFlickSecondary(raw))
        }
        val lang = if (english) "英" else "中"
        val zTrail = if (physical) listOf(phoneSelectSecondKey(), phoneDeleteKey())
        else listOf(phoneDeleteKey())
        return listOf(
            chars("qwertyuiop"),
            chars("asdfghjkl"),
            listOf(
                KeySpec(
                    "",
                    KeyAction.Shift,
                    widthFactor = if (physical) 0.87f else 1.5f,
                    special = true,
                    showsPopup = false,
                    bold = shift || caps
                )
            ) + chars("zxcvbnm") + zTrail,
            bottom(KeySpec("123", KeyAction.SwitchNumbers, widthFactor = 1.4f, special = true, showsPopup = false), lang)
        )
    }

    // 字母上划快捷：顶排数字，其余常用符号。中英标点直接给出，不走 keyFaceSymbol
    // X 的中文是省略号 ……，不是下划线那条破折号 ——
    private fun letterFlickSecondary(letter: String): String? {
        if (numberRowOn && letter.lowercase() in "qwertyuiop") return null
        val zh = !english
        return when (letter.lowercase()) {
            "q" -> "1"
            "w" -> "2"
            "e" -> "3"
            "r" -> "4"
            "t" -> "5"
            "y" -> "6"
            "u" -> "7"
            "i" -> "8"
            "o" -> "9"
            "p" -> "0"
            "a" -> "@"
            "s" -> "#"
            "d" -> if (zh) "￥" else "$"
            "f" -> "%"
            "g" -> "&"
            "h" -> "*"
            "j" -> if (zh) "（" else "("
            "k" -> if (zh) "）" else ")"
            "l" -> if (zh) "、" else "/"
            "z" -> if (zh) "—" else "-"
            "x" -> if (zh) "……" else "_"
            "c" -> if (zh) "：" else ":"
            "v" -> if (zh) "？" else "?"
            "b" -> if (zh) "！" else "!"
            "n" -> if (zh) "，" else ","
            "m" -> if (zh) "。" else "."
            else -> null
        }
    }

    // 中文键面改标中文标点，英文保持半角
    private fun keyFaceSymbol(symbol: String): String {
        if (english) return symbol
        return when (symbol) {
            "," -> "，"
            "." -> "。"
            "'" -> "‘"
            "\"" -> "“"
            "(" -> "（"
            ")" -> "）"
            ":" -> "："
            ";" -> "；"
            "?" -> "？"
            "!" -> "！"
            "/" -> "、"
            "-" -> "—"
            "_" -> "——"
            "$" -> "￥"
            else -> symbol
        }
    }

    private fun phoneSelectSecondKey(widthFactor: Float = 1f, altZero: Boolean = false): KeySpec {
        val alt = if (altZero) "0" else null
        if (english) {
            val symbol = englishExtraKeySymbol()
            return KeySpec(
                symbol, KeyAction.Character, symbol,
                widthFactor = widthFactor, special = true, showsPopup = false,
                secondary = alt, secondaryLeading = true
            )
        }
        return KeySpec(
            "2", KeyAction.SelectCandidate, "1",
            widthFactor = widthFactor, special = true, showsPopup = false,
            secondary = alt, secondaryLeading = true
        )
    }

    private fun englishExtraKeySymbol(): String {
        val v = hostInputType and InputType.TYPE_MASK_VARIATION
        return if (
            v == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
            v == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
        ) "@" else "."
    }

    private fun phoneDeleteKey(widthFactor: Float = 1.5f) =
        KeySpec("", KeyAction.Delete, widthFactor = widthFactor, special = true, showsPopup = false)

    private val q10TopAlt = listOf(
        "q" to "#", "w" to "1", "e" to "2", "r" to "3", "t" to "(",
        "y" to ")", "u" to "_", "i" to "-", "o" to "+", "p" to "@"
    )
    private val q10HomeAlt = listOf(
        "a" to "*", "s" to "4", "d" to "5", "f" to "6", "g" to "/",
        "h" to ":", "j" to ";", "k" to "'", "l" to "\""
    )
    private val q10BottomAlt = listOf(
        "z" to "7", "x" to "8", "c" to "9", "v" to "?", "b" to "!",
        "n" to ",", "m" to "."
    )
    // 数字行打开后换掉 1–9，原来的非数字符号留在原位
    private val q10TopAltNumberRow = listOf(
        "q" to "#", "w" to "~", "e" to "€", "r" to "£", "t" to "(",
        "y" to ")", "u" to "_", "i" to "-", "o" to "+", "p" to "@"
    )
    private val q10HomeAltNumberRow = listOf(
        "a" to "*", "s" to "¥", "d" to "¢", "f" to "°", "g" to "/",
        "h" to ":", "j" to ";", "k" to "'", "l" to "\""
    )
    private val q10BottomAltNumberRow = listOf(
        "z" to "&", "x" to "=", "c" to "\\", "v" to "?", "b" to "!",
        "n" to ",", "m" to "."
    )

    private fun q10Letter(raw: String, alt: String, column: Int): KeySpec {
        val upper = if (english) shift || caps else true
        val bold = !english && (shift || caps)
        val text = if (upper) raw.uppercase() else raw.lowercase()
        val payload = if (english) text else raw.lowercase()
        return KeySpec(
            text, KeyAction.Character, payload,
            bold = bold, secondary = keyFaceSymbol(alt), secondaryLeading = column < 5
        )
    }

    private fun q10LetterLayout(): List<List<KeySpec>> {
        val topAlt = if (numberRowOn) q10TopAltNumberRow else q10TopAlt
        val homeAlt = if (numberRowOn) q10HomeAltNumberRow else q10HomeAlt
        val bottomAlt = if (numberRowOn) q10BottomAltNumberRow else q10BottomAlt
        val top = topAlt.mapIndexed { i, p -> q10Letter(p.first, p.second, i) }
        val home = homeAlt.mapIndexed { i, p -> q10Letter(p.first, p.second, i) } +
            listOf(phoneDeleteKey(1f))
        val zRow = listOf(
            KeySpec("alt", KeyAction.Alt, widthFactor = 1f, special = true, showsPopup = false)
        ) + bottomAlt.mapIndexed { i, p -> q10Letter(p.first, p.second, i + 1) } + listOf(
            KeySpec("$", KeyAction.Character, "$", widthFactor = 1f, showsPopup = false),
            KeySpec(returnTitle, KeyAction.Return, widthFactor = 1f, special = true, showsPopup = false, fill = returnFill)
        )
        return listOf(top, home, zRow, q10BottomRow(symCloses = false))
    }

    private fun q10SymbolLayout(pageTwo: Boolean): List<List<KeySpec>> {
        fun c(items: List<String>) = items.map { KeySpec(it, KeyAction.Character, it) }
        val half = KeySpec(
            "1/2",
            if (pageTwo) KeyAction.SwitchSymbols else KeyAction.SwitchNumbers,
            widthFactor = 1f, special = true, showsPopup = false
        )
        val del = phoneDeleteKey(1f)
        return if (pageTwo) listOf(
            c(listOf("[", "]", "{", "}", "<", ">", "=", "+", "±", "≠")),
            c(listOf("\\", "|", "^", "~", "$", "€", "£", "¥", "•", "°")),
            listOf(half) + c(listOf("©", "®", "™", "§", "¶", "`", "※", "☆")) + listOf(del),
            q10BottomRow(symCloses = true)
        ) else if (english) listOf(
            c(listOf(",", ".", "?", "!", "/", ";", ":", "\"", "'", "…")),
            c(listOf("[", "]", "{", "}", "<", ">", "(", ")", "-", "·")),
            listOf(half) + c(listOf("@", "#", "%", "&", "*", "+", "-", "|")) + listOf(del),
            q10BottomRow(symCloses = true)
        ) else listOf(
            c(listOf("，", "。", "？", "！", "、", "；", "：", "“", "”", "…")),
            c(listOf("【", "】", "《", "》", "（", "）", "‘", "’", "—", "·")),
            listOf(half) + c(listOf("@", "#", "%", "&", "*", "+", "-", "|")) + listOf(del),
            q10BottomRow(symCloses = true)
        )
    }

    private fun q10BottomRow(symCloses: Boolean): List<KeySpec> {
        val lang = if (english) "英" else "中"
        val side = 1.2f
        val shiftKey = KeySpec(
            "⇧", KeyAction.Shift, widthFactor = side, special = true, showsPopup = false, bold = this.shift || caps
        )
        val langKey = KeySpec(lang, KeyAction.ToggleLanguage, widthFactor = side, special = true, showsPopup = false)
        val sideCount = if (needsGlobe) 5f else 4f
        val space = KeySpec("", KeyAction.Space, widthFactor = 8f - side * sideCount, showsPopup = false)
        val sym = KeySpec(
            "sym",
            if (symCloses) KeyAction.SwitchLetters else KeyAction.SwitchSymbols,
            widthFactor = side, special = true, showsPopup = false
        )
        // 数字行打开后，这颗键不再标 0
        val second = phoneSelectSecondKey(side, altZero = !numberRowOn)
        return if (needsGlobe) {
            listOf(
                shiftKey, second,
                KeySpec("", KeyAction.NextInput, widthFactor = side, special = true, showsPopup = false),
                space, sym, langKey
            )
        } else {
            listOf(shiftKey, second, space, sym, langKey)
        }
    }

    private fun numberLayout(): List<List<KeySpec>> {
        fun c(items: List<String>) = items.map { KeySpec(it, KeyAction.Character, it) }
        val physical = usesPhysical
        val switchKey = KeySpec(
            "#+=",
            KeyAction.SwitchSymbols,
            widthFactor = if (physical) 0.87f else 1.5f,
            special = true,
            showsPopup = false
        )
        // 顶排保留数字。逗号句号和引号跟中英文切换；中文句号上划仍是半角点
        val row2: List<KeySpec>
        val row3: List<KeySpec>
        val row3Extra: String
        if (english) {
            row2 = c(listOf("[", "]", "{", "}", "<", ">", "+", "-", ":"))
            row3 = c(listOf("\\", "|", ";", "\"", "'", ",", "."))
            row3Extra = "^"
        } else {
            row2 = c(listOf("【", "】", "《", "》", "（", "）", "「", "」")).toMutableList().also {
                it.add(KeySpec(":", KeyAction.Character, ":", secondary = "；"))
            }
            row3 = listOf(
                KeySpec("+", KeyAction.Character, "+"),
                KeySpec("-", KeyAction.Character, "-"),
                KeySpec("“", KeyAction.Character, "“"),
                KeySpec("”", KeyAction.Character, "”"),
                KeySpec("‘", KeyAction.Character, "‘", secondary = "’"),
                KeySpec("，", KeyAction.Character, "，", secondary = ","),
                KeySpec("。", KeyAction.Character, "。", secondary = ".")
            )
            row3Extra = "；"
        }
        val lang = if (english) "英" else "中"
        val third = listOf(switchKey) + row3 +
            if (physical) c(listOf(row3Extra)) + listOf(phoneDeleteKey()) else listOf(phoneDeleteKey())
        return listOf(
            c(listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")),
            row2,
            third,
            bottom(KeySpec("ABC", KeyAction.SwitchLetters, widthFactor = 1.4f, special = true, showsPopup = false), lang)
        )
    }

    // 对齐 iOS phoneNumpadLayout：左运算、中数字、右功能。左下回字母，右下收起
    private fun numpadLayout(): List<List<KeySpec>> {
        fun k(s: String) = KeySpec(s, KeyAction.Character, s, showsPopup = false)
        val backTitle = if (english) "ABC" else "五笔"
        return listOf(
            listOf(k("+"), k("-"), k("1"), k("2"), k("3"), phoneDeleteKey(1f)),
            listOf(
                k("×"), k("/"), k("4"), k("5"), k("6"),
                KeySpec(returnTitle, KeyAction.Return, widthFactor = 1f, special = true, showsPopup = false, fill = returnFill)
            ),
            listOf(
                k("("), k(")"), k("7"), k("8"), k("9"),
                KeySpec("#+=", KeyAction.SwitchSymbols, widthFactor = 1f, special = true, showsPopup = false)
            ),
            listOf(
                KeySpec(backTitle, KeyAction.SwitchLetters, widthFactor = 1f, special = true, showsPopup = false),
                k("%"), k("="), k("0"), k("."),
                KeySpec("", KeyAction.Dismiss, widthFactor = 1f, special = true, showsPopup = false)
            )
        )
    }

    private fun symbolLayout(): List<List<KeySpec>> {
        fun c(items: List<String>) = items.map { KeySpec(it, KeyAction.Character, it) }
        val physical = usesPhysical
        val switchKey = KeySpec(
            "123",
            KeyAction.SwitchNumbers,
            widthFactor = if (physical) 0.87f else 1.5f,
            special = true,
            showsPopup = false
        )
        // 英文一层已有 +-。中文一层换下来的书名号放在行首
        val row1 = if (english) {
            listOf("+", "-", "×", "÷", "=", "_", "~", "^", "|", "\\")
        } else {
            listOf("『", "』", "×", "÷", "=", "_", "~", "^", "|", "\\")
        }
        val row2 = listOf("€", "£", "¥", "¢", "℃", "°", "©", "®", "™")
        val row3 = listOf("§", "¶", "※", "☆", "★", "∞", "≠")
        val lang = if (english) "英" else "中"
        val third = listOf(switchKey) + c(row3) +
            if (physical) c(listOf("±")) + listOf(phoneDeleteKey()) else listOf(phoneDeleteKey())
        return listOf(
            c(row1),
            c(row2),
            third,
            bottom(KeySpec("ABC", KeyAction.SwitchLetters, widthFactor = 1.4f, special = true, showsPopup = false), lang)
        )
    }

    private fun bottom(leading: KeySpec, lang: String): List<KeySpec> {
        // 对齐 iOS phoneBottomRow：有地球键时 123/地球/中英/空格/回车
        return if (needsGlobe) {
            listOf(
                leading.copy(widthFactor = 1.2f),
                KeySpec("", KeyAction.NextInput, widthFactor = 1.0f, special = true, showsPopup = false),
                KeySpec(lang, KeyAction.ToggleLanguage, widthFactor = 1.0f, special = true, showsPopup = false),
                KeySpec("", KeyAction.Space, widthFactor = 4.5f, showsPopup = false, badge = if (english) null else "五"),
                KeySpec(returnTitle, KeyAction.Return, widthFactor = 2.1f, special = true, showsPopup = false, fill = returnFill)
            )
        } else {
            listOf(
                leading.copy(widthFactor = 1.4f),
                KeySpec(lang, KeyAction.ToggleLanguage, widthFactor = 1.1f, special = true, showsPopup = false),
                KeySpec("", KeyAction.Space, widthFactor = 5.2f, showsPopup = false, badge = if (english) null else "五"),
                KeySpec(returnTitle, KeyAction.Return, widthFactor = 2.1f, special = true, showsPopup = false, fill = returnFill)
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        textPaint.alpha = 255
        canvas.drawColor(theme.background)
        if (topPrefixH > 0f) drawPrefixKeys(canvas)
        val shifted = canvas.save()
        if (topPrefixH > 0f) canvas.translate(0f, topPrefixH)
        drawBar(canvas)
        if (sameH > 0) drawSameCode(canvas)
        val radius = KeyboardTheme.dp(context, 5.5f)
        val insetX = KeyboardTheme.dp(context, 3f)
        val insetY = KeyboardTheme.dp(context, 5.5f)
        val shadowDy = KeyboardTheme.dp(context, 1f)
        keys.forEachIndexed { i, k ->
            val latched = (k.spec.action == KeyAction.Alt && isAltActive) ||
                (usesQ10 && k.spec.title == "sym" && page != KeyboardPage.Letters)
            val pressed = i == pressedIndex || latched
            face.set(k.cell.left + insetX, k.cell.top + insetY, k.cell.right - insetX, k.cell.bottom - insetY)
            // iOS 键帽底阴影（按下时收起）
            if (!pressed) {
                paint.style = Paint.Style.FILL
                paint.color = theme.keyShadow
                shadow.set(face.left, face.top + shadowDy, face.right, face.bottom + shadowDy)
                canvas.drawRoundRect(shadow, radius, radius, paint)
            }
            paint.color = when {
                k.spec.fill == KeyFill.Primary && pressed -> theme.primaryPressed
                k.spec.fill == KeyFill.Primary -> theme.primaryFill
                pressed && k.spec.special -> theme.specialPressed
                pressed -> theme.keyPressed
                k.spec.special -> theme.specialFill
                else -> theme.keyFill
            }
            canvas.drawRoundRect(face, radius, radius, paint)
            drawKeyContent(canvas, k.spec, face, pressed)
            // iOS 字符键按下红三角预览
            if (pressed && k.spec.showsPopup && k.spec.action == KeyAction.Character) {
                drawPopupTriangle(canvas, face)
            }
        }
        if (expandVisible) drawExpand(canvas)
        if (rankVisible) drawRank(canvas)
        if (menuVisible) drawAppMenu(canvas)
        canvas.restoreToCount(shifted)
    }

    private fun drawPrefixKeys(canvas: Canvas) {
        // 上下留白和阴影跟字母键同一套，键帽高度才对齐
        val radius = KeyboardTheme.dp(context, 5.5f)
        val insetX = KeyboardTheme.dp(context, 3f)
        val insetY = KeyboardTheme.dp(context, 5.5f)
        val shadowDy = KeyboardTheme.dp(context, 1f)
        prefixKeys.forEachIndexed { i, k ->
            val pressed = i == prefixIndex
            face.set(k.cell.left + insetX, k.cell.top + insetY, k.cell.right - insetX, k.cell.bottom - insetY)
            if (!pressed) {
                paint.style = Paint.Style.FILL
                paint.color = theme.keyShadow
                shadow.set(face.left, face.top + shadowDy, face.right, face.bottom + shadowDy)
                canvas.drawRoundRect(shadow, radius, radius, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = when {
                pressed && k.spec.special -> theme.specialPressed
                pressed -> theme.keyPressed
                k.spec.special -> theme.specialFill
                else -> theme.keyFill
            }
            canvas.drawRoundRect(face, radius, radius, paint)
            val savedFlick = flickSecondary
            if (pressed) flickSecondary = prefixFlick
            drawKeyContent(canvas, k.spec, face, pressed)
            flickSecondary = savedFlick
        }
    }

    private val menuRects = mutableListOf<Pair<RectF, String>>()

    // 空闲时从剪影打开：外观、输入、词库、账户
    private fun drawAppMenu(canvas: Canvas) {
        paint.style = Paint.Style.FILL
        paint.color = theme.panelFill
        canvas.drawRect(0f, barH, width.toFloat(), keysBottom, paint)
        menuRects.clear()
        val items = listOf(
            "look" to "外观触感",
            "input" to "输入习惯",
            "lexicon" to "词库管理",
            "account" to "账户同步"
        )
        val columns = 3
        val gap = dp(10f)
        val inset = dp(12f)
        val cellW = (width - inset * 2 - gap * (columns - 1)) / columns
        val cellH = dp(72f)
        items.forEachIndexed { i, (id, title) ->
            val col = i % columns
            val row = i / columns
            val left = inset + col * (cellW + gap)
            val top = barH + inset + row * (cellH + gap)
            val rect = RectF(left, top, left + cellW, top + cellH)
            menuRects.add(rect to id)
            paint.color = theme.keyFill
            canvas.drawRoundRect(rect, dp(12f), dp(12f), paint)
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = dp(14f)
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textPaint.color = theme.title
            val ty = rect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(title, rect.centerX(), ty, textPaint)
        }
        textPaint.typeface = Typeface.DEFAULT
    }

    private fun drawKeyContent(canvas: Canvas, spec: KeySpec, face: RectF, pressed: Boolean) {
        textPaint.textAlign = Paint.Align.CENTER
        val primary = spec.fill == KeyFill.Primary
        val disabled = spec.fill == KeyFill.Disabled
        textPaint.alpha = if (disabled) 90 else 255
        textPaint.color = if (primary) theme.primaryTitle else theme.title
        textPaint.typeface = if (spec.bold) Typeface.create(Typeface.DEFAULT, Typeface.BOLD) else Typeface.DEFAULT
        when (spec.action) {
            KeyAction.Shift -> drawShiftIcon(canvas, face, filled = shift || caps)
            KeyAction.Delete -> drawDeleteIcon(canvas, face)
            KeyAction.Dismiss -> drawDismissIcon(canvas, face)
            KeyAction.NextInput -> drawGlobeIcon(canvas, face)
            KeyAction.Space -> {
                spec.badge?.let { b ->
                    textPaint.textAlign = Paint.Align.RIGHT
                    textPaint.textSize = KeyboardTheme.dp(context, 11f)
                    textPaint.color = theme.hint
                    canvas.drawText(
                        b,
                        face.right - KeyboardTheme.dp(context, 8f),
                        face.bottom - KeyboardTheme.dp(context, 6f),
                        textPaint
                    )
                    textPaint.textAlign = Paint.Align.CENTER
                }
            }
            else -> {
                val title = if (pressed && flickSecondary) spec.secondary ?: spec.title else spec.title
                if (title.isEmpty()) return
                val isLower = title.length == 1 && title[0].isLetter() && title[0].isLowerCase()
                textPaint.textSize = KeyboardTheme.dp(
                    context,
                    when {
                        spec.special -> 15f
                        isLower -> 25f
                        else -> 22f
                    }
                )
                // 按字形墨迹居中，避免符号页标点因字框不对称看起来偏了
                drawGlyphCentered(canvas, title, face.centerX(), face.centerY(), textPaint)
                val secondary = spec.secondary
                if (!secondary.isNullOrEmpty()) {
                    val base = KeyboardTheme.dp(context, 11f) - 4f
                    textPaint.textSize = (base * KeyboardPrefs.secondarySymbolSizeScale()).coerceAtLeast(KeyboardTheme.dp(context, 6f))
                    if (KeyboardPrefs.secondarySymbolFollowsTitleColor) {
                        textPaint.color = theme.title
                        textPaint.alpha = if (pressed && flickSecondary) 50 else 102
                    } else {
                        textPaint.color = KeyboardPrefs.secondarySymbolColor
                        textPaint.alpha = if (pressed && flickSecondary) 140 else 255
                    }
                    drawFlickSecondary(canvas, secondary, face, cornerLeading = spec.secondaryLeading)
                    textPaint.color = if (primary) theme.primaryTitle else theme.title
                    textPaint.alpha = if (disabled) 90 else 255
                }
            }
        }
        if (spec.action == KeyAction.Shift && caps) {
            paint.style = Paint.Style.FILL
            paint.color = theme.title
            canvas.drawCircle(
                face.right - KeyboardTheme.dp(context, 7f),
                face.bottom - KeyboardTheme.dp(context, 7f),
                KeyboardTheme.dp(context, 2.2f),
                paint
            )
        }
    }

    /** 按字形墨迹盒把文字中心落到 (cx, cy)，不跟 ascent/descent 字行框 */
    private fun drawGlyphCentered(canvas: Canvas, text: String, cx: Float, cy: Float, paint: Paint) {
        paint.getTextBounds(text, 0, text.length, glyphBounds)
        val old = paint.textAlign
        paint.textAlign = Paint.Align.LEFT
        val inkCx = (glyphBounds.left + glyphBounds.right) / 2f
        val inkCy = (glyphBounds.top + glyphBounds.bottom) / 2f
        canvas.drawText(text, cx - inkCx, cy - inkCy, paint)
        paint.textAlign = old
    }

    /** 字母上划小符号：按墨迹贴顶；左半左上、右半右上 */
    private fun drawFlickSecondary(canvas: Canvas, text: String, face: RectF, cornerLeading: Boolean) {
        textPaint.getTextBounds(text, 0, text.length, glyphBounds)
        val pad = KeyboardTheme.dp(context, 3f)
        val old = textPaint.textAlign
        textPaint.textAlign = Paint.Align.LEFT
        val baselineY = face.top + pad - glyphBounds.top
        val baselineX = if (cornerLeading) {
            face.left + pad - glyphBounds.left
        } else {
            face.right - pad - glyphBounds.right
        }
        canvas.drawText(text, baselineX, baselineY, textPaint)
        textPaint.textAlign = old
    }

    // iOS PopupPreviewView：键上方红三角指向被按键
    private fun drawPopupTriangle(canvas: Canvas, face: RectF) {
        val size = KeyboardTheme.dp(context, 8f)
        val cx = face.centerX()
        val top = face.top - KeyboardTheme.dp(context, 2f)
        paint.style = Paint.Style.FILL
        paint.color = theme.accent
        path.reset()
        path.moveTo(cx, top)
        path.lineTo(cx - size, top - size * 1.2f)
        path.lineTo(cx + size, top - size * 1.2f)
        path.close()
        canvas.drawPath(path, paint)
    }

    private fun drawShiftIcon(canvas: Canvas, face: RectF, filled: Boolean) {
        val cx = face.centerX()
        val cy = face.centerY()
        val h = KeyboardTheme.dp(context, 14f)
        val w = KeyboardTheme.dp(context, 16f)
        path.reset()
        path.moveTo(cx, cy - h / 2)
        path.lineTo(cx + w / 2, cy)
        path.lineTo(cx + w / 4, cy)
        path.lineTo(cx + w / 4, cy + h / 2)
        path.lineTo(cx - w / 4, cy + h / 2)
        path.lineTo(cx - w / 4, cy)
        path.lineTo(cx - w / 2, cy)
        path.close()
        if (filled) {
            paint.style = Paint.Style.FILL
            paint.color = theme.title
            canvas.drawPath(path, paint)
        } else {
            iconPaint.color = theme.title
            iconPaint.strokeWidth = KeyboardTheme.dp(context, 1.6f)
            iconPaint.style = Paint.Style.STROKE
            canvas.drawPath(path, iconPaint)
        }
    }

    // design-files/icons/icons/backspace.svg；亮色黑 / 暗色白
    private val backspaceIcon: Drawable by lazy {
        AppCompatResources.getDrawable(context, R.drawable.ic_backspace)!!.mutate()
    }

    private fun drawDeleteIcon(canvas: Canvas, face: RectF) {
        // 源图 60×50，键面约 22×18
        val h = KeyboardTheme.dp(context, 18f)
        val w = h * 60f / 50f
        val left = (face.centerX() - w / 2f).toInt()
        val top = (face.centerY() - h / 2f).toInt()
        val color = theme.title
        val icon = backspaceIcon
        DrawableCompat.setTint(icon, color)
        icon.setBounds(left, top, left + w.toInt(), top + h.toInt())
        icon.draw(canvas)
    }

    // 拨号盘右下角收起键盘，对齐 iOS keyboard.chevron.compact.down
    private fun drawDismissIcon(canvas: Canvas, face: RectF) {
        val cx = face.centerX()
        val cy = face.centerY()
        val w = KeyboardTheme.dp(context, 8f)
        val h = KeyboardTheme.dp(context, 5f)
        iconPaint.color = theme.title
        iconPaint.strokeWidth = KeyboardTheme.dp(context, 1.8f)
        iconPaint.style = Paint.Style.STROKE
        path.reset()
        path.moveTo(cx - w, cy - h / 2f)
        path.lineTo(cx, cy + h / 2f)
        path.lineTo(cx + w, cy - h / 2f)
        canvas.drawPath(path, iconPaint)
    }

    private fun drawGlobeIcon(canvas: Canvas, face: RectF) {
        val cx = face.centerX()
        val cy = face.centerY()
        val r = KeyboardTheme.dp(context, 9f)
        iconPaint.color = theme.title
        iconPaint.strokeWidth = KeyboardTheme.dp(context, 1.5f)
        iconPaint.style = Paint.Style.STROKE
        canvas.drawCircle(cx, cy, r, iconPaint)
        canvas.drawOval(cx - r / 2.2f, cy - r, cx + r / 2.2f, cy + r, iconPaint)
        canvas.drawLine(cx - r, cy, cx + r, cy, iconPaint)
        canvas.drawLine(cx - r * 0.85f, cy - r / 2.5f, cx + r * 0.85f, cy - r / 2.5f, iconPaint)
        canvas.drawLine(cx - r * 0.85f, cy + r / 2.5f, cx + r * 0.85f, cy + r / 2.5f, iconPaint)
    }

    private enum class ToolMode { Normal, AddWord, Pick, Rank }

    private data class ToolSeg(val action: Int, val title: String?, val width: Float, val enabled: Boolean)

    // 造词/滑选时右侧换成确认，平时是菜单|展开|造词|排序
    private fun toolMode(): ToolMode = when {
        pickingHanzi -> ToolMode.Pick
        addWord -> ToolMode.AddWord
        rankVisible -> ToolMode.Rank
        else -> ToolMode.Normal
    }

    // 没有候选、也不在造词或滑选时，右侧留菜单入口
    private fun showLogo(): Boolean =
        candidates.isEmpty() && !addWord && !pickingHanzi && !rankVisible

    // action 见字段注释；-1 是分隔线。图标槽对齐 iOS 34pt，这里用 36dp 好点
    private fun toolSegments(): List<ToolSeg> {
        val div = dp(1f)
        val slot = dp(36f)
        return when (toolMode()) {
            ToolMode.Pick -> {
                // 选了字是确定；一个都没选是取消，点一下退出滑选
                val title = if (pickSelected.isEmpty()) "取消" else "确定"
                listOf(ToolSeg(5, title, wordActionWidth(), true))
            }
            ToolMode.AddWord -> listOf(
                ToolSeg(3, "取消", wordActionWidth(), true),
                ToolSeg(-1, null, div, true),
                ToolSeg(4, "确定", wordActionWidth(), addWordCode.isNotEmpty() && addWordText.isNotEmpty())
            )
            ToolMode.Rank -> listOf(
                ToolSeg(7, null, slot, true),
                ToolSeg(-1, null, div, true),
                ToolSeg(8, null, slot, true)
            )
            ToolMode.Normal -> {
                val list = mutableListOf<ToolSeg>()
                if (showLogo()) list.add(ToolSeg(6, null, slot, true))
                val hasTools = expandEnabled || expandVisible || rankAvailable || preedit.isNotEmpty() || recentAvailable
                if (showLogo() && hasTools && !english) list.add(ToolSeg(-1, null, div, true))
                if (!english) {
                    // 菜单 | 展开 | 造词 | 排序，排序放最右
                    list.add(ToolSeg(0, null, slot, expandEnabled || expandVisible))
                    list.add(ToolSeg(-1, null, div, true))
                    list.add(ToolSeg(2, null, slot, preedit.isNotEmpty() || recentAvailable))
                    if (rankAvailable) {
                        list.add(ToolSeg(-1, null, div, true))
                        list.add(ToolSeg(1, null, slot, true))
                    }
                }
                list
            }
        }
    }

    // 胶囊宽度按当前可见按钮计算，避免被左侧词条挤没
    private fun toolCapsuleWidth(): Float {
        val segs = toolSegments()
        if (segs.isEmpty()) return 0f
        var w = dp(4f)
        segs.forEach { w += it.width }
        return max(w, dp(44f))
    }

    private fun measureToolLabel(title: String): Float {
        textPaint.textSize = dp(13f)
        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        return textPaint.measureText(title) + dp(24f)
    }

    // 取消和确定同一宽度，选字时两个字来回换不会把左边挤动
    private fun wordActionWidth(): Float = max(measureToolLabel("取消"), measureToolLabel("确定"))

    private fun candidateAreaRight(): Float {
        val cap = toolCapsuleWidth()
        if (cap <= 0f) return width.toFloat()
        return width - cap - toolCapsuleMargin * 2
    }

    // 候选格子宽度跟词条（和备注）走，左右各留 10，再加 2 防止字形被切
    private fun chipWidth(text: String, comment: String, includeCode: Boolean = false): Float {
        textPaint.textSize = dp(20f)
        textPaint.typeface = medium
        var w = textPaint.measureText(text)
        if (includeCode && preedit.isNotEmpty()) {
            textPaint.typeface = Typeface.MONOSPACE
            w += textPaint.measureText(middleTruncate(preedit, dp(72f))) + dp(6f)
            textPaint.typeface = medium
        }
        if (KeyboardPrefs.showCommentInPanel && comment.isNotEmpty()) {
            textPaint.textSize = dp(11f)
            textPaint.typeface = Typeface.DEFAULT
            w += dp(4f) + textPaint.measureText(comment)
        }
        return kotlin.math.ceil(w) + dp(22f)
    }

    // 展开格：词多宽格子多宽，不再五等分
    private fun expandChipWidth(text: String, comment: String): Float {
        textPaint.textSize = dp(20f)
        textPaint.typeface = medium
        var w = textPaint.measureText(text)
        if (KeyboardPrefs.showCommentInPanel && comment.isNotEmpty()) {
            textPaint.textSize = dp(11f)
            textPaint.typeface = Typeface.DEFAULT
            w += dp(4f) + textPaint.measureText(comment)
        }
        return max(kotlin.math.ceil(w) + dp(24f), dp(48f))
    }

    private fun pickWidth(text: String): Float {
        textPaint.textSize = dp(20f)
        textPaint.typeface = medium
        return kotlin.math.ceil(textPaint.measureText(text)) + dp(13f)
    }

    private fun drawBar(canvas: Canvas) {
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        paint.color = theme.separator
        canvas.drawRect(0f, barH - 1f, width.toFloat(), barH, paint)
        candidateRects.clear()
        addWordCodeRect.setEmpty()
        addWordTextRect.setEmpty()
        loneCodeRect.setEmpty()
        firstCodeRect.setEmpty()
        pickIndexForRect.clear()

        val areaRight = candidateAreaRight()
        if (english && !addWord && !pickingHanzi) {
            drawEnglishHint(canvas, areaRight)
            drawTools(canvas)
            return
        }
        var contentLeft = dp(6f)
        if (addWord) contentLeft = drawAddWordStatus(canvas, contentLeft, areaRight)
        if (pickingHanzi) drawPickBar(canvas, contentLeft, areaRight)
        else drawCandidateChips(canvas, contentLeft, areaRight)
        drawTools(canvas)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.typeface = Typeface.DEFAULT
        paint.style = Paint.Style.FILL
    }

    private fun drawEnglishHint(canvas: Canvas, areaRight: Float) {
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.typeface = medium
        textPaint.textSize = dp(20f)
        textPaint.color = theme.title
        textPaint.alpha = 82
        val cy = barH / 2f + barContentDy - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText("English", dp(16f), cy, textPaint)
        textPaint.alpha = 255
    }

    // 左侧编码→词条，宽度封顶，给右侧取消/保存留位
    private fun drawAddWordStatus(canvas: Canvas, startX: Float, areaRight: Float): Float {
        val cap = min(dp(148f), (areaRight - startX).coerceAtLeast(dp(48f)))
        val code = if (addWordCode.isEmpty()) "?" else addWordCode
        val word = displayTruncatedWord(addWordText)
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = dp(20f)
        textPaint.typeface = medium
        val codeW = textPaint.measureText(code)
        textPaint.textSize = dp(16f)
        textPaint.typeface = Typeface.DEFAULT
        val arrowW = textPaint.measureText("→")
        textPaint.textSize = dp(18f)
        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        val wordW = textPaint.measureText(word)
        val gap = dp(4f)
        var wordDrawW = wordW
        var total = codeW + gap + arrowW + gap + wordW
        if (total > cap) {
            wordDrawW = (cap - codeW - arrowW - gap * 2).coerceAtLeast(dp(24f))
            total = cap
        }
        val yBase = barH / 2f + barContentDy
        var x = startX
        val save = canvas.save()
        canvas.clipRect(startX, 0f, startX + total, barH)

        textPaint.textSize = dp(20f)
        textPaint.typeface = medium
        textPaint.color = theme.title
        textPaint.alpha = if (editingCode) 255 else 115
        val codeCy = yBase - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(code, x, codeCy, textPaint)
        addWordCodeRect.set(x, 0f, x + codeW, barH)
        if (editingCode) drawUnderline(canvas, x, x + codeW, codeCy)
        x += codeW + gap

        textPaint.textSize = dp(16f)
        textPaint.typeface = Typeface.DEFAULT
        textPaint.alpha = 180
        val arrowCy = yBase - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText("→", x, arrowCy, textPaint)
        x += arrowW + gap

        textPaint.textSize = dp(18f)
        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textPaint.color = theme.title
        textPaint.alpha = if (editingCode) 115 else 255
        val wordCy = yBase - (textPaint.descent() + textPaint.ascent()) / 2f
        val wordRight = x + wordDrawW
        canvas.drawText(word, x, wordCy, textPaint)
        addWordTextRect.set(x, 0f, wordRight, barH)
        if (!editingCode) drawUnderline(canvas, x, min(x + wordW, wordRight), wordCy)
        textPaint.alpha = 255
        canvas.restoreToCount(save)
        return startX + total + dp(6f)
    }

    private fun drawUnderline(canvas: Canvas, left: Float, right: Float, baseline: Float) {
        paint.style = Paint.Style.FILL
        paint.color = theme.title
        paint.alpha = 200
        val y = baseline + dp(2f)
        canvas.drawRect(left, y, right, y + dp(1f), paint)
        paint.alpha = 255
    }

    // 手机上超过 4 个字折成首尾，避免词条把确认按钮顶没
    private fun displayTruncatedWord(text: String): String {
        if (text.isEmpty()) return "…"
        val cps = text.codePoints().toArray()
        if (cps.size <= 4) return text
        return String(cps, 0, 2) + "..." + String(cps, cps.size - 2, 2)
    }

    // 编码比词条宽时折成首...尾
    private fun middleTruncate(text: String, maxW: Float): String {
        if (text.isEmpty() || textPaint.measureText(text) <= maxW) return text
        val ell = "..."
        val ellW = textPaint.measureText(ell)
        if (maxW <= ellW + 2f) return ell
        val cps = text.codePoints().toArray()
        var best = ell
        var low = 2
        var high = cps.size
        while (low <= high) {
            val keep = (low + high) / 2
            val head = keep / 2
            val tail = keep - head
            if (head < 1 || tail < 1 || head + tail >= cps.size) {
                high = keep - 1
                continue
            }
            val candidate = String(cps, 0, head) + ell + String(cps, cps.size - tail, tail)
            if (textPaint.measureText(candidate) <= maxW) {
                best = candidate
                low = keep + 1
            } else {
                high = keep - 1
            }
        }
        return best
    }

    private fun drawCandidateChips(canvas: Canvas, left: Float, right: Float) {
        val avail = (right - left).coerceAtLeast(0f)
        val spacing = dp(4f)
        if (candidates.isEmpty()) {
            visibleCount = 0
            expandEnabled = false
            maxCandidateScroll = 0f
            if (preedit.isNotEmpty() && !addWord) drawLoneCode(canvas, left, right)
            return
        }
        val leading = KeyboardPrefs.candidateCodeStyle == CandidateCodeStyle.Leading
        val widths = FloatArray(candidates.size) { i ->
            chipWidth(candidates[i], comments.getOrNull(i).orEmpty(), includeCode = leading && i == 0)
        }
        var content = 0f
        var fittingUsed = 0f
        var fitting = 0
        widths.forEachIndexed { i, w ->
            val extra = if (i == 0) w else spacing + w
            content += extra
            if (fitting == i && fittingUsed + extra <= avail + 0.5f) {
                fittingUsed += extra
                fitting++
            }
        }
        visibleCount = fitting
        expandEnabled = fitting < candidates.size
        val canScroll = !expandVisible && content > avail + 0.5f
        maxCandidateScroll = if (canScroll) max(0f, content - avail) else 0f
        candidateScrollX = candidateScrollX.coerceIn(0f, maxCandidateScroll)

        val save = canvas.save()
        canvas.clipRect(left, 0f, right, barH)
        var x = left - if (canScroll) candidateScrollX else 0f
        val drawCount = if (expandVisible) fitting else candidates.size
        for (i in 0 until drawCount) {
            val w = widths[i]
            val rect = RectF(x, 0f, x + w, barH)
            candidateRects.add(rect)
            drawChip(canvas, rect, candidates[i], comments.getOrNull(i).orEmpty(), showCode = i == 0)
            x += w + spacing
        }
        canvas.restoreToCount(save)
    }

    private fun drawChip(canvas: Canvas, rect: RectF, text: String, comment: String, showCode: Boolean) {
        val save = canvas.save()
        canvas.clipRect(rect)
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.typeface = medium
        textPaint.textSize = dp(20f)
        textPaint.color = theme.title
        textPaint.alpha = 255
        var textX = rect.left + dp(10f)
        val cy = barH / 2f + barContentDy - (textPaint.descent() + textPaint.ascent()) / 2f
        val leadingCode = showCode && preedit.isNotEmpty() && KeyboardPrefs.candidateCodeStyle == CandidateCodeStyle.Leading
        if (leadingCode) {
            textPaint.typeface = Typeface.MONOSPACE
            textPaint.color = theme.hint
            val code = middleTruncate(preedit, dp(72f))
            canvas.drawText(code, textX, cy, textPaint)
            val codeW = textPaint.measureText(code)
            firstCodeRect.set(textX - dp(2f), 0f, textX + codeW + dp(4f), barH)
            textX += codeW + dp(6f)
            textPaint.typeface = medium
            textPaint.color = theme.title
        }
        val wordW = textPaint.measureText(text)
        canvas.drawText(text, textX, cy, textPaint)
        var cursor = textX + wordW
        if (KeyboardPrefs.showCommentInPanel && comment.isNotEmpty()) {
            textPaint.textSize = dp(11f)
            textPaint.typeface = Typeface.DEFAULT
            textPaint.color = theme.hint
            val ccy = barH / 2f + barContentDy - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(comment, cursor + dp(4f), ccy, textPaint)
        }
        if (showCode && preedit.isNotEmpty() && !leadingCode) {
            textPaint.textSize = dp(20f)
            textPaint.typeface = medium
            val wordTop = cy + textPaint.ascent()
            textPaint.textSize = dp(8f)
            textPaint.typeface = Typeface.MONOSPACE
            textPaint.color = theme.title
            textPaint.alpha = 255
            val code = middleTruncate(preedit, max(dp(12f), wordW))
            val codeW = textPaint.measureText(code)
            // 相对首个词条绝对定位：贴在词条上方，空隙比贴住时多一点
            val codeBase = wordTop - textPaint.descent() - dp(3f)
            canvas.drawText(code, textX, codeBase, textPaint)
            val codeTop = codeBase + textPaint.ascent()
            firstCodeRect.set(textX - dp(2f), codeTop - dp(2f), textX + codeW + dp(4f), wordTop)
            textPaint.alpha = 255
        }
        canvas.restoreToCount(save)
    }

    private fun drawLoneCode(canvas: Canvas, left: Float, right: Float) {
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.typeface = medium
        textPaint.textSize = dp(20f)
        textPaint.color = theme.title
        textPaint.alpha = 255
        val maxW = max(dp(24f), right - left - dp(8f))
        val display = middleTruncate(preedit, maxW - dp(8f))
        val w = min(textPaint.measureText(display) + dp(16f), maxW)
        val cy = barH / 2f + barContentDy - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(display, left + dp(4f), cy, textPaint)
        loneCodeRect.set(left, 0f, left + w, barH)
        candidateRects.add(loneCodeRect)
    }

    // 滑选按每个字自己的宽度排，右侧是确定或取消
    private fun drawPickBar(canvas: Canvas, left: Float, right: Float) {
        val avail = (right - left).coerceAtLeast(dp(28f))
        var used = 0f
        var start = pickChars.size
        for (i in pickChars.indices.reversed()) {
            val w = pickWidth(pickChars[i])
            if (start != pickChars.size && used + w > avail) break
            used += w
            start = i
        }
        val save = canvas.save()
        canvas.clipRect(left, 0f, right, barH)
        var x = left
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = dp(20f)
        textPaint.typeface = medium
        for (i in start until pickChars.size) {
            val w = pickWidth(pickChars[i])
            val rect = RectF(x, 0f, x + w, barH)
            candidateRects.add(rect)
            pickIndexForRect.add(i)
            // 底色中心跟字形中心对齐，不跟整条候选栏的上下边
            val centerY = barH / 2f + barContentDy
            val fillH = dp(32f)
            val fill = RectF(
                rect.left + dp(2f),
                centerY - fillH / 2f,
                rect.right - dp(2f),
                centerY + fillH / 2f
            )
            paint.style = Paint.Style.FILL
            val selected = i in pickSelected
            paint.color = if (selected) KeyboardTheme.accentRed else theme.keyFill
            canvas.drawRoundRect(fill, dp(8f), dp(8f), paint)
            textPaint.color = if (selected) android.graphics.Color.WHITE else theme.title
            val cy = centerY - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(pickChars[i], rect.centerX(), cy, textPaint)
            x += w
        }
        canvas.restoreToCount(save)
    }

    private fun drawTools(canvas: Canvas) {
        toolHitRects.clear()
        if (toolSegments().isEmpty()) {
            toolCapsuleRect.setEmpty()
            return
        }
        val segs = toolSegments()
        val capW = toolCapsuleWidth()
        val capH = toolCapsuleH
        val left = width - toolCapsuleMargin - capW
        val top = (barH - capH) / 2f + barContentDy
        toolCapsuleRect.set(left, top, left + capW, top + capH)
        val radius = capH / 2f
        paint.style = Paint.Style.FILL
        // 胶囊底跟字母键面同色
        paint.color = theme.keyFill
        paint.alpha = 255
        canvas.drawRoundRect(toolCapsuleRect, radius, radius, paint)

        var x = left + dp(2f)
        segs.forEach { seg ->
            val rect = RectF(x, top, x + seg.width, top + capH)
            if (seg.action < 0) {
                paint.color = theme.title
                paint.alpha = 46
                val mid = rect.centerX()
                canvas.drawRect(mid, top + dp(7f), mid + 1f, top + capH - dp(7f), paint)
                paint.alpha = 255
            } else {
                toolHitRects.add(rect to seg.action)
                // 按下只铺一层淡底，图标和文字保持原色
                if (toolPressed && seg.action == toolDownAction) {
                    val hi = RectF(
                        rect.left + dp(2f),
                        rect.top + dp(3f),
                        rect.right - dp(2f),
                        rect.bottom - dp(3f)
                    )
                    paint.color = theme.title
                    paint.alpha = 41
                    canvas.drawRoundRect(hi, dp(12f), dp(12f), paint)
                    paint.alpha = 255
                }
                if (seg.title != null) drawToolLabel(canvas, seg.title, rect, seg.enabled)
                else toolIcon(seg.action)?.let { drawToolIcon(canvas, it, rect, seg.enabled, seg.action == 6) }
            }
            x += seg.width
        }
    }

    private fun drawToolLabel(canvas: Canvas, title: String, rect: RectF, enabled: Boolean) {
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = dp(13f)
        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textPaint.color = theme.title
        textPaint.alpha = if (enabled) 255 else 100
        val ty = rect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(title, rect.centerX(), ty, textPaint)
        textPaint.alpha = 255
        textPaint.typeface = Typeface.DEFAULT
    }

    // iOS 工具栏剪影，按键面文字色染色
    private val toolLogo = toolDrawable(R.drawable.ic_tool_logo)
    private val toolExpand = toolDrawable(R.drawable.ic_tool_expand)
    private val toolCollapse = toolDrawable(R.drawable.ic_tool_collapse)
    private val toolNewWord = toolDrawable(R.drawable.ic_tool_new_word)
    private val toolSort = toolDrawable(R.drawable.ic_tool_sort)
    private val toolConfirm = toolDrawable(R.drawable.ic_tool_confirm)
    private val toolClose = toolDrawable(R.drawable.ic_tool_close)

    private fun toolDrawable(res: Int): Drawable =
        DrawableCompat.wrap(AppCompatResources.getDrawable(context, res)!!.mutate()).also {
            DrawableCompat.setTintMode(it, PorterDuff.Mode.SRC_IN)
        }

    // 展开用展开图，展开后换成收起图，不再旋转
    private fun toolIcon(action: Int): Drawable? = when (action) {
        0 -> if (expandVisible) toolCollapse else toolExpand
        1 -> toolSort
        2 -> toolNewWord
        3, 8 -> toolClose
        4, 7 -> toolConfirm
        6 -> toolLogo
        else -> null
    }

    private fun drawToolIcon(canvas: Canvas, icon: Drawable, rect: RectF, enabled: Boolean, logo: Boolean) {
        // 叶子铺满画布，缩到 18dp，和旁边 20dp 墨迹对齐
        val size = if (logo) dp(18f) else dp(20f)
        val left = (rect.centerX() - size / 2f).toInt()
        val top = (rect.centerY() - size / 2f).toInt()
        val color = theme.title
        val tint = Color.argb(if (enabled) 255 else 100, Color.red(color), Color.green(color), Color.blue(color))
        DrawableCompat.setTint(icon, tint)
        icon.setBounds(left, top, left + size.toInt(), top + size.toInt())
        icon.draw(canvas)
    }

    private fun drawSameCode(canvas: Canvas) {
        val top = barH
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        paint.color = theme.panelFill
        canvas.drawRect(0f, top, width.toFloat(), top + sameH, paint)
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = dp(12f)
        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textPaint.color = theme.title
        textPaint.alpha = 140
        canvas.drawText("同码", dp(10f), top + dp(16f), textPaint)
        textPaint.alpha = 255
        if (sameCode.isEmpty()) {
            textPaint.textSize = dp(15f)
            textPaint.typeface = Typeface.DEFAULT
            textPaint.color = theme.hint
            canvas.drawText("暂无同码词条", dp(46f), top + dp(17f), textPaint)
            maxSameScroll = 0f
            sameRects.clear()
            return
        }
        val contentTop = dp(22f)
        val pad = dp(8f)
        val gapX = dp(6f)
        val gapY = dp(4f)
        val rowH = dp(28f)
        var x = pad
        var y = contentTop
        sameRects.clear()
        sameHits.clear()
        textPaint.textSize = dp(16f)
        textPaint.typeface = medium
        val weights = if (sameWeights.size == sameCode.size) sameWeights else List(sameCode.size) { 0 }
        val placed = CandidateRankWeight.inserted(sameInsert, weights, KeyboardPrefs.candidateRankStep)
        val actual = CandidateRankWeight.index(placed, weights).coerceIn(0, sameCode.size)
        val slots = ArrayList<Pair<String, Int>>()
        val limit = min(sameCode.size, 24)
        val fresh = if (addWordText.isEmpty()) "新词" else addWordText
        if (actual >= limit) {
            for (i in 0 until limit) slots.add(sameCode[i] to i)
            slots.add(fresh to -1)
        } else {
            for (i in 0..limit) {
                if (i == actual) slots.add(fresh to -1)
                if (i < limit) slots.add(sameCode[i] to i)
            }
        }
        if (actual < sameCode.size) slots.add("末" to -2)
        slots.forEach { (word, hit) ->
            val natural = kotlin.math.ceil(textPaint.measureText(word)) + dp(16f)
            val chipW = natural.coerceIn(dp(36f), (width - pad * 2).coerceAtLeast(dp(36f)))
            if (x > pad && x + chipW > width - pad) {
                x = pad
                y += rowH + gapY
            }
            sameRects.add(RectF(x, y, x + chipW, y + rowH))
            sameHits.add(hit)
            x += chipW + gapX
        }
        val contentBottom = (sameRects.lastOrNull()?.bottom ?: contentTop) + dp(6f)
        val viewBottom = sameH
        maxSameScroll = max(0f, contentBottom - viewBottom)
        sameScrollY = sameScrollY.coerceIn(0f, maxSameScroll)

        val save = canvas.save()
        // 描边有一半在格子外，裁剪多留一圈，避免第一行红边和虚框被切掉
        val bleed = dp(2f)
        canvas.clipRect(-bleed, top + contentTop - bleed, width + bleed, top + sameH)
        canvas.translate(0f, top - sameScrollY)
        sameRects.forEachIndexed { i, r ->
            val hit = sameHits.getOrNull(i) ?: return@forEachIndexed
            val word = slots.getOrNull(i)?.first ?: return@forEachIndexed
            val freshSlot = hit == -1
            if (freshSlot && sameDrag) {
                // 新词被拖走后，原位留红色虚线框
                paint.style = Paint.Style.FILL
                paint.color = KeyboardTheme.accentRed
                paint.alpha = 36
                canvas.drawRoundRect(r, dp(6f), dp(6f), paint)
                drawChipStroke(canvas, r, dashed = true)
                return@forEachIndexed
            }
            paint.style = Paint.Style.FILL
            paint.alpha = 255
            paint.color = if (freshSlot) theme.accent else theme.keyFill
            canvas.drawRoundRect(r, dp(6f), dp(6f), paint)
            if (freshSlot) drawChipStroke(canvas, r, dashed = false)
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.color = if (freshSlot) KeyboardTheme.contrastingTitle(theme.accent) else theme.title
            textPaint.textSize = dp(16f)
            textPaint.typeface = medium
            val ty = r.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
            val clip = canvas.save()
            canvas.clipRect(r)
            canvas.drawText(word, r.left + dp(8f), ty, textPaint)
            canvas.restoreToCount(clip)
        }
        canvas.restoreToCount(save)
        if (sameDrag) drawDraggedNewWord(canvas)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.typeface = Typeface.DEFAULT
    }

    // 描边画在格子内侧，避免贴着裁剪边时上沿被切掉
    private fun drawChipStroke(canvas: Canvas, rect: RectF, dashed: Boolean) {
        val stroke = dp(1.5f)
        val inset = stroke / 2f
        val box = RectF(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset)
        paint.style = Paint.Style.STROKE
        paint.color = KeyboardTheme.accentRed
        paint.alpha = 255
        paint.strokeWidth = stroke
        paint.pathEffect = if (dashed) DashPathEffect(floatArrayOf(dp(3f), dp(2f)), 0f) else null
        canvas.drawRoundRect(box, dp(5f), dp(5f), paint)
        paint.pathEffect = null
        paint.style = Paint.Style.FILL
    }

    // 拖动中的新词跟着手指，并抬高 1.3 个词条，避免被手指挡住
    private fun drawDraggedNewWord(canvas: Canvas) {
        val word = if (addWordText.isEmpty()) "新词" else addWordText
        val w = if (sameDragW > 0f) sameDragW else dp(48f)
        val h = if (sameDragH > 0f) sameDragH else dp(28f)
        val lift = h * 1.3f
        val left = sameDragX - w / 2f
        val top = sameDragY - lift - h / 2f
        val rect = RectF(left, top, left + w, top + h)
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        paint.color = theme.accent
        canvas.drawRoundRect(rect, dp(6f), dp(6f), paint)
        drawChipStroke(canvas, rect, dashed = false)
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = dp(16f)
        textPaint.typeface = medium
        textPaint.color = KeyboardTheme.contrastingTitle(theme.accent)
        textPaint.alpha = 255
        val ty = rect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(word, rect.left + dp(8f), ty, textPaint)
    }

    // 展开层：左对齐按词宽换行，装不下就滚动
    private fun drawExpand(canvas: Canvas) {
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        paint.color = theme.panelFill
        canvas.drawRect(0f, barH, width.toFloat(), keysBottom, paint)
        expandRects.clear()
        val skip = visibleCount.coerceIn(0, candidates.size)
        val rest = candidates.drop(skip)
        if (rest.isEmpty()) {
            maxExpandScrollX = 0f
            maxExpandScrollY = 0f
            return
        }
        val pad = dp(8f)
        val rowH = dp(44f)
        var x = pad
        var y = dp(4f)
        var contentRight = width.toFloat()
        var contentBottom = y
        val panelW = width.toFloat()
        rest.forEachIndexed { i, text ->
            val comment = comments.getOrNull(skip + i).orEmpty()
            val w = expandChipWidth(text, comment)
            if (x > pad && x + w > panelW - pad) {
                x = pad
                y += rowH
            }
            val rect = RectF(x, y, x + w, y + rowH)
            expandRects.add(rect to (skip + i))
            contentRight = max(contentRight, rect.right + pad)
            contentBottom = rect.bottom + dp(8f)
            x += w
        }
        val viewH = (keysBottom - barH).coerceAtLeast(1f)
        maxExpandScrollX = max(0f, contentRight - panelW)
        maxExpandScrollY = max(0f, contentBottom - viewH)
        expandScrollX = expandScrollX.coerceIn(0f, maxExpandScrollX)
        expandScrollY = expandScrollY.coerceIn(0f, maxExpandScrollY)

        val save = canvas.save()
        canvas.clipRect(0f, barH, panelW, keysBottom)
        canvas.translate(-expandScrollX, barH - expandScrollY)
        expandRects.forEach { (rect, index) ->
            val text = candidates.getOrNull(index).orEmpty()
            val comment = comments.getOrNull(index).orEmpty()
            val clip = canvas.save()
            canvas.clipRect(rect)
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.typeface = medium
            textPaint.textSize = dp(20f)
            textPaint.color = theme.title
            textPaint.alpha = 255
            val textX = rect.left + dp(12f)
            val cy = rect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(text, textX, cy, textPaint)
            if (KeyboardPrefs.showCommentInPanel && comment.isNotEmpty()) {
                val wordW = textPaint.measureText(text)
                textPaint.textSize = dp(11f)
                textPaint.typeface = Typeface.DEFAULT
                textPaint.color = theme.hint
                val ccy = rect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(comment, textX + wordW + dp(4f), ccy, textPaint)
            }
            canvas.restoreToCount(clip)
            paint.color = theme.separator
            paint.alpha = 255
            canvas.drawRect(rect.right - 1f, rect.top + dp(8f), rect.right, rect.bottom - dp(8f), paint)
            canvas.drawRect(rect.left + dp(8f), rect.bottom - 1f, rect.right - dp(8f), rect.bottom, paint)
        }
        canvas.restoreToCount(save)
        drawScrollThumb(canvas, barH, keysBottom, expandScrollY, maxExpandScrollY)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.typeface = Typeface.DEFAULT
    }

    // 内容超出时在右侧画一条滚动条，提示可以滑
    private fun drawScrollThumb(canvas: Canvas, top: Float, bottom: Float, scroll: Float, maxScroll: Float) {
        if (maxScroll <= 1f) return
        val trackTop = top + dp(6f)
        val trackBottom = bottom - dp(6f)
        val trackH = (trackBottom - trackTop).coerceAtLeast(dp(20f))
        val thumbH = max(dp(18f), trackH * trackH / (trackH + maxScroll))
        val travel = (trackH - thumbH).coerceAtLeast(0f)
        val thumbTop = trackTop + travel * (scroll / maxScroll)
        paint.style = Paint.Style.FILL
        paint.color = theme.title
        paint.alpha = 70
        val r = dp(1.5f)
        canvas.drawRoundRect(
            width - dp(4f), thumbTop, width - dp(1.5f), thumbTop + thumbH,
            r, r, paint
        )
        paint.alpha = 255
    }

    // 有备注时行高一点，和 iOS 自动行高接近
    private fun rankRowHeight(row: RankRow): Float =
        if (row.comment.isEmpty()) dp(44f) else dp(62f)

    private fun drawRank(canvas: Canvas) {
        paint.style = Paint.Style.FILL
        paint.color = theme.panelFill
        paint.alpha = 255
        canvas.drawRect(0f, barH, width.toFloat(), keysBottom, paint)
        rankStepRects.clear()
        rankRowRects.clear()
        rankDoneRect.setEmpty()

        val headerTop = barH + dp(8f)
        val stepH = dp(28f)
        // 幅度做成一段分段控件，选中格用键面色，不跟白色箭头色
        val segW = dp(88f)
        val segLeft = width - dp(12f) - segW
        val track = RectF(segLeft, headerTop, segLeft + segW, headerTop + stepH)
        paint.color = theme.specialFill
        canvas.drawRoundRect(track, dp(8f), dp(8f), paint)
        val step = KeyboardPrefs.candidateRankStep
        listOf(5, 10).forEachIndexed { i, v ->
            val cell = RectF(
                segLeft + i * segW / 2f,
                headerTop,
                segLeft + (i + 1) * segW / 2f,
                headerTop + stepH
            )
            rankStepRects.add(cell to v)
            if (step == v) {
                val inset = dp(2f)
                paint.color = theme.keyFill
                canvas.drawRoundRect(
                    RectF(cell.left + inset, cell.top + inset, cell.right - inset, cell.bottom - inset),
                    dp(6f), dp(6f), paint
                )
            }
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = dp(14f)
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textPaint.color = theme.title
            textPaint.alpha = 255
            val ty = cell.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(v.toString(), cell.centerX(), ty, textPaint)
        }

        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = dp(15f)
        textPaint.typeface = Typeface.MONOSPACE
        textPaint.color = theme.title
        val codeBase = headerTop + stepH / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        val codeMax = segLeft - dp(20f)
        canvas.drawText(ellipsizeEnd(rankCode.ifEmpty { "—" }, codeMax), dp(12f), codeBase, textPaint)
        textPaint.typeface = Typeface.DEFAULT

        val statusBlock = if (rankStatus.isEmpty()) 0f else dp(40f)
        val listTop = headerTop + stepH + dp(8f)
        rankListTop = listTop
        rankViewportBottom = keysBottom - statusBlock
        var contentBottom = listTop
        rankRows.forEach { row ->
            val h = rankRowHeight(row)
            rankRowRects.add(RectF(0f, contentBottom, width.toFloat(), contentBottom + h))
            contentBottom += h
        }
        maxRankScroll = max(0f, contentBottom - rankViewportBottom)
        rankScrollY = rankScrollY.coerceIn(0f, maxRankScroll)

        val listSave = canvas.save()
        canvas.clipRect(0f, listTop, width.toFloat(), rankViewportBottom)
        canvas.translate(0f, -rankScrollY)
        rankRows.forEachIndexed { i, row ->
            val rect = rankRowRects[i]
            if (rankDragTarget == i && rankDragFrom >= 0 && rankDragFrom != i) {
                paint.style = Paint.Style.FILL
                paint.color = theme.accent
                paint.alpha = 40
                canvas.drawRect(rect, paint)
                paint.alpha = 255
            }
            drawRankRow(canvas, row, rect, rankDragFrom == i)
            if (i < rankRows.lastIndex) {
                paint.color = theme.separator
                paint.alpha = 255
                canvas.drawRect(dp(16f), rect.bottom - 1f, width - dp(16f), rect.bottom, paint)
            }
        }
        canvas.restoreToCount(listSave)
        drawScrollThumb(canvas, listTop, rankViewportBottom, rankScrollY, maxRankScroll)

        if (rankDragFrom in rankRows.indices) {
            val row = rankRows[rankDragFrom]
            val h = rankRowHeight(row)
            val y = (rankDragFingerY - rankDragOffsetY).coerceIn(listTop, rankViewportBottom - h)
            val floatR = RectF(dp(6f), y, width - dp(6f), y + h)
            paint.style = Paint.Style.FILL
            paint.color = theme.panelFill
            paint.alpha = 255
            canvas.drawRoundRect(floatR, dp(6f), dp(6f), paint)
            paint.style = Paint.Style.STROKE
            paint.color = theme.accent
            paint.alpha = 115
            paint.strokeWidth = dp(1f)
            canvas.drawRoundRect(floatR, dp(6f), dp(6f), paint)
            paint.style = Paint.Style.FILL
            paint.alpha = 255
            drawRankRow(canvas, row, RectF(0f, y, width.toFloat(), y + h), dragging = false)
        }
        drawRankStatus(canvas)
    }

    // 左词条（备注在下），右权重，最右是拖动把手
    private fun drawRankRow(canvas: Canvas, row: RankRow, rect: RectF, dragging: Boolean) {
        val alpha = when {
            dragging -> 64
            !row.adjustable -> 90
            else -> 255
        }
        val grip = dp(18f)
        val gripRight = rect.right - dp(16f)
        val gripLeft = gripRight - grip
        paint.style = Paint.Style.FILL
        paint.color = theme.title
        paint.alpha = (alpha * 0.7f).toInt()
        val lineW = dp(14f)
        val gap = dp(4f)
        var ly = rect.centerY() - gap
        repeat(3) {
            canvas.drawRoundRect(gripRight - lineW, ly - dp(0.7f), gripRight, ly + dp(0.7f), dp(0.7f), dp(0.7f), paint)
            ly += gap
        }

        textPaint.textAlign = Paint.Align.RIGHT
        textPaint.textSize = dp(14f)
        textPaint.typeface = Typeface.create(Typeface.MONOSPACE, if (row.edited) Typeface.BOLD else Typeface.NORMAL)
        textPaint.color = theme.title
        textPaint.alpha = (alpha * 0.7f).toInt()
        val weightX = gripLeft - dp(10f)
        val weightBase = rect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(row.weightText, weightX, weightBase, textPaint)

        val textRight = weightX - dp(8f)
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.color = theme.title
        textPaint.alpha = alpha
        textPaint.textSize = dp(17f)
        textPaint.typeface = medium
        val wordMax = (textRight - dp(16f)).coerceAtLeast(dp(24f))
        val word = ellipsizeEnd(row.text, wordMax)
        val wordBase = if (row.comment.isEmpty()) {
            rect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
        } else {
            rect.top + dp(10f) - textPaint.ascent()
        }
        canvas.drawText(word, dp(16f), wordBase, textPaint)
        if (row.comment.isNotEmpty()) {
            textPaint.textSize = dp(12f)
            textPaint.typeface = Typeface.DEFAULT
            textPaint.alpha = (alpha * 0.55f).toInt()
            canvas.drawText(ellipsizeEnd(row.comment, wordMax), dp(16f), wordBase + dp(16f), textPaint)
        }
        textPaint.alpha = 255
        textPaint.typeface = Typeface.DEFAULT
        paint.alpha = 255
    }

    private fun ellipsizeEnd(text: String, maxW: Float): String {
        if (textPaint.measureText(text) <= maxW) return text
        val ellipsis = "…"
        var end = text.length
        while (end > 0 && textPaint.measureText(text.substring(0, end) + ellipsis) > maxW) end--
        return if (end <= 0) ellipsis else text.substring(0, end) + ellipsis
    }

    private fun drawRankStatus(canvas: Canvas) {
        if (rankStatus.isEmpty()) return
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = dp(12f)
        textPaint.typeface = Typeface.DEFAULT
        textPaint.color = when (rankStatusTone) {
            RankStatusTone.Warning -> android.graphics.Color.parseColor("#FF9500")
            RankStatusTone.Error -> android.graphics.Color.parseColor("#FF3B30")
            RankStatusTone.Neutral -> theme.title
        }
        textPaint.alpha = if (rankStatusTone == RankStatusTone.Neutral) 140 else 255
        val maxW = width - dp(24f)
        val lines = ArrayList<String>(2)
        var rest = rankStatus
        repeat(2) {
            if (rest.isEmpty() || lines.size == 2) return@repeat
            val count = textPaint.breakText(rest, true, maxW, null).coerceAtLeast(1)
            val last = lines.size == 1 && count < rest.length
            val piece = if (last) ellipsizeEnd(rest, maxW) else rest.substring(0, count)
            lines.add(piece)
            rest = if (last) "" else rest.substring(count)
        }
        var base = keysBottom - dp(8f) - (lines.size - 1) * dp(16f)
        lines.forEach {
            canvas.drawText(it, dp(12f), base, textPaint)
            base += dp(16f)
        }
        textPaint.alpha = 255
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        var y = event.y
        if (topPrefixH > 0f && y < topPrefixH) {
            handlePrefixTouch(event, x, y)
            return true
        }
        y -= topPrefixH
        if (menuVisible && y >= barH) {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                val hit = menuRects.firstOrNull { it.first.contains(x, y) }
                if (hit != null) listener?.onOpenSection(hit.second)
                else {
                    menuVisible = false
                    invalidate()
                }
            }
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                if (y < barH) {
                    beginBarTouch(x, y)
                    return true
                }
                if (rankVisible) {
                    handleRankDown(x, y)
                    return true
                }
                if (expandVisible) {
                    beginExpandTouch(x, y)
                    return true
                }
                if (sameH > 0f && y < barH + sameH) {
                    beginSameTouch(x, y)
                    return true
                }
                val idx = keys.indexOfFirst { it.cell.contains(x, y) }
                pressedIndex = idx
                keyDownY = y
                flickSecondary = false
                numpadHoldFired = false
                if (idx >= 0) {
                    val spec = keys[idx].spec
                    listener?.onTouchKey(KeyClickSound.of(spec.action))
                    altHoldFired = false
                    altConsumedPress = consumeAltIfNeeded(spec)
                    if (!altConsumedPress) {
                        if (spec.action == KeyAction.Character && spec.secondary == null) fire(spec)
                        if (spec.action == KeyAction.SelectCandidate) fire(spec)
                    }
                    if (spec.action == KeyAction.Delete) {
                        fire(spec)
                        armDelete()
                    }
                    if (spec.action == KeyAction.Alt) {
                        holdRunnable = Runnable {
                            altHoldFired = true
                            lockAlt()
                        }.also { handler.postDelayed(it, 400) }
                    }
                    // 长按 123 进拨号盘，和 iOS 一样 400ms
                    if (spec.action == KeyAction.SwitchNumbers) {
                        holdRunnable = Runnable { openNumpadFromHold() }.also { handler.postDelayed(it, 400) }
                    }
                    if (spec.action == KeyAction.Space) {
                        lastSpaceX = x
                        spaceCursor = false
                        holdRunnable = Runnable {
                            spaceCursor = true
                        }.also { handler.postDelayed(it, 350) }
                    }
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (toolDownAction >= 0) {
                    updateToolPress(x, y)
                    return true
                }
                if (barTracking) {
                    handleBarMove(x)
                    return true
                }
                if (expandTracking) {
                    handleExpandMove(x, y)
                    return true
                }
                if (sameTracking) {
                    handleSameMove(x, y)
                    return true
                }
                if (rankTracking) {
                    handleRankMove(y)
                    return true
                }
                if (spaceCursor && pressedIndex >= 0 && keys.getOrNull(pressedIndex)?.spec?.action == KeyAction.Space) {
                    val dx = x - lastSpaceX
                    val step = dp(10f)
                    if (kotlin.math.abs(dx) >= step) {
                        listener?.onMoveCursor(if (dx > 0) 1 else -1)
                        lastSpaceX = x
                    }
                }
                val flickSpec = keys.getOrNull(pressedIndex)?.spec
                // 上划 123 等同长按，直接进拨号盘
                if (flickSpec?.action == KeyAction.SwitchNumbers && !numpadHoldFired) {
                    if (y - keyDownY <= -KeyboardTheme.dp(context, 14f)) openNumpadFromHold()
                }
                if (flickSpec?.secondary != null) {
                    val next = y - keyDownY <= -KeyboardTheme.dp(context, 14f)
                    if (next != flickSecondary) {
                        flickSecondary = next
                        invalidate()
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val commit = event.actionMasked == MotionEvent.ACTION_UP
                if (toolDownAction >= 0) {
                    endToolPress(commit)
                    return true
                }
                if (barTracking) {
                    endBarTouch(commit)
                    return true
                }
                if (expandTracking) {
                    endExpandTouch(x, y, commit)
                    return true
                }
                if (sameTracking) {
                    endSameTouch(x, y, commit)
                    return true
                }
                if (rankTracking) {
                    endRankTouch(!commit)
                    return true
                }
                holdRunnable?.let { handler.removeCallbacks(it) }
                holdRunnable = null
                if (deleteArmed) {
                    deleteArmed = false
                    listener?.onDeleteRepeatStop()
                }
                val idx = pressedIndex
                pressedIndex = -1
                val spec = keys.getOrNull(idx)?.spec
                // 已经进了拨号盘就不要再当成单击 123
                if (spec != null && commit && !spaceCursor && !altConsumedPress && !numpadHoldFired) {
                    when (spec.action) {
                        KeyAction.Character -> if (spec.secondary != null) {
                            if (flickSecondary) {
                                fire(spec.copy(action = KeyAction.Literal, payload = spec.secondary, title = spec.secondary))
                            } else {
                                fire(spec)
                            }
                        }
                        KeyAction.SelectCandidate, KeyAction.Delete -> {}
                        KeyAction.Alt -> if (!altHoldFired) fire(spec)
                        else -> fire(spec)
                    }
                    if (spec.action == KeyAction.Character && shift && !caps && page == KeyboardPage.Letters) {
                        consumeOneShotShift()
                    }
                }
                flickSecondary = false
                spaceCursor = false
                val hold = KeyboardPrefs.keyPressHoldMillis
                if (hold > 0) handler.postDelayed({ invalidate() }, hold.toLong()) else invalidate()
            }
        }
        return true
    }

    // 候选上方那一排：和键区一样，上划出次要符号
    private fun handlePrefixTouch(event: MotionEvent, x: Float, y: Float) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                prefixIndex = prefixKeys.indexOfFirst { it.cell.contains(x, y) }
                prefixFlick = false
                prefixDownY = y
                val spec = prefixKeys.getOrNull(prefixIndex)?.spec ?: return
                listener?.onTouchKey(KeyClickSound.of(spec.action))
                if (spec.action == KeyAction.Character && spec.secondary == null) fire(spec)
                if (spec.action == KeyAction.Literal) fire(spec)
                if (spec.action == KeyAction.Delete) {
                    fire(spec)
                    armDelete()
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val spec = prefixKeys.getOrNull(prefixIndex)?.spec
                if (!spec?.secondary.isNullOrEmpty()) {
                    val next = y - prefixDownY <= -dp(14f)
                    if (next != prefixFlick) {
                        prefixFlick = next
                        invalidate()
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val commit = event.actionMasked == MotionEvent.ACTION_UP
                holdRunnable?.let { handler.removeCallbacks(it) }
                holdRunnable = null
                if (deleteArmed) {
                    deleteArmed = false
                    listener?.onDeleteRepeatStop()
                }
                val spec = prefixKeys.getOrNull(prefixIndex)?.spec
                prefixIndex = -1
                if (spec != null && commit) {
                    when (spec.action) {
                        KeyAction.Character -> if (spec.secondary != null) {
                            if (prefixFlick) {
                                fire(spec.copy(action = KeyAction.Literal, payload = spec.secondary, title = spec.secondary))
                            } else fire(spec)
                        }
                        KeyAction.Literal, KeyAction.Delete -> {}
                        else -> fire(spec)
                    }
                }
                prefixFlick = false
                invalidate()
            }
        }
    }

    // 候选栏：工具按钮按下给反馈，抬起才执行；词条区先记下，抬起才点选，方便横滑
    private fun beginBarTouch(x: Float, y: Float) {
        barTracking = false
        barMoved = false
        pickDragMoved = false
        pickAnchor = -1
        pendingBarTapX = Float.NaN
        pendingBarTapY = Float.NaN
        if (toolCapsuleRect.contains(x, y)) {
            beginToolPress(x, y)
            return
        }
        listener?.onTouchKey()
        if (addWord) {
            if (addWordCodeRect.contains(x, y)) {
                editingCode = true
                invalidate()
                return
            }
            if (addWordTextRect.contains(x, y)) {
                editingCode = false
                invalidate()
                return
            }
        }
        if (pickingHanzi) {
            barTracking = true
            barDownX = x
            pickAnchor = pickIndexAt(x)
            pendingBarTapX = x
            return
        }
        barTracking = true
        barDownX = x
        barDownY = y
        barDownScroll = candidateScrollX
        pendingBarTapX = x
        pendingBarTapY = y
    }

    // 按下即出功能键的声音和触感，并记下这颗按钮
    private fun beginToolPress(x: Float, y: Float) {
        val action = toolHitRects.firstOrNull { it.first.contains(x, y) }?.second ?: -1
        toolDownAction = action
        toolPressed = action >= 0
        if (toolPressed) listener?.onTouchKey(KeyClickSound.Return)
        invalidate()
    }

    // 手指滑出这颗按钮就收起按下态
    private fun updateToolPress(x: Float, y: Float) {
        val still = toolHitRects.any { it.second == toolDownAction && it.first.contains(x, y) }
        if (still == toolPressed) return
        toolPressed = still
        invalidate()
    }

    // 抬起时仍按在原按钮上才执行
    private fun endToolPress(commit: Boolean) {
        val action = toolDownAction
        val fire = commit && toolPressed && action >= 0
        toolDownAction = -1
        toolPressed = false
        invalidate()
        if (fire) performTool(action)
    }

    private fun performTool(action: Int) {
        when (action) {
            0 -> if (canExpand()) listener?.onExpand()
            1 -> if (rankAvailable) listener?.onRank()
            2 -> if (preedit.isNotEmpty() || recentAvailable) listener?.onAddWord()
            3 -> listener?.onCancelAddWord()
            4 -> if (addWordCode.isNotEmpty() && addWordText.isNotEmpty()) listener?.onSaveAddWord()
            5 -> commitPick()
            6 -> {
                menuVisible = !menuVisible
                invalidate()
            }
            7 -> listener?.onFinishRank()
            8 -> listener?.onCancelRank()
        }
    }

    private fun handleBarMove(x: Float) {
        if (pickingHanzi) {
            val dx = x - barDownX
            if (!pickDragMoved && kotlin.math.abs(dx) < dp(8f)) return
            pickDragMoved = true
            barMoved = true
            val index = pickIndexAt(x)
            if (pickAnchor >= 0 && index >= 0) {
                val a = min(pickAnchor, index)
                val b = max(pickAnchor, index)
                for (i in a..b) pickSelected.add(i)
                invalidate()
            }
            return
        }
        val canScroll = !expandVisible && maxCandidateScroll > 0f
        if (!canScroll) return
        val dx = x - barDownX
        if (!barMoved && kotlin.math.abs(dx) < dp(6f)) return
        barMoved = true
        candidateScrollX = (barDownScroll - dx).coerceIn(0f, maxCandidateScroll)
        invalidate()
    }

    private fun endBarTouch(commitTap: Boolean) {
        val wasMoved = barMoved
        val tapX = pendingBarTapX
        val tapY = pendingBarTapY
        val anchor = pickAnchor
        val draggedPick = pickDragMoved
        barTracking = false
        barMoved = false
        pickDragMoved = false
        pickAnchor = -1
        pendingBarTapX = Float.NaN
        pendingBarTapY = Float.NaN
        if (pickingHanzi) {
            if (commitTap && !draggedPick && anchor >= 0) {
                if (anchor in pickSelected) pickSelected.remove(anchor) else pickSelected.add(anchor)
            }
            invalidate()
            return
        }
        if (!commitTap || wasMoved || tapX.isNaN()) {
            invalidate()
            return
        }
        handleBarTap(tapX, tapY)
    }

    private fun handleBarTap(x: Float, y: Float) {
        if (loneCodeRect.contains(x, y)) {
            listener?.onTapCode()
            return
        }
        if (firstCodeRect.contains(x, y)) {
            listener?.onTapCode()
            return
        }
        val ci = candidateRects.indexOfFirst { x in it.left..it.right }
        if (ci >= 0) listener?.onSelectCandidate(ci)
    }

    private fun pickIndexAt(x: Float): Int {
        val i = candidateRects.indexOfFirst { x in it.left..it.right }
        if (i < 0 || i >= pickIndexForRect.size) return -1
        return pickIndexForRect[i]
    }

    private fun beginExpandTouch(x: Float, y: Float) {
        listener?.onTouchKey()
        expandTracking = true
        expandMoved = false
        expandAxis = 0
        expandDownX = x
        expandDownY = y
        expandDownScrollX = expandScrollX
        expandDownScrollY = expandScrollY
        pendingExpandX = x
        pendingExpandY = y
    }

    private fun handleExpandMove(x: Float, y: Float) {
        val dx = x - expandDownX
        val dy = y - expandDownY
        if (!expandMoved && kotlin.math.hypot(dx.toDouble(), dy.toDouble()) < dp(6f)) return
        expandMoved = true
        if (expandAxis == 0) {
            expandAxis = if (maxExpandScrollX > 1f && kotlin.math.abs(dx) > kotlin.math.abs(dy)) 2 else 1
        }
        if (expandAxis == 2) {
            expandScrollX = (expandDownScrollX - dx).coerceIn(0f, maxExpandScrollX)
        } else {
            expandScrollY = (expandDownScrollY - dy).coerceIn(0f, maxExpandScrollY)
        }
        invalidate()
    }

    private fun endExpandTouch(x: Float, y: Float, commitTap: Boolean) {
        val moved = expandMoved
        val tapX = pendingExpandX
        val tapY = pendingExpandY
        expandTracking = false
        expandMoved = false
        expandAxis = 0
        if (!commitTap || moved) {
            invalidate()
            return
        }
        val contentX = tapX + expandScrollX
        val contentY = tapY - barH + expandScrollY
        val hit = expandRects.firstOrNull { it.first.contains(contentX, contentY) }
        if (hit != null) listener?.onSelectExpanded(hit.second)
        else {
            expandVisible = false
            invalidate()
        }
    }

    private var sameDownX = 0f

    private fun beginSameTouch(x: Float, y: Float) {
        sameTracking = true
        sameMoved = false
        sameDrag = false
        sameDownX = x
        sameDownY = y
        sameDragX = x
        sameDragY = y
        sameDownScroll = sameScrollY
        cancelSameHold()
        val localY = y - barH + sameScrollY
        val index = sameRects.indexOfFirst { it.contains(x, localY) }
        // 只有新词能拖；点现有词仍然是插到它前面
        if (sameHits.getOrNull(index) == -1) {
            val rect = sameRects[index]
            sameDragW = rect.width()
            sameDragH = rect.height()
            sameDragOrigin = sameInsert
            sameHold = Runnable {
                if (!sameTracking || sameMoved) return@Runnable
                sameDrag = true
                listener?.onTouchKey(KeyClickSound.Return)
                invalidate()
            }.also { handler.postDelayed(it, 150) }
        }
    }

    private fun cancelSameHold() {
        sameHold?.let { handler.removeCallbacks(it) }
        sameHold = null
    }

    private fun endSameTouch(x: Float, y: Float, commitTap: Boolean) {
        val moved = sameMoved
        val dragged = sameDrag
        val origin = sameDragOrigin
        val downX = sameDownX
        val downY = sameDownY
        cancelSameHold()
        sameTracking = false
        sameMoved = false
        sameDrag = false
        if (dragged) {
            if (!commitTap) listener?.onChooseInsert(origin)
            invalidate()
            return
        }
        if (!commitTap || moved) return
        val localY = downY - barH + sameDownScroll
        val index = sameRects.indexOfFirst { it.contains(downX, localY) }
        val hit = sameHits.getOrNull(index) ?: return
        when (hit) {
            -1 -> return
            -2 -> listener?.onChooseInsert(sameCode.size)
            else -> listener?.onChooseInsert(hit)
        }
    }

    private fun handleSameMove(x: Float, y: Float) {
        sameDragX = x
        sameDragY = y
        if (sameDrag) {
            scrollSameWhileDragging(y)
            val aimedY = y - sameDragH * 1.3f
            moveNewWord(insertIndexAt(x, aimedY))
            invalidate()
            return
        }
        val dx = x - sameDownX
        val dy = y - sameDownY
        if (hypot(dx, dy) < dp(10f)) return
        cancelSameHold()
        sameMoved = true
        if (maxSameScroll > 0f && kotlin.math.abs(dy) >= kotlin.math.abs(dx)) {
            sameScrollY = (sameDownScroll - dy).coerceIn(0f, maxSameScroll)
            invalidate()
        }
    }

    // 靠近同码栏上下边缘时跟着滚
    private fun scrollSameWhileDragging(y: Float) {
        if (maxSameScroll <= 0f) return
        val edge = dp(28f)
        val aimed = y - sameDragH * 1.3f
        val next = when {
            aimed < barH + edge -> sameScrollY - dp(10f)
            aimed > barH + sameH - edge -> sameScrollY + dp(10f)
            else -> return
        }
        sameScrollY = next.coerceIn(0f, maxSameScroll)
    }

    // 作用点落在哪条词上，新词就插到它前面。权重名次没变就不重排
    private fun moveNewWord(index: Int) {
        val at = index.coerceIn(0, sameCode.size)
        if (at == sameInsert) return
        if (sameWeights.isNotEmpty()) {
            val step = KeyboardPrefs.candidateRankStep
            val nextPlace = CandidateRankWeight.index(
                CandidateRankWeight.inserted(at, sameWeights, step),
                sameWeights
            )
            val currentPlace = CandidateRankWeight.index(
                CandidateRankWeight.inserted(sameInsert, sameWeights, step),
                sameWeights
            )
            if (nextPlace == currentPlace) return
        }
        listener?.onChooseInsert(at)
    }

    // 手指往上 1.3 个词条的位置，对应要插入的名次
    private fun insertIndexAt(x: Float, aimedY: Float): Int {
        if (sameRects.isEmpty()) return sameInsert
        val localY = aimedY - barH + sameScrollY
        if (localY < sameRects.first().top - dp(4f)) return 0
        if (localY > sameRects.last().bottom + dp(8f)) return sameCode.size
        var best = sameInsert
        var bestDist = Float.MAX_VALUE
        sameRects.forEachIndexed { i, r ->
            val hit = sameHits.getOrNull(i) ?: return@forEachIndexed
            val target = when (hit) {
                -1 -> sameInsert
                -2 -> sameCode.size
                else -> hit
            }
            val dx = max(0f, max(r.left - x, x - r.right))
            val dy = max(0f, max(r.top - localY, localY - r.bottom))
            val dist = hypot(dx, dy)
            if (dist < bestDist) {
                bestDist = dist
                best = target
            }
        }
        return best
    }

    private fun handleRankDown(x: Float, y: Float) {
        listener?.onTouchKey()
        cancelRankHold()
        rankTracking = true
        rankScrolling = false
        rankDragFrom = -1
        rankDragTarget = -1
        rankStepRects.firstOrNull { it.first.contains(x, y) }?.let { (_, step) ->
            KeyboardPrefs.candidateRankStep = step
            rankTracking = false
            invalidate()
            return
        }
        if (rankDoneRect.contains(x, y)) {
            rankTracking = false
            listener?.onFinishRank()
            return
        }
        val contentY = y + rankScrollY
        val row = rankRowRects.indexOfFirst { contentY in it.top..it.bottom && x in it.left..it.right }
        rankPotential = row
        rankDownY = y
        rankLastY = y
        rankDownScroll = rankScrollY
        if (row !in rankRows.indices) return
        if (!rankRows[row].adjustable) {
            rankStatus = "「${rankRows[row].text}」不在词库里，不能改权重。"
            rankStatusTone = RankStatusTone.Warning
            invalidate()
            return
        }
        rankHold = Runnable {
            if (!rankTracking || rankScrolling || rankPotential !in rankRows.indices) return@Runnable
            beginRankDrag(rankPotential, rankLastY)
        }.also { handler.postDelayed(it, 180) }
    }

    private fun beginRankDrag(row: Int, y: Float) {
        rankDragFrom = row
        rankDragTarget = row
        rankDragFingerY = y
        val rowTop = rankRowRects[row].top - rankScrollY
        rankDragOffsetY = y - rowTop
        invalidate()
    }

    private fun handleRankMove(y: Float) {
        rankLastY = y
        if (rankDragFrom >= 0) {
            rankDragFingerY = y
            val rowScreenTop = y - rankDragOffsetY
            val rowH = rankRowRects.getOrNull(rankDragFrom)?.height() ?: dp(44f)
            val contentMid = rowScreenTop + rankScrollY + rowH / 2f
            val target = rankRowRects.indexOfFirst { contentMid in it.top..it.bottom }
                .takeIf { it >= 0 } ?: rankDragTarget
            rankDragTarget = target.coerceIn(0, rankRows.lastIndex.coerceAtLeast(0))
            invalidate()
            return
        }
        val dy = y - rankDownY
        if (!rankScrolling && kotlin.math.abs(dy) > dp(8f)) {
            cancelRankHold()
            if (maxRankScroll > 1f) {
                rankScrolling = true
            } else if (rankPotential in rankRows.indices && rankRows[rankPotential].adjustable) {
                beginRankDrag(rankPotential, y)
                return
            }
        }
        if (rankScrolling) {
            rankScrollY = (rankDownScroll - dy).coerceIn(0f, maxRankScroll)
            invalidate()
        }
    }

    private fun endRankTouch(cancelled: Boolean) {
        cancelRankHold()
        rankTracking = false
        rankScrolling = false
        if (rankDragFrom >= 0) endRankDrag(cancelled)
        else invalidate()
    }

    private fun cancelRankHold() {
        rankHold?.let { handler.removeCallbacks(it) }
        rankHold = null
    }

    private fun endRankDrag(cancelled: Boolean) {
        val from = rankDragFrom
        val to = rankDragTarget
        rankDragFrom = -1
        rankDragTarget = -1
        if (!cancelled && from >= 0 && to >= 0 && from != to) {
            listener?.onReorder(from, to)
        } else {
            invalidate()
        }
    }

    private fun consumeAltIfNeeded(spec: KeySpec): Boolean {
        val sec = spec.secondary
        if (!isAltActive || sec.isNullOrEmpty()) return false
        if (spec.action != KeyAction.Character && spec.action != KeyAction.SelectCandidate) return false
        fire(spec.copy(action = KeyAction.Literal, payload = sec, title = sec))
        consumeOneShotAlt()
        return true
    }

    private fun fire(spec: KeySpec) {
        when (spec.action) {
            KeyAction.Shift -> toggleShift()
            KeyAction.Alt -> toggleAlt()
            KeyAction.SwitchLetters -> setPage(KeyboardPage.Letters)
            KeyAction.SwitchNumbers -> setPage(KeyboardPage.Numbers)
            KeyAction.SwitchSymbols -> setPage(KeyboardPage.Symbols)
            KeyAction.ToggleLanguage -> {
                if (pickingHanzi) endPick()
                if (addWord) endAddWord()
                toggleLanguage()
                listener?.onKey(spec)
            }
            KeyAction.Noop -> {}
            else -> listener?.onKey(spec)
        }
    }

    // 长按或上划 123 进入纯数字拨号盘，这次抬起不再当成单击
    private fun openNumpadFromHold() {
        if (numpadHoldFired) return
        numpadHoldFired = true
        holdRunnable?.let { handler.removeCallbacks(it) }
        holdRunnable = null
        pressedIndex = -1
        setPage(KeyboardPage.Numpad)
    }

    private fun armDelete() {
        deleteArmed = true
        holdRunnable = Runnable {
            listener?.onDeleteRepeatStart()
        }.also { handler.postDelayed(it, 200) }
    }
}
