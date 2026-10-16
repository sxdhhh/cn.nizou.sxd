package cn.nizou.sxd.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import cn.nizou.sxd.ui.components.M3BackButton
import cn.nizou.sxd.ui.components.M3ListScaffold
import cn.nizou.sxd.ui.components.SegmentedColumn
import cn.nizou.sxd.ui.components.SwitchWidget
import cn.nizou.sxd.ui.components.TextFieldDialogWidget
import cn.nizou.sxd.util.PkInstantPrefs
import cn.nizou.sxd.util.PkNativePrefs
import cn.nizou.sxd.util.PracticeAutoPrefs
import cn.nizou.sxd.util.SettingsPrefs
import cn.nizou.sxd.util.SimianV2AutomationPrefs

/** Full SimianV2 automation surface: quick answer, stroke submission and three independent page actions. */
@Composable
fun SimianV2AutomationScreen(onBack: () -> Unit) {
    var quickAnswer by remember { mutableStateOf(SettingsPrefs.readBoolean(SimianV2AutomationPrefs.QUICK_ANSWER, false)) }
    var autoAnswer by remember { mutableStateOf(SettingsPrefs.readBoolean(SimianV2AutomationPrefs.AUTO_ANSWER, false)) }
    var firstDelay by remember { mutableStateOf(SettingsPrefs.readString(SimianV2AutomationPrefs.AUTO_ANSWER_DELAY, "9500")) }
    var submitInterval by remember { mutableStateOf(SettingsPrefs.readString(SimianV2AutomationPrefs.SUBMIT_INTERVAL, "20")) }
    var retryMax by remember { mutableStateOf(SettingsPrefs.readInt(SimianV2AutomationPrefs.RETRY_MAX, 10).toString()) }
    var retryDelay by remember { mutableStateOf(SettingsPrefs.readString(SimianV2AutomationPrefs.RETRY_DELAY, "20")) }
    var quickSubmit by remember { mutableStateOf(SettingsPrefs.readBoolean(SimianV2AutomationPrefs.QUICK_SUBMIT, false)) }
    var happyAccept by remember { mutableStateOf(SettingsPrefs.readBoolean(SimianV2AutomationPrefs.HAPPY_ACCEPT, false)) }
    var continueMatch by remember { mutableStateOf(SettingsPrefs.readBoolean(SimianV2AutomationPrefs.CONTINUE, false)) }
    var continuePk by remember { mutableStateOf(SettingsPrefs.readBoolean(SimianV2AutomationPrefs.CONTINUE_PK, false)) }
    var nativeTracking by remember { mutableStateOf(SettingsPrefs.readBoolean(PkNativePrefs.ENABLED, true)) }
    // 秒结算 + 自动接局（2026-10-16 新增）
    var instantEnabled by remember { mutableStateOf(SettingsPrefs.readBoolean(PkInstantPrefs.ENABLED, false)) }
    var instantInterval by remember { mutableStateOf(SettingsPrefs.readString(PkInstantPrefs.INTERVAL, "0")) }
    var instantSkipReady by remember { mutableStateOf(SettingsPrefs.readBoolean(PkInstantPrefs.SKIP_READY, true)) }
    var instantAutoNewMatch by remember { mutableStateOf(SettingsPrefs.readBoolean(PkInstantPrefs.AUTO_NEW_MATCH, true)) }
    var instantWaitPad by remember { mutableStateOf(SettingsPrefs.readString(PkInstantPrefs.WAIT_PAD_MS, "12000")) }
    var instantCaptureOpp by remember { mutableStateOf(SettingsPrefs.readBoolean(PkInstantPrefs.CAPTURE_OPPONENT, true)) }
    var submitPatch by remember { mutableStateOf(SettingsPrefs.readBoolean(PkInstantPrefs.SUBMIT_PATCH, true)) }
    // 练习页自动化（2026-10-16 新增）
    var practiceAutoStroke by remember { mutableStateOf(SettingsPrefs.readBoolean(PracticeAutoPrefs.AUTO_STROKE, false)) }
    var practiceAlwaysTrue by remember { mutableStateOf(SettingsPrefs.readBoolean(PracticeAutoPrefs.ALWAYS_TRUE, false)) }
    var practiceInterval by remember { mutableStateOf(SettingsPrefs.readString(PracticeAutoPrefs.INTERVAL, "1500")) }

    M3ListScaffold(title = "SimianV2 自动化", navigationIcon = { M3BackButton(onClick = onBack) }) {
        item {
            SegmentedColumn(title = "答题") {
                SwitchWidget(
                    title = "一切输入视为正确答案",
                    description = "DexKit 定位识别方法，返回宿主题目提供的正确答案",
                    checked = quickAnswer,
                    onCheckedChange = { quickAnswer = it; SettingsPrefs.writeBoolean(SimianV2AutomationPrefs.QUICK_ANSWER, it) },
                )
                SwitchWidget(
                    title = "自动提交笔画",
                    description = "进入 PK 后按 SimianV2 画板链路提交固定笔画",
                    checked = autoAnswer,
                    onCheckedChange = { autoAnswer = it; SettingsPrefs.writeBoolean(SimianV2AutomationPrefs.AUTO_ANSWER, it) },
                )
                SwitchWidget(
                    title = "秒提交",
                    description = "隐藏 PK 开场等待，画板就绪后立即提交（首题不等固定延迟）",
                    checked = quickSubmit,
                    onCheckedChange = { quickSubmit = it; SettingsPrefs.writeBoolean(SimianV2AutomationPrefs.QUICK_SUBMIT, it) },
                )
                TextFieldDialogWidget(
                    title = "首次提交等待", value = firstDelay, placeholder = "单位毫秒，默认 9500", enabled = autoAnswer,
                    keyboardType = KeyboardType.Number, filter = { value -> value.filter(Char::isDigit) },
                    onValueChange = { firstDelay = it; SettingsPrefs.writeString(SimianV2AutomationPrefs.AUTO_ANSWER_DELAY, it) },
                )
                TextFieldDialogWidget(
                    title = "每次提交间隔", value = submitInterval, placeholder = "单位毫秒，默认 20", enabled = autoAnswer,
                    keyboardType = KeyboardType.Number, filter = { value -> value.filter(Char::isDigit) },
                    onValueChange = { submitInterval = it; SettingsPrefs.writeString(SimianV2AutomationPrefs.SUBMIT_INTERVAL, it) },
                )
                TextFieldDialogWidget(
                    title = "失败重试次数", value = retryMax, placeholder = "最多 10", enabled = autoAnswer,
                    keyboardType = KeyboardType.Number, filter = { value -> value.filter(Char::isDigit) },
                    onValueChange = { retryMax = it; SettingsPrefs.writeInt(SimianV2AutomationPrefs.RETRY_MAX, it.filter(Char::isDigit).toIntOrNull() ?: 0) },
                )
                TextFieldDialogWidget(
                    title = "重试间隔", value = retryDelay, placeholder = "单位毫秒，默认 20", enabled = autoAnswer,
                    keyboardType = KeyboardType.Number, filter = { value -> value.filter(Char::isDigit) },
                    onValueChange = { retryDelay = it; SettingsPrefs.writeString(SimianV2AutomationPrefs.RETRY_DELAY, it) },
                )
            }
        }
        item {
            SegmentedColumn(title = "结果页自动化") {
                SwitchWidget(title = "自动点击开心收下", description = "结算奖励页显示后自动点击", checked = happyAccept, onCheckedChange = { happyAccept = it; SettingsPrefs.writeBoolean(SimianV2AutomationPrefs.HAPPY_ACCEPT, it) })
                SwitchWidget(title = "自动点击继续", description = "奖励页显示继续按钮后自动点击", checked = continueMatch, onCheckedChange = { continueMatch = it; SettingsPrefs.writeBoolean(SimianV2AutomationPrefs.CONTINUE, it) })
                SwitchWidget(title = "自动点击继续 PK", description = "PK 结果页显示继续 PK 后自动点击", checked = continuePk, onCheckedChange = { continuePk = it; SettingsPrefs.writeBoolean(SimianV2AutomationPrefs.CONTINUE_PK, it) })
            }
        }
        item {
            SegmentedColumn(title = "PK 原生链路 (AutoPK)") {
                SwitchWidget(
                    title = "原生会话跟踪",
                    description = "捕获 match 的 pkIdStr 与题目数 N，并按真实题数调度笔画；关闭后回退常规笔画次数",
                    checked = nativeTracking,
                    onCheckedChange = { value ->
                        nativeTracking = value
                        SettingsPrefs.writeBoolean(PkNativePrefs.ENABLED, value)
                    },
                )
            }
        }
        item {
            SegmentedColumn(title = "秒结算（一次交全包）") {
                SwitchWidget(
                    title = "启用秒结算",
                    description = "自动识别新对局 → 等画板就绪 → 把整包答案一次交上去，直接进结算。" +
                        "开启后「自动提交笔画」的按题滚动模式被取代。",
                    checked = instantEnabled,
                    onCheckedChange = { instantEnabled = it; SettingsPrefs.writeBoolean(PkInstantPrefs.ENABLED, it) },
                )
                SwitchWidget(
                    title = "跳过开场动画",
                    description = "不等 READY/GO 播完就进入可提交状态",
                    checked = instantSkipReady,
                    onCheckedChange = { instantSkipReady = it; SettingsPrefs.writeBoolean(PkInstantPrefs.SKIP_READY, it) },
                )
                SwitchWidget(
                    title = "自动识别新对局",
                    description = "match 响应出现新的 pkIdStr 即视为新一局，自动重新提交",
                    checked = instantAutoNewMatch,
                    onCheckedChange = { instantAutoNewMatch = it; SettingsPrefs.writeBoolean(PkInstantPrefs.AUTO_NEW_MATCH, it) },
                )
                SwitchWidget(
                    title = "解析对手昵称与头像",
                    description = "从 match / 战绩接口提取对手名字和头像，写进运行日志",
                    checked = instantCaptureOpp,
                    onCheckedChange = { instantCaptureOpp = it; SettingsPrefs.writeBoolean(PkInstantPrefs.CAPTURE_OPPONENT, it) },
                )
                TextFieldDialogWidget(
                    title = "题与题间隔", value = instantInterval, placeholder = "单位毫秒，0 = 连发（默认 0）",
                    enabled = instantEnabled,
                    keyboardType = KeyboardType.Number, filter = { v -> v.filter(Char::isDigit) },
                    onValueChange = { instantInterval = it; SettingsPrefs.writeString(PkInstantPrefs.INTERVAL, it) },
                )
                TextFieldDialogWidget(
                    title = "等画板超时", value = instantWaitPad, placeholder = "单位毫秒，默认 12000",
                    enabled = instantEnabled,
                    keyboardType = KeyboardType.Number, filter = { v -> v.filter(Char::isDigit) },
                    onValueChange = { instantWaitPad = it; SettingsPrefs.writeString(PkInstantPrefs.WAIT_PAD_MS, it) },
                )
            }
        }
        item {
            SegmentedColumn(title = "发包（提交体改写）") {
                SwitchWidget(
                    title = "提交体直接发包",
                    description = "在 okhttp 层原地解密 PK / 练习的提交密文，改成「全对 + 真实手写笔迹」" +
                        "再重新加密。不依赖网页画板，页面无感，是「提交画笔」唯一可靠落点。" +
                        "任何一步失败都原样放行，不会发出服务端解不开的包。",
                    checked = submitPatch,
                    onCheckedChange = { submitPatch = it; SettingsPrefs.writeBoolean(PkInstantPrefs.SUBMIT_PATCH, it) },
                )
            }
        }
        item {
            SegmentedColumn(title = "练习页自动化") {
                SwitchWidget(
                    title = "自动提交画笔",
                    description = "练习页自动调用 nextQuestion(true, 笔画)，逐题提交",
                    checked = practiceAutoStroke,
                    onCheckedChange = { practiceAutoStroke = it; SettingsPrefs.writeBoolean(PracticeAutoPrefs.AUTO_STROKE, it) },
                )
                SwitchWidget(
                    title = "一切答案为正确答案",
                    description = "用题目自带的正确答案作答，不做手写识别",
                    checked = practiceAlwaysTrue,
                    onCheckedChange = { practiceAlwaysTrue = it; SettingsPrefs.writeBoolean(PracticeAutoPrefs.ALWAYS_TRUE, it) },
                )
                TextFieldDialogWidget(
                    title = "每题间隔", value = practiceInterval, placeholder = "单位毫秒，默认 1500",
                    enabled = practiceAutoStroke || practiceAlwaysTrue,
                    keyboardType = KeyboardType.Number, filter = { v -> v.filter(Char::isDigit) },
                    onValueChange = { practiceInterval = it; SettingsPrefs.writeString(PracticeAutoPrefs.INTERVAL, it) },
                )
            }
        }
        item { Box(Modifier.padding(24.dp)) }
    }
}
