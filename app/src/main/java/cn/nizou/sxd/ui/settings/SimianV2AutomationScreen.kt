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

/**
 * SimianV2 自动化设置页（2026-10-16 整理）。
 *
 * # 整理原则（用户反馈「太乱了，有的有效有的无效」）
 *
 * 1. **砍掉整条「发包」**（okhttp 层改包 + 模块自主发包）—— 已被真机证据否证：
 *    H5 的 PK / 练习请求**不经过宿主 okhttp**（抓包 0 条），在这一层够不着。
 * 2. **同一件事只留一个开关**。此前「自动提交笔画」与「秒结算」其实是**同一条链路**
 *    的两种叫法，容易让人以为要同时开两个 —— 合并成一个开关 + 一个「一次性交全包」选项。
 * 3. **每个开关标注有效性**（✅ 已真机验证 / ⚠️ 开发中 / ❌ 无效），不再让人猜。
 * 4. 分组按**页面**（PK / 练习 / 结果页 / 调试），不按实现方式分组。
 */
@Composable
fun SimianV2AutomationScreen(onBack: () -> Unit) {
    // ---- PK 答题 ----
    var quickAnswer by remember { mutableStateOf(SettingsPrefs.readBoolean(SimianV2AutomationPrefs.QUICK_ANSWER, false)) }
    var autoStroke by remember { mutableStateOf(SettingsPrefs.readBoolean(SimianV2AutomationPrefs.AUTO_ANSWER, false)) }
    var quickSubmit by remember { mutableStateOf(SettingsPrefs.readBoolean(SimianV2AutomationPrefs.QUICK_SUBMIT, true)) }
    var firstDelay by remember { mutableStateOf(SettingsPrefs.readString(SimianV2AutomationPrefs.AUTO_ANSWER_DELAY, "3000")) }
    var submitInterval by remember { mutableStateOf(SettingsPrefs.readString(SimianV2AutomationPrefs.SUBMIT_INTERVAL, "800")) }
    var instantWaitPad by remember { mutableStateOf(SettingsPrefs.readString(PkInstantPrefs.WAIT_PAD_MS, "12000")) }
    // ---- 结果页 ----
    var happyAccept by remember { mutableStateOf(SettingsPrefs.readBoolean(SimianV2AutomationPrefs.HAPPY_ACCEPT, false)) }
    var continueMatch by remember { mutableStateOf(SettingsPrefs.readBoolean(SimianV2AutomationPrefs.CONTINUE, false)) }
    var continuePk by remember { mutableStateOf(SettingsPrefs.readBoolean(SimianV2AutomationPrefs.CONTINUE_PK, false)) }
    // ---- 练习 ----
    var practiceAutoStroke by remember { mutableStateOf(SettingsPrefs.readBoolean(PracticeAutoPrefs.AUTO_STROKE, false)) }
    var practiceAlwaysTrue by remember { mutableStateOf(SettingsPrefs.readBoolean(PracticeAutoPrefs.ALWAYS_TRUE, false)) }
    var practiceInterval by remember { mutableStateOf(SettingsPrefs.readString(PracticeAutoPrefs.INTERVAL, "1500")) }
    // ---- 调试 ----
    var nativeTracking by remember { mutableStateOf(SettingsPrefs.readBoolean(PkNativePrefs.ENABLED, false)) }

    M3ListScaffold(title = "SimianV2 自动化", navigationIcon = { M3BackButton(onClick = onBack) }) {
        // ============ PK 答题 ============
        item {
            SegmentedColumn(title = "PK 答题") {
                SwitchWidget(
                    title = "一切答案视为正确答案  ✅",
                    description = "DexKit 定位宿主的画笔识别方法，把识别结果直接替换成题目自带的正确答案。" +
                        "真机已验证生效（本模块唯一稳定工作的判题手段）。",
                    checked = quickAnswer,
                    onCheckedChange = { quickAnswer = it; SettingsPrefs.writeBoolean(SimianV2AutomationPrefs.QUICK_ANSWER, it) },
                )
                SwitchWidget(
                    title = "自动提交画笔  ⚠️",
                    description = "进 PK 后由页面内判题链自动交卷：把正确答案直接交给页面的 onRecognize 回调，" +
                        "跳过「画板 → 原生识别」两步。与下面「一次性交全包」是同一条链路，不是两个功能。",
                    checked = autoStroke,
                    onCheckedChange = { autoStroke = it; SettingsPrefs.writeBoolean(SimianV2AutomationPrefs.AUTO_ANSWER, it) },
                )
                SwitchWidget(
                    title = "首题立即提交",
                    description = "跳过 PK 开场动画的固定等待，画板一就绪就交。",
                    checked = quickSubmit,
                    onCheckedChange = { quickSubmit = it; SettingsPrefs.writeBoolean(SimianV2AutomationPrefs.QUICK_SUBMIT, it) },
                )
                TextFieldDialogWidget(
                    title = "首次等待", value = firstDelay, placeholder = "单位毫秒，默认 3000（关掉「首题立即提交」时生效）",
                    enabled = autoStroke && !quickSubmit,
                    keyboardType = KeyboardType.Number, filter = { value -> value.filter(Char::isDigit) },
                    onValueChange = { firstDelay = it; SettingsPrefs.writeString(SimianV2AutomationPrefs.AUTO_ANSWER_DELAY, it) },
                )
                TextFieldDialogWidget(
                    title = "每题间隔", value = submitInterval, placeholder = "单位毫秒，默认 800（逐题模式）",
                    enabled = autoStroke,
                    keyboardType = KeyboardType.Number, filter = { value -> value.filter(Char::isDigit) },
                    onValueChange = { submitInterval = it; SettingsPrefs.writeString(SimianV2AutomationPrefs.SUBMIT_INTERVAL, it) },
                )
                TextFieldDialogWidget(
                    title = "等画板超时", value = instantWaitPad, placeholder = "单位毫秒，默认 12000",
                    enabled = autoStroke,
                    keyboardType = KeyboardType.Number, filter = { v -> v.filter(Char::isDigit) },
                    onValueChange = { instantWaitPad = it; SettingsPrefs.writeString(PkInstantPrefs.WAIT_PAD_MS, it) },
                )
            }
        }

        // ============ 练习 ============
        item {
            SegmentedColumn(title = "练习") {
                SwitchWidget(
                    title = "一切答案为正确答案  ✅",
                    description = "用题目自带的正确答案作答，不做手写识别。真机已验证生效。",
                    checked = practiceAlwaysTrue,
                    onCheckedChange = { practiceAlwaysTrue = it; SettingsPrefs.writeBoolean(PracticeAutoPrefs.ALWAYS_TRUE, it) },
                )
                SwitchWidget(
                    title = "自动提交画笔",
                    description = "练习页自动逐题提交笔画。",
                    checked = practiceAutoStroke,
                    onCheckedChange = { practiceAutoStroke = it; SettingsPrefs.writeBoolean(PracticeAutoPrefs.AUTO_STROKE, it) },
                )
                TextFieldDialogWidget(
                    title = "每题间隔", value = practiceInterval, placeholder = "单位毫秒，默认 1500",
                    enabled = practiceAutoStroke || practiceAlwaysTrue,
                    keyboardType = KeyboardType.Number, filter = { v -> v.filter(Char::isDigit) },
                    onValueChange = { practiceInterval = it; SettingsPrefs.writeString(PracticeAutoPrefs.INTERVAL, it) },
                )
            }
        }

        // ============ 结果页 ============
        item {
            SegmentedColumn(title = "结果页") {
                SwitchWidget(
                    title = "自动点击开心收下  ✅",
                    description = "结算奖励页出现后自动点掉。",
                    checked = happyAccept,
                    onCheckedChange = { happyAccept = it; SettingsPrefs.writeBoolean(SimianV2AutomationPrefs.HAPPY_ACCEPT, it) },
                )
                SwitchWidget(
                    title = "自动点击继续  ✅",
                    description = "奖励页出现继续按钮后自动点击。",
                    checked = continueMatch,
                    onCheckedChange = { continueMatch = it; SettingsPrefs.writeBoolean(SimianV2AutomationPrefs.CONTINUE, it) },
                )
                SwitchWidget(
                    title = "自动点击继续 PK  ✅",
                    description = "PK 结果页出现后自动开始下一局。",
                    checked = continuePk,
                    onCheckedChange = { continuePk = it; SettingsPrefs.writeBoolean(SimianV2AutomationPrefs.CONTINUE_PK, it) },
                )
            }
        }

        // ============ 调试 ============
        item {
            SegmentedColumn(title = "调试") {
                SwitchWidget(
                    title = "原生会话跟踪  ❌ 无效",
                    description = "原意是捕获 match 的 pkIdStr 与题目数。实测无效：H5 的 PK 请求不经过宿主网络层" +
                        "（抓包里 0 条），永远捕获不到。保留仅为排查对照，可以关掉。",
                    checked = nativeTracking,
                    onCheckedChange = { nativeTracking = it; SettingsPrefs.writeBoolean(PkNativePrefs.ENABLED, it) },
                )
            }
        }

        item { Box(Modifier.padding(24.dp)) }
    }
}