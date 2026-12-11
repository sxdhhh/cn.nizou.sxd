package cn.nizou.sxd.util

import android.content.Context
import cn.nizou.sxd.MODULE_PREFS_NAME
import cn.nizou.sxd.entities.AutoAnswerMode

private val currentContext by lazy { currentApplication() }

private val modulePrefs by lazy {
    currentContext.getSharedPreferences(MODULE_PREFS_NAME, Context.MODE_PRIVATE)
}

/**
 * 供 Compose 设置 UI 持久化写入（新增，读仍走上方各 object 的 getter）。
 *
 * 注意：调用方传入的 `key` 参数是 `res.KEY_XXX`，它本身**已经是** prefs 键字符串
 * （如 "always_true_answer"，来自 `getString(R.string.key_always_true_answer)`）。
 * 不要再套一层 `res.keyValue(key)` —— 那会用该值再去 getIdentifier 查同名资源，
 * 而资源名是 `key_always_true_answer`（值才是 always_true_answer），查不到返回 0，
 * getString(0) 抛 NotFoundException 导致点击子菜单闪退（真机已复现）。
 * 因此这里直接用 `key` 作为 prefs 键。
 */
object SettingsPrefs {
    fun readBoolean(res: StringRes, key: String, def: Boolean): Boolean =
        modulePrefs.getBoolean(key, def)

    fun writeBoolean(res: StringRes, key: String, value: Boolean) {
        modulePrefs.edit().putBoolean(key, value).apply()
    }

    fun readString(res: StringRes, key: String, def: String): String =
        modulePrefs.getString(key, def) ?: def

    fun writeString(res: StringRes, key: String, value: String) {
        modulePrefs.edit().putString(key, value).apply()
    }

    /** 无资源键版本（裸字符串键，如 custom_score_keypoint） */
    fun readString(key: String, def: String): String =
        modulePrefs.getString(key, def) ?: def

    fun readBoolean(key: String, def: Boolean): Boolean = modulePrefs.getBoolean(key, def)

    fun writeBoolean(key: String, value: Boolean) {
        modulePrefs.edit().putBoolean(key, value).apply()
    }

    fun writeString(key: String, value: String) {
        modulePrefs.edit().putString(key, value).apply()
    }

    fun readInt(key: String, def: Int): Int = modulePrefs.getInt(key, def)

    fun writeInt(key: String, value: Int) {
        modulePrefs.edit().putInt(key, value).apply()
    }
}

object Common {
    val alwaysTrue get() = modulePrefs.getBoolean(moduleStringRes.KEY_ALWAYS_TRUE_ANSWER, true)
    // 2026-08-29 合并：单一「无视名字限制」开关（原「双倍昵称长度」+「解除昵称字符限制」合并），
    // 默认开：昵称长度（GBK 字节 ≤16）与字符/格式限制全部放开。
    val ignoreNicknameRestriction
        get() = modulePrefs.getBoolean(moduleStringRes.KEY_IGNORE_NICKNAME_RESTRICTION, true)

}

object Practice {
    val autoHonor get() = modulePrefs.getBoolean(moduleStringRes.KEY_AUTO_HONOR, false)
    val autoPractice
        get() = !autoHonor && modulePrefs.getBoolean(
            moduleStringRes.KEY_AUTO_PRACTICE,
            true
        )
    val autoPracticeQuick
        get() = autoPractice && modulePrefs.getBoolean(
            moduleStringRes.KEY_AUTO_PRACTICE_QUICK,
            false
        )
    val autoPracticeCyclic
        get() = autoPractice && modulePrefs.getBoolean(
            moduleStringRes.KEY_AUTO_PRACTICE_CYCLIC,
            false
        )
    val autoPracticeCyclicInterval: Int
        get() {
            return kotlin.runCatching {
                Integer.parseInt(
                    modulePrefs.getString(
                        moduleStringRes.KEY_AUTO_PRACTICE_CYCLIC_INTERVAL,
                        ""
                    )!!
                )
            }.getOrElse {
                1500
            }
        }
}

object PK {
    val mode: AutoAnswerMode
        get() {
            val index = runCatching {
                Integer.parseInt(modulePrefs.getString(moduleStringRes.KEY_AUTO_ANSWER_CONFIG, "")!!)
            }.getOrElse { 0 }
            // 越界保护：prefs 里残留非法 index 时回退 DISABLE，避免注入/拦截抛异常
            return AutoAnswerMode.entries.getOrElse(index) { AutoAnswerMode.DISABLE }
        }
    val customJs get() = modulePrefs.getString(moduleStringRes.KEY_CUSTOM_ANSWER_CONFIG, "")!!
    val quickModeMustWin
        get() = mode == AutoAnswerMode.QUICK && modulePrefs.getBoolean(
            moduleStringRes.KEY_QUICK_MODE_MUST_WIN, false
        )
    val quickModeInterval: Int
        get() {
            return kotlin.runCatching {
                Integer.parseInt(modulePrefs.getString(moduleStringRes.KEY_QUICK_MODE_INTERVAL, "")!!)
            }.getOrElse { 200 }
        }

    /** 自定义结算时间（**毫秒**整数，如 100）。>0 时 QUICK/STANDARD 提交 costTime 直接用该值（毫秒）；0=按 interval 计算。 */
    val settleTime: Int
        get() = runCatching {
            modulePrefs.getString("pk_settle_time", "")!!.toInt()
        }.getOrDefault(10)

    /** 自定义结算时间**独立开关**：开启后任意 PK 模式（含停用/自定义）提交都用 [settleTime] 作为 costTime，不再要求选秒结算。 */
    val settleEnabled
        get() = modulePrefs.getBoolean(moduleStringRes.KEY_PK_SETTLE_ENABLED, false)
    val pkCyclic
        get() = mode in arrayOf(
            AutoAnswerMode.STANDARD,
            AutoAnswerMode.QUICK
        ) && modulePrefs.getBoolean(moduleStringRes.KEY_PK_CYCLIC, false)
    /** 去除排行榜展示动效（独立开关）：跳过 motivation-honor-roll 展示，不等同于循环PK。 */
    val skipRanking
        get() = modulePrefs.getBoolean(moduleStringRes.KEY_PK_SKIP_RANKING, false)
    val pkCyclicInterval: Int
        get() {
            return kotlin.runCatching {
                Integer.parseInt(modulePrefs.getString(moduleStringRes.KEY_PK_CYCLIC_INTERVAL, "")!!)
            }.getOrElse { 1500 }
        }

    /** 循环 PK 方案：0=发包（hook 改提交包全对，cyclic 只刷新进下一局）；1=模拟点击结果页「继续 PK」。 */
    val pkCyclicMode: Int
        get() = kotlin.runCatching {
            Integer.parseInt(modulePrefs.getString("pk_cyclic_mode", "1")!!)
        }.getOrElse { 1 }

    /**
     * H5 网页调试器（Eruda）—— 逆向系老叟同款。
     *
     * ★★ 2026-10-01：**默认改为 true**。
     *
     * 真机证据：prefs 里**从来没有** `h5_debug_console` 这个键，而
     * `SimianV2 eruda: switch=false` —— 也就是用户以为开了、实际一直是默认的 false。
     * 现在把它改成「默认开」：开关只在用户**显式关过**（键存在且为 false）时才关。
     */
    val h5DebugConsole
        get() = modulePrefs.getBoolean(moduleStringRes.KEY_H5_DEBUG_CONSOLE, true)

    /**
     * 一次性迁移：把「默认关」时代的旧语义纠正为「默认开」。
     *
     * 老版本默认 false，用户从未拨动过就不会有该键；
     * 现在默认 true，但如果用户**真的**手动关过（键存在=false），要尊重他的选择。
     * 所以这里不动用户已写的值，只在键缺失时写入 true（让设置页显示为「已开启」，与运行时一致）。
     */
    fun migrateH5DebugConsoleDefault() {
        runCatching {
            if (!modulePrefs.contains(moduleStringRes.KEY_H5_DEBUG_CONSOLE)) {
                modulePrefs.edit().putBoolean(moduleStringRes.KEY_H5_DEBUG_CONSOLE, true).apply()
                logI("migrate: h5_debug_console default -> true")
            }
        }.onFailure { logI("migrate h5_debug_console failed: ${it.message}") }
    }
}

/** SimianV2 automation keeps quick answer and each result-page action independently configurable. */
object SimianV2AutomationPrefs {
    const val QUICK_ANSWER = "simianv2_quick_answer"
    const val AUTO_ANSWER = "simianv2_auto_answer"
    const val AUTO_ANSWER_DELAY = "simianv2_auto_answer_delay"
    const val SUBMIT_INTERVAL = "simianv2_submit_interval"
    const val RETRY_MAX = "simianv2_retry_max"
    const val RETRY_DELAY = "simianv2_retry_delay"
    const val QUICK_SUBMIT = "simianv2_quick_submit"
    const val QUICK_DELAY = "simianv2_quick_delay"
    const val HAPPY_ACCEPT = "simianv2_happy_accept"
    const val CONTINUE = "simianv2_continue"
    const val CONTINUE_PK = "simianv2_continue_pk"
    val quickAnswer get() = modulePrefs.getBoolean(QUICK_ANSWER, false)
    val autoAnswer get() = modulePrefs.getBoolean(AUTO_ANSWER, false)
    val autoAnswerDelay get() = modulePrefs.getString(AUTO_ANSWER_DELAY, "9500")?.toLongOrNull()?.coerceAtLeast(0L) ?: 9500L
    val submitInterval get() = modulePrefs.getString(SUBMIT_INTERVAL, "20")?.toLongOrNull()?.coerceAtLeast(0L) ?: 20L
    val retryMax get() = modulePrefs.getInt(RETRY_MAX, 10)
    val retryDelay get() = modulePrefs.getString(RETRY_DELAY, "20")?.toLongOrNull()?.coerceAtLeast(0L) ?: 20L
    val quickSubmit get() = modulePrefs.getBoolean(QUICK_SUBMIT, false)
    val quickDelay get() = modulePrefs.getString(QUICK_DELAY, "600")?.toLongOrNull()?.coerceAtLeast(0L) ?: 600L
    // ---- 结果页：三个动作合并为「自动下一局」（2026-12-11） ----
    //
    // 用户要求「把结果页的三个功能合并为一个自动下一局」。
    //
    // 旧语义是三个独立开关（开心收下 / 继续 / 继续 PK），实测这三位永远
    // 在同一个结果页上**按顺序**出现：不点「开心收下」就出不来「继续」，
    // 不点「继续」就到不了下一局。所以拆成三个开关除了增加理解成本，
    // 没有任何实际自由度 —— 少开一个就卡在半路。
    //
    // 新语义：一个 [AUTO_NEXT_MATCH] 控制整条链，内部按顺序走三次点击。
    // 三个旧键保留为**兼容读取**（老用户开过任一个 → 视为开启），
    // 但不再写入；下次保存时会把统一的新键写实。
    const val AUTO_NEXT_MATCH = "simianv2_auto_next_match"

    /**
     * 自动下一局：结果页出现后，按「开心收下 → 继续 → 继续PK」顺序自动点完，进入下一局。
     *
     * 兼容旧键：`simianv2_happy_accept` / `simianv2_continue` / `simianv2_continue_pk`
     * 任一为 true 时，视为开启（老用户不会因为升级而突然失效）。
     */
    val autoNextMatch: Boolean
        get() {
            if (modulePrefs.contains(AUTO_NEXT_MATCH)) {
                return modulePrefs.getBoolean(AUTO_NEXT_MATCH, false)
            }
            // 新键从未写过 → 迁移判定：老用户开过任一旧开关就继承为开启
            val legacy = modulePrefs.getBoolean(HAPPY_ACCEPT, false) ||
                modulePrefs.getBoolean(CONTINUE, false) ||
                modulePrefs.getBoolean(CONTINUE_PK, false)
            return legacy
        }

    @Deprecated("合并进 autoNextMatch", ReplaceWith("autoNextMatch"))
    val autoHappyAccept get() = autoNextMatch

    @Deprecated("合并进 autoNextMatch", ReplaceWith("autoNextMatch"))
    val autoContinue get() = autoNextMatch

    @Deprecated("合并进 autoNextMatch", ReplaceWith("autoNextMatch"))
    val autoContinuePk get() = autoNextMatch
    // ---- PK 答题：两个开关合并为「自动答题」（2026-12-11） ----
    //
    // 用户要求「把 pk 答题的自动提交画笔和搜题立即提交合并成自动答题」。
    //
    // 旧语义：`AUTO_ANSWER`（自动提交画笔）+ `QUICK_SUBMIT`（首题立即提交）。
    // 实测两者是同一条链路的两个微调点：
    //   · 不开 AUTO_ANSWER → 压根不交卷；
    //   · 开了但不开 QUICK_SUBMIT → 进页后硬等 firstDelay 才交。
    // 而 H5AutoAnswer 本身已经是「一次交全包」，首题等待只是它内部的一个延迟参数。
    // 拆成两个开关会让人误以为要同时开两个 —— 少开一个就表现为「不工作」。
    //
    // 新语义：一个 [AUTO_ANSWER] 控制全部；`QUICK_SUBMIT` 降级为它的内部默认
    // （开着=首题不等待，关着=走 firstDelay）。旧键继续兼容读取。
    const val AUTO_ANSWER_UNIFIED = "simianv2_auto_answer"   // 就是原 AUTO_ANSWER，复用同一键避免迁移

    /**
     * 自动答题：进 PK 答题页后由页面内判题链自动交卷（含首题立即提交）。
     *
     * 兼容：`simianv2_auto_answer` / `simianv2_quick_submit` 任一为 true 即开启，
     * 且「自定义答案 / 自定义标题 / 自定义题数」也会强制开启（那三项必须有
     * 自动交卷才能落地，否则设了也不生效）。
     */
    val autoAnswerUnified: Boolean
        get() = autoAnswer || quickSubmit || linkedCustomAnswer

    /** 首题是否跳过固定等待（跟随「自动答题」：开启时不额外等）。 */
    val skipFirstDelay: Boolean
        get() = quickSubmit || !autoAnswer

    /** Custom answer, custom title, and custom question-count modes require recognition replacement and stroke submission together. */
    val linkedCustomAnswer get() = Simian.modifyAnswer || Simian.customTitleEnabled || Simian.customQuestionCount > 0

    @Deprecated("合并进 autoAnswerUnified", ReplaceWith("autoAnswerUnified"))
    val effectiveQuickAnswer get() = autoAnswerUnified

    @Deprecated("合并进 autoAnswerUnified", ReplaceWith("autoAnswerUnified"))
    val effectiveAutoStroke get() = autoAnswerUnified
}
/**
 * AutoPK 原生链路（PkNativeSession / RetrofitHook 捕获）开关。默认开。
 */
object PkNativePrefs {
    const val ENABLED = "pk_native_enabled"
    val enabled get() = modulePrefs.getBoolean(ENABLED, true)
}

/**
 * 秒结算（H5 侧链路）。
 *
 * 目标：进 PK 后**不用手点、不用等开场动画**，由页面内判题链直接交卷。
 *
 * | 键 | 默认 | 说明 |
 * |---|---|---|
 * | [ENABLED] | false | 秒结算总开关（H5 侧注入链路） |
 * | [INTERVAL] | 0 | 题与题之间的间隔（毫秒）。0 = 连发 |
 * | [SKIP_READY] | true | 跳过 READY/GO 开场动画等待 |
 * | [AUTO_NEW_MATCH] | true | 自动识别新对局（match 响应出现新 pkIdStr 即视为新局） |
 * | [WAIT_PAD_MS] | 12000 | 等画板就绪的最长时间（超时也尝试提交） |
 * | [CAPTURE_OPPONENT] | true | 解析对手昵称 + 头像 |
 */
object PkInstantPrefs {
    const val ENABLED = "pk_instant_enabled"
    const val INTERVAL = "pk_instant_interval"
    const val SKIP_READY = "pk_instant_skip_ready"
    const val AUTO_NEW_MATCH = "pk_instant_auto_new_match"
    const val WAIT_PAD_MS = "pk_instant_wait_pad_ms"
    const val CAPTURE_OPPONENT = "pk_instant_capture_opponent"

    val enabled get() = modulePrefs.getBoolean(ENABLED, false)
    val interval get() = modulePrefs.getString(INTERVAL, "0")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
    val skipReady get() = modulePrefs.getBoolean(SKIP_READY, true)
    val autoNewMatch get() = modulePrefs.getBoolean(AUTO_NEW_MATCH, true)
    val waitPadMs get() = modulePrefs.getString(WAIT_PAD_MS, "12000")?.toLongOrNull()?.coerceAtLeast(0L) ?: 12000L
    val captureOpponent get() = modulePrefs.getBoolean(CAPTURE_OPPONENT, true)
}

/**
 * **练习页自动化**。
 *
 * 练习与 PK 是两条不同链路：
 *  - PK 走 H5（`leo-web-oral-pk`），判题链见 [H5AutoAnswer]；
 *  - 练习走 H5（`leo-web-math-exercise/animation-oral.html`，Vue 2.7），
 *    提交是 `PUT /leo-math/android/exams/v2/{examId}`。
 *    宿主原生 `QuickExercisePresenter` 在 3.140+ **已被移除**
 *    （`PracticeHook` 会打 `QuickExercisePresenter not found in host, skip`），
 *    所以练习自动化只能在 H5 侧做。
 *
 * 「自动提交画笔」= 由页面内判题链自动交卷；
 * 「一切答案为正确答案」= 直接把正确答案交给页面的 `onRecognize`。
 *
 * | 键 | 默认 | 说明 |
 * |---|---|---|
 * | [AUTO_STROKE] | false | 自动提交画笔 |
 * | [ALWAYS_TRUE] | false | 一切答案为正确答案 |
 * | [INTERVAL] | 1500 | 每题之间的间隔（毫秒）——太快服务端会判无效 |
 */
object PracticeAutoPrefs {
    const val AUTO_STROKE = "practice_auto_stroke"
    const val ALWAYS_TRUE = "practice_always_true"
    const val INTERVAL = "practice_auto_interval"

    val autoStroke get() = modulePrefs.getBoolean(AUTO_STROKE, false)
    val alwaysTrue get() = modulePrefs.getBoolean(ALWAYS_TRUE, false)
    val interval get() = modulePrefs.getString(INTERVAL, "1500")?.toLongOrNull()?.coerceAtLeast(0L) ?: 1500L
}

object Debug {
    val debug
        get() = modulePrefs.getBoolean(moduleStringRes.KEY_DEBUG, false)
}

/**
 * 抓包 / 改包开关（RetrofitHook 通用 Interceptor 用）。
 * - [capture]：抓包开关（默认关），开启后把经过该 Retrofit 的请求/响应写入 LogBuffer（可选写文件）。
 * - [rewrite]：改包开关（默认关），按 [rules] JSON 规则改请求 query/body；失败安全回落放行原请求。
 * - [writeFile]：是否把抓包日志追加写 externalCacheDir/packet_capture.log。
 * - [rules]：规则 JSON 数组，示例见 util/PacketTool.kt 头部注释。
 */
object Packet {
    val capture get() = modulePrefs.getBoolean(moduleStringRes.KEY_PACKET_CAPTURE, false)
    val rewrite get() = modulePrefs.getBoolean(moduleStringRes.KEY_PACKET_REWRITE, false)
    val writeFile get() = modulePrefs.getBoolean(moduleStringRes.KEY_PACKET_WRITE_FILE, false)
    val rules get() = modulePrefs.getString(moduleStringRes.KEY_REWRITE_RULES, "[]")!!
}

/**
 * Simian 改题目/改答案/口算答案/VIP。UI 开关由 ui-copier 用 SettingsPrefs 写入同一批键。
 */
object Simian {
    /** 改答案：EncryptResult 多题模式（所有题 answers[0]）改自定义答案 */
    val modifyAnswer get() = modulePrefs.getBoolean(moduleStringRes.KEY_MODIFY_ANSWER, false)

    /** 改题目：手动开关或「单题改题目+答案」模式均启用题目改写。 */
    val modifyTitle get() = modulePrefs.getBoolean(moduleStringRes.KEY_MODIFY_TITLE, false)
    val customTitleEnabled get() = modifyTitle || mode == 1

    /** 模式：0=多题改答案，1=单题改题目+答案 */
    val mode: Int
        get() {
            return runCatching {
                Integer.parseInt(modulePrefs.getString(moduleStringRes.KEY_SIMIAN_MODE, "")!!)
            }.getOrElse { 0 }
        }

    /** 自定义答案（口算答案，EncryptResult 与 recognize 共用），默认 "1" */
    val answers get() = modulePrefs.getString(moduleStringRes.KEY_CUSTOM_ANSWERS, "1")!!

    /** 单题模式的题目内容，默认 "78+13=\\square"（Kotlin 里 \\ = 一个反斜杠，存进去是 78+13=\square） */
    val title get() = modulePrefs.getString(moduleStringRes.KEY_CUSTOM_TITLE, "78+13=\\square")!!

    /** 口算练习 QuestionVO.getAnswers 自定义答案，默认 "1" */
    val practiceAnswer get() = modulePrefs.getString(moduleStringRes.KEY_PRACTICE_ANSWER, "1")!!

    /** 自定义题目数量：>0 时把 EncryptResult 题目裁剪/扩展为 N 题（改题目模式下 N 题都显示自定义题目）；0=不限制。 */
    val customQuestionCount: Int
        get() = runCatching {
            Integer.parseInt(modulePrefs.getString(moduleStringRes.KEY_CUSTOM_QUESTION_COUNT, "")!!)
        }.getOrElse { 0 }

    /** Number of rewritten questions that require one SimianV2 stroke submission each. */
    val strokeSubmissionCount: Int
        get() = when {
            customTitleEnabled -> customQuestionCount.coerceAtLeast(1)
            modifyAnswer && customQuestionCount > 0 -> customQuestionCount
            else -> 1
        }

    /**
     * 自定义正确题数（自定义分数新方案，0=全对）。
     * WebViewHook.hookDataEncrypt 按此值写提交包 status/correctCnt：>0 时前 N 题对、其余错。
     */
    val customCorrectCount: Int
        get() = runCatching {
            Integer.parseInt(modulePrefs.getString("custom_correct_count", "")!!)
        }.getOrElse { 0 }

    /** 解锁 VIP */
    val vip get() = modulePrefs.getBoolean(moduleStringRes.KEY_VIP, false)
}

/**
 * 自定义分数（CustomScoreScreen）。
 * - 刷分模式（mode=0）：增量提交获得经验（现状，服务端单次 obtainExp 有上限 ~200）。
 * - 真自定义分数（mode=1）：一次提交多条 todayExercises 把分数直接顶到目标值（拆条绕过单次上限）。
 */
object Score {
    /** 分数模式：0=刷分（增量），1=真自定义分数（一次设置目标） */
    val mode: Int
        get() = runCatching {
            modulePrefs.getString("custom_score_mode", "")!!.toInt()
        }.getOrElse { 0 }

    /** 真自定义分数：目标分数（设置后 curWeekScore 一次到位） */
    val target: Int
        get() = runCatching {
            modulePrefs.getString("custom_score_target", "")!!.toInt()
        }.getOrElse { 0 }

    /** 真自定义分数：单条 todayExercises 的 obtainExp 上限（服务端单条上限，默认 200） */
    val perItem: Int
        get() = runCatching {
            modulePrefs.getString("custom_score_per_item", "")!!.toInt()
        }.getOrElse { 200 }
}