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
 * 2. **同一件事只留一个开关**（2026-12-11 进一步合并）：
 *    · PK 答题：「自动提交画笔」+「搜题立即提交」→ **自动答题**
 *    · 结果页：「开心收下」+「继续」+「继续 PK」→ **自动下一局**
 *    两处都是同一条链路上的连续动作，拆开只会让人以为要全开。
 * 3. **每个开关只保留真正可用的**；无效的（如原生会话跟踪）如实说明原因，不在标题里挂标记符号。
 * 4. 分组按**页面**（PK / 练习 / 结果页 / 调试），不按实现方式分组。
 */
@Composable
fun SimianV2AutomationScreen(onBack: () -> Unit) {
    // ---- PK 答题 ----
    var autoAnswerUnified by remember { mutableStateOf(SimianV2AutomationPrefs.autoAnswerUnified) }
    var firstDelay by remember { mutableStateOf(SettingsPrefs.readString(SimianV2AutomationPrefs.AUTO_ANSWER_DELAY, "3000")) }
    var submitInterval by remember { mutableStateOf(SettingsPrefs.readString(SimianV2AutomationPrefs.SUBMIT_INTERVAL, "800")) }
    var instantWaitPad by remember { mutableStateOf(SettingsPrefs.readString(PkInstantPrefs.WAIT_PAD_MS, "12000")) }
    // ---- 结果页：三动作已合并为一个「自动下一局」----
    var autoNextMatch by remember { mutableStateOf(SimianV2AutomationPrefs.autoNextMatch) }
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
                // 「自动提交画笔」+「搜题立即提交」已合并为「自动答题」
                SwitchWidget(
                    title = "自动答题",
                    description = "进入 PK 答题页后自动完成全部题目并交卷：把正确答案直接交给页面的 onRecognize，" +
                        "同时生成本地笔迹作为 pathPoints。首题不等待，画板就绪即交。",
                    checked = autoAnswerUnified,
                    onCheckedChange = { enabled ->
                        autoAnswerUnified = enabled
                        // 两个旧键同写，保证旧版本降级时行为一致
                        SettingsPrefs.writeBoolean(SimianV2AutomationPrefs.AUTO_ANSWER, enabled)
                        SettingsPrefs.writeBoolean(SimianV2AutomationPrefs.QUICK_SUBMIT, enabled)
                    },
                )
                TextFieldDialogWidget(
                    title = "每题间隔", value = submitInterval, placeholder = "单位毫秒，默认 800",
                    enabled = autoAnswerUnified,
                    keyboardType = KeyboardType.Number, filter = { value -> value.filter(Char::isDigit) },
                    onValueChange = { submitInterval = it; SettingsPrefs.writeString(SimianV2AutomationPrefs.SUBMIT_INTERVAL, it) },
                )
                TextFieldDialogWidget(
                    title = "等画板超时", value = instantWaitPad, placeholder = "单位毫秒，默认 12000",
                    enabled = autoAnswerUnified,
                    keyboardType = KeyboardType.Number, filter = { v -> v.filter(Char::isDigit) },
                    onValueChange = { instantWaitPad = it; SettingsPrefs.writeString(PkInstantPrefs.WAIT_PAD_MS, it) },
                )
                // 关闭「首题立即提交」时的兜底等待（自动答题开启时默认 0）
                TextFieldDialogWidget(
                    title = "首次等待", value = firstDelay, placeholder = "单位毫秒，默认 3000",
                    enabled = autoAnswerUnified,
                    keyboardType = KeyboardType.Number, filter = { value -> value.filter(Char::isDigit) },
                    onValueChange = { firstDelay = it; SettingsPrefs.writeString(SimianV2AutomationPrefs.AUTO_ANSWER_DELAY, it) },
                )
            }
        }
        // ============ 练习 ============
        item {
            SegmentedColumn(title = "练习") {
                SwitchWidget(
                    title = "一切答案为正确答案",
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
                // 「开心收下」「继续」「继续 PK」三动作已合并为一个「自动下一局」
                SwitchWidget(
                    title = "自动下一局",
                    description = "结果页出现后，按顺序自动点「开心收下」→「继续」→「继续 PK」，然后进入下一局。" +
                        "三个按钮在同一条链路上依次出现，少点一个就卡在半路，因此合并为一个开关。",
                    checked = autoNextMatch,
                    onCheckedChange = {
                        autoNextMatch = it
                        SettingsPrefs.writeBoolean(SimianV2AutomationPrefs.AUTO_NEXT_MATCH, it)
                    },
                )
            }
        }

        // ============ 调试 ============
        item {
            SegmentedColumn(title = "调试") {
                SwitchWidget(
                    title = "原生会话跟踪",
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