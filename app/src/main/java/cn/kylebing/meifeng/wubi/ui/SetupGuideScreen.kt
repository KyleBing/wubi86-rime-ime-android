package cn.kylebing.meifeng.wubi.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.key
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import cn.kylebing.meifeng.wubi.R
import cn.kylebing.meifeng.wubi.data.AppPaths
import cn.kylebing.meifeng.wubi.data.CandidateCodeStyle
import cn.kylebing.meifeng.wubi.data.KeyboardPrefs
import cn.kylebing.meifeng.wubi.data.PhoneKeyboardLayout
import cn.kylebing.meifeng.wubi.data.PunctuationPrefs
import cn.kylebing.meifeng.wubi.data.RimeConfigDeploy
import cn.kylebing.meifeng.wubi.data.RimeResourceDeployer
import cn.kylebing.meifeng.wubi.data.UserDictWriter
import cn.kylebing.meifeng.wubi.ime.KeyClickSound
import cn.kylebing.meifeng.wubi.ime.KeyHaptic
import cn.kylebing.meifeng.wubi.lan.RimeFileSyncServer
import cn.kylebing.meifeng.wubi.sync.CloudException
import cn.kylebing.meifeng.wubi.sync.WubiCloudApi
import cn.kylebing.meifeng.wubi.sync.WubiCloudConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object MenuNav {
    var pending by mutableStateOf<String?>(null)
}

private enum class Section(val title: String, val icon: ImageVector) {
    Enable("启用键盘", Icons.Outlined.Keyboard),
    Look("外观触感", Icons.Outlined.Palette),
    Input("输入习惯", Icons.Outlined.Tune),
    Lexicon("词库管理", Icons.Outlined.Book),
    Account("账户同步", Icons.Outlined.Cloud),
    Scheme("方案", Icons.Outlined.GridView)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SetupGuideScreen() {
    var current by remember { mutableStateOf<Section?>(null) }
    var nestedTitle by remember { mutableStateOf<String?>(null) }
    val navBack = remember { NavBack() }
    val syncController = remember { cn.kylebing.meifeng.wubi.sync.CloudDictSyncController() }
    val context = LocalContext.current
    val version = try {
        val p = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (android.os.Build.VERSION.SDK_INT >= 28) p.longVersionCode else @Suppress("DEPRECATION") p.versionCode.toLong()
        "${p.versionName} ($code)"
    } catch (_: Exception) { "1.0.0" }

    LaunchedEffect(MenuNav.pending) {
        when (MenuNav.pending) {
            "look" -> current = Section.Look
            "input" -> current = Section.Input
            "lexicon" -> current = Section.Lexicon
            "account" -> current = Section.Account
            else -> return@LaunchedEffect
        }
        MenuNav.pending = null
    }

    // 子页返回 true 表示已处理；否则退回首页
    BackHandler(enabled = current != null) {
        if (navBack.pop?.invoke() == true) return@BackHandler
        nestedTitle = null
        current = null
    }

    Scaffold(containerColor = settingsPageColor(), topBar = {
        // 首页内容里已有标题，不再叠一层顶栏标识
        if (current != null) {
            TopAppBar(title = {
                Text(nestedTitle ?: current?.title ?: "")
            }, navigationIcon = {
                FilledTonalIconButton(
                    onClick = {
                        if (navBack.pop?.invoke() == true) return@FilledTonalIconButton
                        nestedTitle = null
                        current = null
                    },
                    modifier = Modifier.padding(start = 4.dp)
                ) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "返回")
                }
            })
        }
    }) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (current) {
                null -> HomeList(version) { current = it }
                Section.Enable -> EnablePage()
                Section.Look -> LookPage()
                Section.Input -> InputPage()
                Section.Lexicon -> LexiconHost(navBack, onTitle = { nestedTitle = it })
                Section.Account -> AccountHost(syncController, navBack, onTitle = { nestedTitle = it })
                Section.Scheme -> SchemePage()
            }
        }
    }
}

@Composable
private fun HomeList(version: String, open: (Section) -> Unit) {
    var test by remember { mutableStateOf("") }
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Row(
                Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Image(
                    painterResource(R.drawable.logo),
                    contentDescription = null,
                    modifier = Modifier.size(44.dp)
                )
                Spacer(Modifier.width(12.dp))
                Column {
                    Text("玫枫五笔", style = MaterialTheme.typography.titleMedium)
                    Text("Rime 五笔输入法", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item {
            SettingsCard(title = "输入测试") {
                // 测试框不要描边，直接写在卡片上
                TextField(
                    value = test,
                    onValueChange = { test = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                    placeholder = { Text("在此输入以测试键盘…") },
                    minLines = 3,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        disabledContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                        disabledIndicatorColor = Color.Transparent
                    )
                )
                TextButton(
                    onClick = { test = "" },
                    modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 4.dp)
                ) { Text("清空") }
            }
        }
        item {
            SettingsCard(title = "设置") {
                Section.entries.forEachIndexed { index, s ->
                    Row(
                        Modifier.fillMaxWidth().clickable { open(s) }.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(s.icon, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Text(s.title, Modifier.weight(1f))
                        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (index < Section.entries.lastIndex) {
                        HorizontalDivider(Modifier.padding(start = 52.dp))
                    }
                }
            }
        }
        item {
            // 跟 iOS 设置列表一样，版本号单独居中放在最下面
            Text(
                version,
                Modifier.fillMaxWidth().padding(top = 20.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun EnablePage() {
    val context = LocalContext.current
    Column(Modifier.fillMaxSize()) {
        SettingsCard(title = "启用") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("1. 打开系统「语言和输入法」，启用「玫枫五笔」。")
                Text("2. 在任意输入框长按地球键或空格，选「玫枫五笔」。")
                Button(onClick = {
                    context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                }) { Text("打开输入法设置") }
                TextButton(onClick = {
                    val imm = context.getSystemService(InputMethodManager::class.java)
                    imm.showInputMethodPicker()
                }) { Text("选择当前输入法") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LookPage() {
    val context = LocalContext.current
    var sound by remember { mutableStateOf(KeyboardPrefs.keySoundEnabled) }
    var haptic by remember { mutableStateOf(KeyboardPrefs.hapticEnabled) }
    var level by remember { mutableIntStateOf(KeyboardPrefs.hapticIntensityLevel) }
    var hold by remember { mutableIntStateOf(KeyboardPrefs.keyPressHoldMillis) }
    var del by remember { mutableIntStateOf(KeyboardPrefs.deleteRepeatLevel) }
    var hdr by remember { mutableStateOf(KeyboardPrefs.hdrKeyPressEnabled) }
    var center by remember { mutableStateOf(KeyboardPrefs.centerCandidatesOnWideScreen) }
    var accent by remember { mutableStateOf(KeyboardPrefs.accentColorHex) }
    var phoneLayout by remember { mutableStateOf(KeyboardPrefs.phoneLayout) }
    var numberRow by remember { mutableStateOf(KeyboardPrefs.phoneNumberRowEnabled) }
    var digitsAbove by remember { mutableStateOf(KeyboardPrefs.phoneDigitsAboveCandidates) }
    var codeStyle by remember { mutableStateOf(KeyboardPrefs.candidateCodeStyle) }
    var symbolSize by remember { mutableIntStateOf(KeyboardPrefs.secondarySymbolSizeLevel) }
    var symbolFollow by remember { mutableStateOf(KeyboardPrefs.secondarySymbolFollowsTitleColor) }
    var symbolHex by remember { mutableStateOf(KeyboardPrefs.secondarySymbolColorHex) }
    var bottomPad by remember { mutableIntStateOf(KeyboardPrefs.bottomPadDp) }
    var heightScale by remember { mutableIntStateOf(KeyboardPrefs.heightScalePercent) }
    var confirmRestore by remember { mutableStateOf(false) }

    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            SettingsCard(title = "键盘布局") {
                PhoneLayoutSchemePicker(phoneLayout, numberRow, digitsAbove) {
                    phoneLayout = it
                    KeyboardPrefs.phoneLayout = it
                }
                ToggleRow("增加一排数字", numberRow) {
                    numberRow = it
                    KeyboardPrefs.phoneNumberRowEnabled = it
                }
                if (numberRow) {
                    ToggleRow("数字置于最上面", digitsAbove) {
                        digitsAbove = it
                        KeyboardPrefs.phoneDigitsAboveCandidates = it
                    }
                }
            }
        }
        item {
            SettingsCard(title = "外观") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("候选居中显示")
                    Switch(center, {
                        center = it
                        KeyboardPrefs.centerCandidatesOnWideScreen = it
                    })
                }
                Text("候选编码", Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                SingleChoiceSegmentedButtonRow(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp).fillMaxWidth()) {
                    CandidateCodeStyle.entries.forEachIndexed { i, style ->
                        SegmentedButton(
                            selected = codeStyle == style,
                            onClick = {
                                codeStyle = style
                                KeyboardPrefs.candidateCodeStyle = style
                            },
                            shape = SegmentedButtonDefaults.itemShape(i, CandidateCodeStyle.entries.size)
                        ) { Text(style.title) }
                    }
                }
            }
        }
        item {
            SettingsCard(title = "键面符号") {
                Text(
                    "符号大小：${KeyboardPrefs.secondarySymbolSizeTitle(symbolSize)}",
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
                Slider(
                    value = symbolSize.toFloat(),
                    onValueChange = {
                        symbolSize = it.toInt()
                        KeyboardPrefs.secondarySymbolSizeLevel = symbolSize
                    },
                    valueRange = 0f..KeyboardPrefs.SECONDARY_SYMBOL_SIZE_MAX.toFloat(),
                    steps = KeyboardPrefs.SECONDARY_SYMBOL_SIZE_MAX - 1,
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
                ToggleRow("颜色跟随主字", symbolFollow) {
                    symbolFollow = it
                    KeyboardPrefs.secondarySymbolFollowsTitleColor = it
                }
                if (!symbolFollow) {
                    FlowRow(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        KeyboardPrefs.accentPresets.forEach { hex ->
                            val on = symbolHex.equals(hex, true)
                            Box(
                                Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(Color(KeyboardPrefs.hexToColor(hex)))
                                    .border(if (on) 2.dp else 1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = if (on) 1f else 0.25f), CircleShape)
                                    .clickable {
                                        symbolHex = hex
                                        KeyboardPrefs.secondarySymbolColorHex = hex
                                    }
                            )
                        }
                    }
                }
            }
        }
        item {
            SettingsCard(title = "触感") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("按键音")
                    Switch(sound, {
                        sound = it
                        KeyboardPrefs.keySoundEnabled = it
                        // 打开时试听一下系统按键音
                        if (it) KeyClickSound.Standard.play(context)
                    })
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("按键震动")
                    Switch(haptic, {
                        haptic = it
                        KeyboardPrefs.hapticEnabled = it
                    })
                }
                Text("震动力度：${KeyboardPrefs.hapticTitle(level)}", Modifier.padding(horizontal = 16.dp))
                Slider(
                    value = level.toFloat(),
                    onValueChange = {
                        val next = it.toInt()
                        if (next != level) {
                            level = next
                            KeyboardPrefs.hapticIntensityLevel = next
                            // 拖到哪一档就震一下对应力度，方便当场对比
                            if (haptic) KeyHaptic.preview(context, next)
                        }
                    },
                    valueRange = 0f..KeyboardPrefs.HAPTIC_MAX.toFloat(),
                    steps = KeyboardPrefs.HAPTIC_MAX - 1,
                    enabled = haptic,
                    modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)
                )
            }
        }
        item {
            SettingsCard(title = "按键反馈") {
                Text("按键颜色", Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp))
                // 窄屏一行排不下，自动换行，避免色块被挤扁
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    KeyboardPrefs.accentPresets.forEach { hex ->
                        val selected = accent.equals(hex, true)
                        Box(
                            Modifier.size(28.dp).clip(CircleShape)
                                .background(Color(android.graphics.Color.parseColor("#$hex")))
                                .border(if (selected) 2.dp else 1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = if (selected) 1f else 0.25f), CircleShape)
                                .clickable {
                                    accent = hex
                                    KeyboardPrefs.accentColorHex = hex
                                }
                        )
                    }
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("HDR 按下高亮")
                    Switch(hdr, {
                        hdr = it
                        KeyboardPrefs.hdrKeyPressEnabled = it
                    })
                }
                Text("按下态保留：${if (hold <= 0) "关闭" else "$hold 毫秒"}", Modifier.padding(horizontal = 16.dp))
                Slider(
                    value = hold.toFloat(),
                    onValueChange = {
                        hold = (it / 20).toInt() * 20
                        KeyboardPrefs.keyPressHoldMillis = hold
                    },
                    valueRange = 0f..400f,
                    steps = 19,
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
                Text("回删连删：${KeyboardPrefs.deleteRepeatTitle(del)}", Modifier.padding(horizontal = 16.dp))
                Slider(
                    value = del.toFloat(),
                    onValueChange = {
                        del = it.toInt()
                        KeyboardPrefs.deleteRepeatLevel = del
                    },
                    valueRange = 0f..4f,
                    steps = 3,
                    modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)
                )
            }
        }
        item {
            SettingsCard(title = "尺寸") {
                Text("底部垫高：${bottomPad} dp", Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                Slider(
                    value = bottomPad.toFloat(),
                    onValueChange = {
                        bottomPad = it.toInt()
                        KeyboardPrefs.bottomPadDp = bottomPad
                    },
                    valueRange = 0f..KeyboardPrefs.BOTTOM_PAD_MAX_DP.toFloat(),
                    steps = KeyboardPrefs.BOTTOM_PAD_MAX_DP - 1,
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
                Text("键盘拉伸：${heightScale}%", Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                Slider(
                    value = heightScale.toFloat(),
                    onValueChange = {
                        heightScale = it.toInt()
                        KeyboardPrefs.heightScalePercent = heightScale
                    },
                    valueRange = KeyboardPrefs.HEIGHT_SCALE_MIN.toFloat()..KeyboardPrefs.HEIGHT_SCALE_MAX.toFloat(),
                    steps = KeyboardPrefs.HEIGHT_SCALE_MAX - KeyboardPrefs.HEIGHT_SCALE_MIN - 1,
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
                TextButton(
                    onClick = {
                        bottomPad = 0
                        heightScale = KeyboardPrefs.HEIGHT_SCALE_DEFAULT
                        KeyboardPrefs.bottomPadDp = 0
                        KeyboardPrefs.heightScalePercent = KeyboardPrefs.HEIGHT_SCALE_DEFAULT
                    },
                    enabled = bottomPad != 0 || heightScale != KeyboardPrefs.HEIGHT_SCALE_DEFAULT,
                    modifier = Modifier.padding(horizontal = 8.dp).padding(bottom = 4.dp)
                ) { Text("复位") }
            }
        }
        item {
            TextButton(onClick = { confirmRestore = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
                Text("恢复默认")
            }
        }
    }
    if (confirmRestore) {
        AlertDialog(
            onDismissRequest = { confirmRestore = false },
            title = { Text("恢复外观触感？") },
            text = { Text("布局、键面符号、触感和按键反馈都会回到默认。") },
            confirmButton = {
                TextButton(onClick = {
                    KeyboardPrefs.restoreLookAndFeelDefaults()
                    phoneLayout = KeyboardPrefs.phoneLayout
                    numberRow = false
                    digitsAbove = false
                    codeStyle = CandidateCodeStyle.Above
                    symbolSize = KeyboardPrefs.SECONDARY_SYMBOL_SIZE_DEFAULT
                    symbolFollow = true
                    symbolHex = KeyboardPrefs.DEFAULT_SECONDARY_SYMBOL_HEX
                    center = false
                    sound = true
                    haptic = true
                    level = KeyboardPrefs.HAPTIC_DEFAULT
                    accent = KeyboardPrefs.DEFAULT_ACCENT_HEX
                    hdr = true
                    hold = KeyboardPrefs.KEY_PRESS_HOLD_DEFAULT_MS
                    del = KeyboardPrefs.DELETE_REPEAT_DEFAULT
                    bottomPad = 0
                    heightScale = KeyboardPrefs.HEIGHT_SCALE_DEFAULT
                    confirmRestore = false
                }) { Text("恢复默认") }
            },
            dismissButton = { TextButton(onClick = { confirmRestore = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun PhoneLayoutSchemePicker(
    layout: PhoneKeyboardLayout,
    numberRow: Boolean,
    digitsAbove: Boolean,
    onChange: (PhoneKeyboardLayout) -> Unit
) {
    Column(Modifier.padding(vertical = 4.dp)) {
        PhoneLayoutOption(PhoneKeyboardLayout.System, "系统式", layout, numberRow, digitsAbove, onChange)
        PhoneLayoutOption(PhoneKeyboardLayout.Physical, "实体", layout, numberRow, digitsAbove, onChange)
        PhoneLayoutOption(PhoneKeyboardLayout.BlackberryQ10, "Q10", layout, numberRow, digitsAbove, onChange)
    }
}

@Composable
private fun PhoneLayoutOption(
    option: PhoneKeyboardLayout,
    title: String,
    selected: PhoneKeyboardLayout,
    numberRow: Boolean,
    digitsAbove: Boolean,
    onChange: (PhoneKeyboardLayout) -> Unit
) {
    val on = selected == option
    // 多一排数字、再把数字放到候选上面时，缩略图跟着加高
    val diagramHeight = when {
        numberRow && digitsAbove -> 102.dp
        numberRow -> 86.dp
        else -> 70.dp
    }
    val diagramAspect = when {
        numberRow && digitsAbove -> 10f / 6.35f
        numberRow -> 10f / 5.5f
        else -> 10f / 4.4f
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onChange(option) }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        PhoneLayoutDiagram(
            option,
            numberRow,
            digitsAbove,
            Modifier
                .height(diagramHeight)
                .aspectRatio(diagramAspect)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .then(
                    if (on) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(10.dp))
                    else Modifier
                )
                .padding(6.dp)
        )
        Text(
            title,
            Modifier.weight(1f).padding(horizontal = 12.dp),
            color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
        )
        RadioButton(selected = on, onClick = { onChange(option) })
    }
}

@Composable
private fun PhoneLayoutDiagram(
    layout: PhoneKeyboardLayout,
    numberRow: Boolean,
    digitsAbove: Boolean,
    modifier: Modifier
) {
    val special = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
    val key = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)
    val band = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    val labelColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
    Canvas(modifier) {
        val gap = 1.4f
        val rowCount = if (numberRow) 5f else 4f
        val bandUnits = if (numberRow && digitsAbove) 0.85f else 0f
        val gapCount = rowCount - 1f + if (bandUnits > 0f) 1f else 0f
        val unit = minOf(size.width / 10f, (size.height - gap * gapCount) / (rowCount + bandUnits))
        val rowH = unit
        val titlePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = labelColor.toArgb()
            textAlign = android.graphics.Paint.Align.CENTER
        }
        fun row(y: Float, pad: Float, widths: List<Float>, labels: List<String>, specials: Set<Int>) {
            var x = pad * unit
            widths.forEachIndexed { i, w ->
                drawRoundRect(
                    color = if (i in specials) special else key,
                    topLeft = Offset(x + 0.6f, y),
                    size = Size((w * unit - 1.2f).coerceAtLeast(2f), rowH),
                    cornerRadius = CornerRadius(3f, 3f)
                )
                val label = labels.getOrNull(i).orEmpty()
                if (label.isNotEmpty()) {
                    titlePaint.textSize = if (i in specials) 18f else 16f
                    drawIntoCanvas { c ->
                        val cy = y + rowH / 2f - (titlePaint.descent() + titlePaint.ascent()) / 2f
                        c.nativeCanvas.drawText(label, x + w * unit / 2f, cy, titlePaint)
                    }
                }
                x += w * unit
            }
        }
        // 数字行 10 键，和字母顶排对齐。点在 5 的上划，缩略图不单占一格
        var y = 0f
        if (numberRow) {
            row(y, 0f, List(10) { 1f }, "1234567890".map { it.toString() }, emptySet())
            y += rowH + gap
            if (digitsAbove) {
                val bandH = rowH * bandUnits
                drawRoundRect(
                    color = band,
                    topLeft = Offset(0.6f, y),
                    size = Size((size.width - 1.2f).coerceAtLeast(2f), bandH),
                    cornerRadius = CornerRadius(3f, 3f)
                )
                titlePaint.textSize = 16f
                drawIntoCanvas { c ->
                    val cy = y + bandH / 2f - (titlePaint.descent() + titlePaint.ascent()) / 2f
                    c.nativeCanvas.drawText("候选", size.width / 2f, cy, titlePaint)
                }
                y += bandH + gap
            }
        }
        val q = "QWERTYUIOP".map { it.toString() }
        row(y, 0f, List(10) { 1f }, q, emptySet())
        if (layout == PhoneKeyboardLayout.BlackberryQ10) {
            row(
                y + rowH + gap, 0f, List(10) { 1f },
                "ASDFGHJKL".map { it.toString() } + "⌫", setOf(9)
            )
            row(
                y + (rowH + gap) * 2, 0f, List(10) { 1f },
                listOf("alt") + "ZXCVBNM".map { it.toString() } + listOf("$", "↵"),
                setOf(0, 8, 9)
            )
            row(
                y + (rowH + gap) * 3, 1f, listOf(1.2f, 1.2f, 3.2f, 1.2f, 1.2f),
                listOf("⇧", "2", "", "sym", "中"), setOf(0, 1, 3, 4)
            )
        } else {
            val physical = layout == PhoneKeyboardLayout.Physical
            row(
                y + rowH + gap, if (physical) 0.28f else 0.5f, List(9) { 1f },
                "ASDFGHJKL".map { it.toString() }, emptySet()
            )
            val zWidths = if (physical) listOf(0.87f) + List(8) { 1f } + listOf(1.13f)
            else listOf(1.5f) + List(7) { 1f } + listOf(1.5f)
            val zLabels = if (physical) listOf("⇧") + "ZXCVBNM".map { it.toString() } + listOf("2", "⌫")
            else listOf("⇧") + "ZXCVBNM".map { it.toString() } + "⌫"
            row(y + (rowH + gap) * 2, 0f, zWidths, zLabels, if (physical) setOf(0, 8, 9) else setOf(0, 8))
            row(
                y + (rowH + gap) * 3, 0f, listOf(1.4f, 1.1f, 5.2f, 2.1f),
                listOf("123", "中", "", "⏎"), setOf(0, 1, 3)
            )
        }
    }
}

@Composable
private fun InputPage() {
    var comment by remember { mutableStateOf(KeyboardPrefs.showCommentInPanel) }
    var uniqueFour by remember { mutableStateOf(KeyboardPrefs.autoSelectUniqueFourCode) }
    var empty by remember { mutableStateOf(KeyboardPrefs.clearEmptyCode) }
    var enter by remember { mutableStateOf(KeyboardPrefs.enterClearsCode) }
    var close by remember { mutableStateOf(KeyboardPrefs.closesSymbolPageAfterInput) }
    var rev by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf(false) }

    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            SettingsCard(title = "五笔打码") {
                ToggleRow("显示候选备注", comment) { comment = it; KeyboardPrefs.showCommentInPanel = it }
                HorizontalDivider(Modifier.padding(start = 16.dp))
                ToggleRow("四码唯一上屏", uniqueFour) { uniqueFour = it; KeyboardPrefs.autoSelectUniqueFourCode = it }
                HorizontalDivider(Modifier.padding(start = 16.dp))
                ToggleRow("空码清空", empty) { empty = it; KeyboardPrefs.clearEmptyCode = it }
                HorizontalDivider(Modifier.padding(start = 16.dp))
                ToggleRow("回车清码", enter) { enter = it; KeyboardPrefs.enterClearsCode = it }
            }
        }
        item {
            SettingsCard(title = "符号键盘") {
                ToggleRow("点数字或标点后关闭符号键盘", close) { close = it; KeyboardPrefs.closesSymbolPageAfterInput = it }
            }
        }
        item {
            SettingsCard(title = "标点符号") {
                TextButton(onClick = { confirm = true }, modifier = Modifier.padding(horizontal = 8.dp)) { Text("恢复默认") }
                PunctuationPrefs.items.forEach { item ->
                    key(item.key + rev) { PunctRow(item) }
                }
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("恢复默认标点？") },
            text = { Text("输出内容和输出方式都会回到默认。") },
            confirmButton = {
                TextButton(onClick = {
                    PunctuationPrefs.restoreDefaults()
                    rev++
                    confirm = false
                }) { Text("恢复默认") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun ToggleRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, Modifier.weight(1f).padding(end = 12.dp))
        Switch(checked, onChange)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PunctRow(item: PunctuationPrefs.Item) {
    var draft by remember { mutableStateOf(PunctuationPrefs.symbols(item.key).joinToString(" ")) }
    var mode by remember { mutableStateOf(PunctuationPrefs.mode(item.key)) }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(item.key, Modifier.width(28.dp), fontFamily = FontFamily.Monospace)
            OutlinedTextField(
                value = draft,
                onValueChange = {
                    draft = it
                    PunctuationPrefs.setSymbols(PunctuationPrefs.parseSymbols(it), item.key)
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text("输出，多项用空格分开") }
            )
        }
        SingleChoiceSegmentedButtonRow(Modifier.padding(top = 4.dp).fillMaxWidth()) {
            PunctuationPrefs.Mode.entries.forEachIndexed { i, m ->
                SegmentedButton(
                    selected = mode == m,
                    onClick = {
                        mode = m
                        PunctuationPrefs.setMode(m, item.key)
                    },
                    shape = SegmentedButtonDefaults.itemShape(i, PunctuationPrefs.Mode.entries.size)
                ) { Text(m.title) }
            }
        }
    }
}

class NavBack {
    var pop: (() -> Boolean)? = null
}

@Composable
fun LanPage() {
    val context = LocalContext.current
    val view = LocalView.current
    var running by remember { mutableStateOf(false) }
    var ips by remember { mutableStateOf(listOf<String>()) }
    var error by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf(false) }
    var deploying by remember { mutableStateOf(false) }
    var deployMsg by remember { mutableStateOf<String?>(null) }
    val port = 8765

    DisposableEffect(Unit) {
        view.keepScreenOn = true
        val server = RimeFileSyncServer(port) { r, list, err ->
            running = r
            ips = list
            error = err
        }
        server.start()
        onDispose {
            view.keepScreenOn = false
            server.stop()
        }
    }

    Column(Modifier.fillMaxSize()) {
        SettingsCard(title = "部署") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
            onClick = {
                deploying = true
                deployMsg = null
                Thread {
                    val result = RimeConfigDeploy.deployNow()
                    view.post {
                        deploying = false
                        deployMsg = if (result.isSuccess) "部署成功，打开键盘后生效"
                        else result.exceptionOrNull()?.message
                    }
                }.start()
            },
            enabled = !deploying
                ) { Text(if (deploying) "正在部署…" else "部署当前配置") }
                deployMsg?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
        SettingsCard(title = "电脑浏览器打开") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
            !error.isNullOrEmpty() -> Text(error!!, color = MaterialTheme.colorScheme.error)
            ips.isEmpty() -> Text("未检测到局域网 IP，请确认已连 Wi‑Fi", color = MaterialTheme.colorScheme.onSurfaceVariant)
            else -> ips.forEach { ip ->
                val url = "http://$ip:$port/"
                Column(Modifier.padding(vertical = 4.dp)) {
                    Text(url, fontFamily = FontFamily.Monospace)
                    TextButton(onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("url", url))
                        copied = true
                    }) { Text(if (copied) "已复制" else "复制链接") }
                }
            }
        }
                Text(
                    "手机与电脑同一 Wi‑Fi，保持本页打开即可管理配置文件；离开本页服务会关闭。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        SettingsCard(title = "本机目录") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(AppPaths.userDir.path, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                if (running) Text("服务已启动", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun SchemePage() {
    val context = LocalContext.current
    var msg by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        SettingsCard(title = "当前方案") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("方案 wubi86_jidian")
                Text("词库目录：${cn.kylebing.meifeng.wubi.data.AppPaths.userDir.path}", style = MaterialTheme.typography.bodySmall)
                Button(onClick = { confirm = true }) { Text("复位原始配置") }
                if (msg.isNotEmpty()) Text(msg)
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("复位原始配置") },
            text = { Text("将清空当前配置与用户词，恢复内置方案。") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    msg = "正在恢复…"
                    val main = android.os.Handler(android.os.Looper.getMainLooper())
                    Thread {
                        val result = runCatching { RimeResourceDeployer.resetToFactory(context) }
                        main.post {
                            msg = if (result.isSuccess) "已恢复内置方案" else (result.exceptionOrNull()?.message ?: "恢复失败")
                        }
                    }.start()
                }) { Text("清空并恢复") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } }
        )
    }
}
