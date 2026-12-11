package cn.nizou.sxd.hook

import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import cn.nizou.sxd.util.Simian
import cn.nizou.sxd.util.SimianV2AutomationPrefs
import cn.nizou.sxd.util.PkInstantPrefs
import cn.nizou.sxd.util.PracticeAutoPrefs
import cn.nizou.sxd.util.H5AutoAnswer
import cn.nizou.sxd.util.H5Clicker
import cn.nizou.sxd.util.logI
import org.json.JSONArray

/**
 * SimianV2 页面自动化（笔画提交 / 结算页点击）。
 *
 * ## ★★ 2026-10-01 重写：按 SimianV2 原实现「抄」画板获取方式
 *
 * ### 为什么重写
 *
 * 上一版用「遍历 Vue 组件树找 setupState.pad」，真机实测**永远 finding-pad 失败**
 * （`walk[0].stKeys=[]`、所有层 `hasPad=false`）—— 该页面是离线 SPA，
 * 画板不是放在某个组件的 setupState 上，**扫树这条路根本不成立**。
 *
 * ### SimianV2（`com.log.simianv2`，设备实测可用）的真实做法
 *
 * 反编译 `classes.dex` 拿到的原文：
 *
 * ```js
 * window.__strokeSubmitStatus = { status: 'loading-module', pointCount: points.length };
 * System.import('https://leo.fbcontent.cn/bh5/leo-web-oral-pk/assets/index-legacy.DMgv2yXx.js')
 *   .then(module => {
 *       const store = module.d?.();
 *       const pad = store?.pad?.value ?? store?.pad;
 *       if (!pad) throw new Error('...');
 *       pad._data = [{ points, penColor:'#000', minWidth:3, maxWidth:3,
 *                      velocityFilterWeight:0.7, compositeOperation:'source-over' }];
 *       pad.dispatchEvent(new CustomEvent('endStroke', { detail:{ synthetic:true } }));
 *       window.__strokeSubmitStatus.status = 'submitted';
 *   })
 *   .catch(error => { window.__strokeSubmitStatus.status='failed';
 *                     window.__strokeSubmitStatus.error = String(error); });
 * ```
 *
 * 即：**动态 import 画板所在模块 → 调 `d()` 拿 store → `store.pad` 就是画板**，
 * 不需要遍历组件树。设备上该模块是 `useRecognizeBoard-legacy.<hash>.js`
 * （导出 `{pad, recognizeConfig, onRecognize, ...}`，与 `store.pad` 对应）。
 *
 * ### 本实现（不硬编码 hash）
 *
 * SimianV2 把 `index-legacy.DMgv2yXx.js` 这个 **hash 写死了**，官方每次发版都会变
 * （同一份 `pk.html` 里 20 多个 hash 各不相同）——写死必然过期。
 * 这里改成**自适应**，依次尝试：
 *
 *  1. 扫 `System.entries()` / `performance.getEntriesByType('resource')` 里所有
 *     `leo-web-oral-pk/assets/` 下的 `.js` 模块，逐个 `System.import` 后取 `d().pad`（不传 hash）；
 *  2. 若拿不到，再退**遍历 Vue 组件树**（旧逻辑保留作兜底，某些页面确实只有这条路）；
 *  3. 两条都失败才报 failed，并把诊断写进 `window.__strokeSubmitStatus`。
 */
internal object SimianV2PkAutomation {
    private enum class Task { STROKE, HAPPY, CONTINUE, CONTINUE_PK }
    private val handler = Handler(Looper.getMainLooper())
    private val tasks = mutableMapOf<Task, Runnable>()
    private data class StrokeSession(val webView: WebView, val tasks: MutableSet<Runnable> = linkedSetOf())
    private var strokeSession: StrokeSession? = null

    /** 与 SimianV2 同一组笔画点（左下角竖线，识别为「1」，任何答案模式都能命中）。 */
    private val points = listOf(
        PointF(146.8571f, 498.5714f), PointF(146.8571f, 516.2858f), PointF(146.8571f, 544.4261f),
        PointF(148f, 561.7143f), PointF(148f, 584f), PointF(148f, 610.8572f), PointF(148f, 627.7143f),
        PointF(149.7143f, 652.2858f), PointF(151.4286f, 668f), PointF(153.1429f, 675.7143f),
        PointF(156.8571f, 684.5715f)
    )

    /** 一次可取消的提交会话：拥有当前答题页的全部延迟提交任务。 */
    fun scheduleStroke(webView: WebView, firstDelay: Long) {
        strokeSession?.let { active -> cancelStrokeSession(active.webView, "replaced by a new exercise page") }

        // ★★ 2026-10-16【重要修正】这里**无条件**走 v3 提交链（H5AutoAnswer）。
        //
        // 曾经写成 `if (PkInstantPrefs.enabled) scheduleInstant(...) else 旧逐题脚本`，
        // 结果真机上 `pk_instant_enabled=false` → 每次都走**旧脚本**：它只往 pad._data 塞
        // 一组固定点 + 派发合成 `endStroke`，然后**自己**把
        // `window.__strokeSubmitStatus.status` 写成 `'submitted'` ——
        // 那是**假成功**：页面根本没走 recognize → onRecognize → 提交链，
        // 所以判完不跳转结算页（真机日志 `status:"submitted"` 却停在答题页）。
        //
        // 现在不再有「秒结算」与「自动提交画笔」两条路：只有一条正确的路。
        scheduleInstant(webView)
    }

    /**
     * **提交提交链**：识别新对局 → 等 store/pad 就绪 → 把整包答案交上去。
     *
     * ## 与「自动提交笔画」的区别
     *
     * 常规模式（[scheduleStroke]）是**按题滚**：每题等固定延迟后提一次，
     * 提 N 次（N = 题目数）。它有两个问题：
     *  1. 每题的间隔加起来就是整局耗时（10 题 × 9.5s ≈ 95s）；
     *  2. 每次提交都要重新找画板（见 [candidateUrls] 的 KDoc）。
     *
     * 秒结算则是：**一次 JS 调用把全部题目的答案灌进去，然后立刻触发交卷**。
     *
     * ## 流程
     *
     * ```
     * 1. 等画板就绪（最长 PkInstantPrefs.waitPadMs，默认 12s）
     *      —— 画板是懒创建的（initWritingPad 之后才有值），太早找不到
     * 2. 把答案写进画板的 store（recognizeConfig.answers）
     * 3. 逐题 payload：pad._data = [笔画] → dispatchEvent('endStroke')
     *    （间隔 = PkInstantPrefs.intervalMs，默认 0 = 连发）
     * 4. 全部推完后等结算页出现
     * ```
     *
     * ## 为什么不在 Kotlin 侧直接打提交接口
     *
     * PK 提交体（`pkIdStr` / `questions[].script` …）由 **H5** 组装，
     * 且宿主对它做了编码/签名；Kotlin 侧硬造 body 与「绕过校验」没区别，
     * 而且版本一变字段就废。所以这里仍然走**页面内**的提交链，
     * 只是把它并发/压缩到最短时间。
     */
    private fun scheduleInstant(webView: WebView) {
        val seq = PkNativeSession.matchSeq
        val n = PkNativeSession.nativeQuestionCount
        // 2026-12-11 修正：total 决定「交几题」，不能瞎猜。
        //
        // 旧逻辑 `if (n > 0) n else Simian.strokeSubmissionCount`，而
        // `strokeSubmissionCount` 在「未自定义题数」时恒为 1 —— 于是每局只交 1 题，
        // 10 题的卷子永远交不完，表现为「自动答题不工作」。
        //
        // 而 `n`（PkNativeSession.nativeQuestionCount）依赖宿主网络层捕获，
        // 实测 H5 的 PK 请求**不经过宿主 okhttp** → 恒为 0。
        //
        // 新语义：
        //   · 用户**显式**设了自定义题数 → 用那个值（他确实要限制）
        //   · 否则传 **0** → 脚本自己持续交到页面不再推进为止（最稳）
        //
        // 0 不是「交 0 题」，而是「不限」—— 见 H5AutoAnswer 的 want/want=INF 分支。
        val userCustom = Simian.strokeSubmissionCount
        val total = if (n > 0) n else (if (userCustom > 1) userCustom else 0)
        val interval = PkInstantPrefs.interval
        val waitPad = PkInstantPrefs.waitPadMs
        logI("秒结算: 开始（matchSeq=$seq questions=${if (total > 0) total else "全部(自动)"} " +
            "interval=${interval}ms waitPad=${waitPad}ms native=$n custom=$userCustom " +
            "skipReady=${PkInstantPrefs.skipReady} opponent=${PkNativeSession.currentOpponent ?: "?"}）")
        val session = StrokeSession(webView)
        strokeSession = session
        lateinit var task: Runnable
        task = Runnable {
            if (strokeSession !== session || !session.tasks.remove(task)) return@Runnable
            if (!webView.isAttachedToWindow) {
                logI("秒结算取消: WebView 已离开窗口")
                return@Runnable
            }
            submitInstant(webView, total, seq, waitPad, interval)
            if (session.tasks.isEmpty() && strokeSession === session) strokeSession = null
        }
        session.tasks += task
        // 首次给一小段固定延迟让页面自己的初始化跑完（太早连 store 都还没建）
        handler.postDelayed(task, FIRST_INSTANT_DELAY_MS)
    }

    /**
     * 在页面里执行秒结算：轮询等画板 → 写答案 → 连发全部笔画。
     *
     * 整段用一个 IIFE 完成，**不反复来回 evaluateJavascript**（每次跨语言调用都有开销，
     * 且中间态可能被页面自己的 SPA 路由打断）。
     */
    private fun submitInstant(webView: WebView, total: Int, seq: Long, waitPadMs: Long, intervalMs: Long) {
        // ★★ 2026-10-16 换实现：不再「找画板 → 塞 _data → dispatchEvent」。
        //
        // 旧实现在真机上**必然失败**（日志 finding-pad / candidates=41，
        // 练习页 System.import unavailable），原因是画板实例在闭包里、且懒创建。
        //
        // 新实现直接**劫持判题回调**：拿到 store 后调 store.onRecognize(payload)，
        // payload 里 answer 恒 1、recognizeResult 用题目自带正确答案 ——
        // 判对不依赖笔迹、提交不依赖画板。详见 [H5AutoAnswer] 的 KDoc。
        // ★★ 2026-10-16：`correctAnswer` 一律留空 —— 让脚本**每题**从页面自己的
        // `recognizeConfig.answers[0]` 取真实答案。
        //
        // 曾经传 `Simian.answers`（用户的「自定义答案」，默认 "1"）：
        //   - 会把真实答案覆盖成 "1"；
        //   - 页面判对是 `answers.includes(recognizeResult)`，真实答案是 ["42"] 时
        //     `includes("1")` 为假 → 判错 → 不结算。
        // 现在由脚本自取，不再有覆盖问题。
        // pointCount = 0 表示「不限」：脚本会一直交到页面自己不再推进（见 want=INF 分支）。
        val script = H5AutoAnswer.script(
            correctAnswer = "",
            pointCount = total.coerceAtLeast(0),
            intervalMs = intervalMs,
            waitPadMs = waitPadMs,
        )
        webView.post {
            if (!webView.isAttachedToWindow) {
                logI("秒提交: WebView 已离开窗口，放弃")
                return@post
            }
            webView.evaluateJavascript(script) { r ->
                logI("秒提交: 注入结果 $r")
            }
            // 分两次回读状态（页面内是异步扫描 + 交卷）
            handler.postDelayed({
                webView.evaluateJavascript(H5AutoAnswer.STATUS_SCRIPT) { r ->
                    logI("秒提交: 状态(1.2s) $r")
                }
            }, 1200L)
            handler.postDelayed({
                webView.evaluateJavascript(H5AutoAnswer.STATUS_SCRIPT) { r ->
                    logI("秒提交: 终态 $r")
                }
            }, 4000L)
        }
    }
    /**
     * **练习页**自动作答（2026-10-16 新增）。
     *
     * ## 与 PK 的区别（真机日志实证）
     *
     * 练习页 `leo-web-math-exercise/animation-oral.html` 是 **Vue 2.7 + 传统打包**：
     *  - **没有 `System.import`** → PK 那套「import 候选模块找画板」必失败
     *    （真机日志：`System.import unavailable and vue-tree miss`）；
     *  - 画板模块 `animation-oral_<hash>.js` **内联**在同一个 bundle 里；
     *  - 判题链与 PK **同源**：`endStroke → cc() → 原生桥 → pc(t) → onRecognize`，
     *    判对同样是 `recognizeConfig.answers.includes(recognizeResult)`。
     *
     * 所以练习页直接复用 [H5AutoAnswer]（它用「扫 Vue 实例 + 包装 $addFrog」拿 store，
     * 不依赖 `System.import`）。
     *
     * ## 为什么必须走 H5 而不是宿主的 QuickExercisePresenter
     *
     * 记忆与真机都确认：3.140+ 宿主的 `QuickExercisePresenter` **已被移除**
     * （`PracticeHook` 会打 `QuickExercisePresenter not found in host, skip`）。
     * 所以练习页的自动化只能在 H5 侧做。
     *
     * @param intervalMs 题与题之间的间隔（练习有服务端节流，不能太快）
     */
    fun schedulePracticeStroke(webView: WebView, intervalMs: Long) {
        strokeSession?.let { active -> cancelStrokeSession(active.webView, "replaced by a new practice page") }
        val session = StrokeSession(webView)
        strokeSession = session
        val total = Simian.strokeSubmissionCount.coerceAtLeast(1)
        val gap = intervalMs.coerceAtLeast(300L)   // 练习下限 300ms（服务端要求每题 ≥0.3s）
        logI("练习页自动化: 开始（题数=$total 间隔=${gap}ms alwaysTrue=${PracticeAutoPrefs.alwaysTrue}）")
        lateinit var task: Runnable
        task = Runnable {
            if (strokeSession !== session || !session.tasks.remove(task)) return@Runnable
            if (!webView.isAttachedToWindow) {
                logI("练习页自动化取消: WebView 已离开窗口")
                return@Runnable
            }
            val script = H5AutoAnswer.script(
                correctAnswer = "",
                pointCount = 0,
                intervalMs = gap,
                waitPadMs = 12_000L,
            )
            webView.post {
                webView.evaluateJavascript(script) { r -> logI("练习页自动化: 注入结果 $r") }
                handler.postDelayed({
                    webView.evaluateJavascript(H5AutoAnswer.STATUS_SCRIPT) { r ->
                        logI("练习页自动化: 状态 $r")
                    }
                }, 2500L)
            }
            if (session.tasks.isEmpty() && strokeSession === session) strokeSession = null
        }
        session.tasks += task
        handler.postDelayed(task, 800L)   // 等练习页自己的组件挂载完
    }

    /** 取消该 WebView 上全部待执行的笔画任务。 */
    fun cancelStrokeSession(webView: WebView, reason: String) {
        val session = strokeSession ?: return
        if (session.webView !== webView) return
        session.tasks.forEach(handler::removeCallbacks)
        val cancelled = session.tasks.size
        session.tasks.clear()
        strokeSession = null
        if (cancelled > 0) logI("SimianV2 stroke session cancelled: $cancelled ($reason)")
    }


    fun clickHappyAccept(webView: WebView, delay: Long = 3000L) =
        schedule(Task.HAPPY, webView, delay, "开心收下") { click(webView, "开心收下") }

    fun clickContinue(webView: WebView, delay: Long = 500L) =
        schedule(Task.CONTINUE, webView, delay, "继续") { click(webView, "继续") }

    fun clickContinuePk(webView: WebView, delay: Long = 2000L) =
        schedule(Task.CONTINUE_PK, webView, delay, "继续PK") { click(webView, "继续PK") }

    private fun schedule(kind: Task, webView: WebView, delay: Long, label: String, action: () -> Unit) {
        tasks.remove(kind)?.let(handler::removeCallbacks)
        lateinit var task: Runnable
        task = Runnable {
            if (tasks[kind] !== task) return@Runnable
            tasks.remove(kind)
            if (!webView.isAttachedToWindow) {
                logI("SimianV2 $label cancelled: WebView detached")
                return@Runnable
            }
            runCatching(action).onFailure { error -> logI("SimianV2 $label failed: " + error.message) }
        }
        tasks[kind] = task
        handler.postDelayed(task, delay.coerceAtLeast(0L))
    }

    /**
     * 点击页面上的主操作按钮（**版本无关**）。
     *
     * ## 2026-12-11 重写
     *
     * 旧实现是 `textOf(e) === label`（**逐字全等**）—— 文案一改就静默失效。
     * 而「继续PK」这类文案是运营可改的，甚至可能带空格/角标/拆成多个 span。
     *
     * 现在交给 [H5Clicker] 做四层匹配（全等 → 包含 → 词元 → 语义兜底），
     * 并用「可见 + 可点 + 尺寸 + 位置」这类**结构性特征**代替精确类名。
     */
    private fun click(webView: WebView, label: String) {
        // 根据 label 选对应的多策略脚本；未知 label 也走通用语义兜底
        val script = when {
            label.contains("继续PK") || label.contains("下一局") -> H5Clicker.continuePk()
            label.contains("开心收下") || label.contains("收下") -> H5Clicker.happyAccept()
            label.contains("继续") -> H5Clicker.continueRank()
            else -> H5Clicker.script(listOf(label))
        }
        evaluate(webView, script, "点击" + label)
        // 点完回读一次状态，便于真机核对到底命中哪一层
        handler.postDelayed({
            if (webView.isAttachedToWindow) {
                webView.evaluateJavascript(H5Clicker.STATUS_SCRIPT) { r ->
                    logI("SimianV2 点击状态(" + label + "): " + r)
                }
            }
        }, 900L)
    }

    private fun evaluate(webView: WebView, script: String, action: String) = webView.post {
        if (!webView.isAttachedToWindow) {
            logI("SimianV2 $action failed: WebView detached")
            return@post
        }
        webView.evaluateJavascript(script) { result -> logI("SimianV2 $action result: " + result) }
    }
/**
     * 重试最小间隔。配置值比它小也按它走 —— 每次重试都会在页面里跑一遍
     * 「候选模块 import」，间隔太小会把页面 JS 线程打爆（真机已验证会把 PK 页打回主页）。
     */
    private val MIN_RETRY_DELAY_MS = 1500L

    /**
     * 全局重试上限（不受 `simianv2_retry_max` 配置影响）。
     *
     * ## 为什么从 6 提到 20（2026-10-16）
     *
     * 旧值 6 是在「每次重试都全量 import 候选」的前提下定的 —— 那时重试必须极少。
     * 现在重试路径分两种，成本天差地别：
     *
     *  - **cache 分支**（已有 `PAD_CACHE.moduleUrl`）：只 `import` **1 个**模块 + 重查 pad，
     *    几乎无成本 → 可以多试几次，等画板懒创建完成；
     *  - **扫描分支**：按名排序后最多 6 个候选，且跨刷新护栏（`GUARD_MAX_SCANS=6`）兜底。
     *
     * 画板是 `initWritingPad(canvas)` 之后才有值的 `ref`，页面刚加载完常常还是 null。
     * 20 × 1.5s ≈ 30 秒窗口，足够等它挂上；真出问题也有护栏叫停。
     */
    private val MAX_TOTAL_ATTEMPTS = 20

/** 秒结算的首次等待 —— 让页面自己的 store 建起来。
     *
     * 不能是 0：进页瞬间 `useRecognizeBoard` 的模块可能还没被 `System.import`，
     * 连 `window.__aa_padCache` 都是空的。600ms 是「等页面起来但还不浪费一秒」的折中。
     */
    private val FIRST_INSTANT_DELAY_MS = 600L

    /** 在主线程延迟执行（供外部模块调用，避免各自 new Handler）。 */
    fun postDelayedToMain(delayMs: Long, block: () -> Unit) {
        handler.postDelayed({ runCatching { block() } }, delayMs.coerceAtLeast(0L))
    }
}