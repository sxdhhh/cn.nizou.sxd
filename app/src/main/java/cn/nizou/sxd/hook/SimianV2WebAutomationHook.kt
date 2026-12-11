package cn.nizou.sxd.hook

import android.webkit.WebView
import cn.nizou.sxd.util.PageUrl
import cn.nizou.sxd.util.PkInstantPrefs
import cn.nizou.sxd.util.PracticeAutoPrefs
import cn.nizou.sxd.util.Simian
import cn.nizou.sxd.util.SimianV2AutomationPrefs
import cn.nizou.sxd.util.logI
import io.github.libxposed.api.XposedInterface

/**
 * SimianV2 页面自动化（不依赖宿主 BaseWebApp，只按 URL 路由）。
 *
 * ## ★★ 2026-10-16【结论】提交画笔的落点在**页面内**，不在网络层
 *
 * 曾经试过两条「绕过页面」的路，都已被真机证据否证：
 *
 * | 路 | 否证证据 |
 * |---|---|
 * | 在 okhttp 拦截器改提交体 | 抓包里 PK / 练习请求 **0 条**（其它主域 1200+ 条）—— H5 的请求跑在 WebView 自己的网络栈里，**够不着** |
 * | 模块自己发 HTTP 包 | 出题成功但提交恒 400（缺页面会话上下文），且真机「一局扣另一局」 |
 *
 * 正解是**页面内部**的官方判题链（逐行读 `useRecognizeBoard-legacy` 确认）：
 *
 * ```js
 * // 抬笔 → 取笔画 → 调原生识别 → 700ms 去抖 → 交结果给 onRecognize
 * at()  : i = pad.toData(); r = 笔画; G.value = r;  s = await nt()
 * nt()  : f("recognize", { strokes, expectedResult: answers, trigger })   // ← 原生桥
 * ot(s) : 700ms 等笔画稳定 → rt(t)
 * rt(t) : { recognizeResult: t, pathPoints: G.value, answer: dt(t) } → J.value(结果)
 * dt(t) = answers.includes(t) ? 1 : 0        // ★ 判对只看向量，不看识别准不准
 * ```
 *
 * 既然判对只看 `answers.includes(...)`、提交出口就是 `onRecognize`，
 * 那就**直接调 `onRecognize({recognizeResult: answers[0], answer: 1})`** ——
 * 不碰画板、不等原生识别。见 [cn.nizou.sxd.util.H5AutoAnswer]。
 *
 * ---
 *
 * ## ★★ 2026-10-01 修复：页面判定从不命中 → 「自动提交画笔」整条链路失效
 *
 * ### 真机证据（`auto_oral-2026-10-01.log`）
 *
 * 日志里 `SimianV2 点击继续 / 点击开心收下` **每次对局都有**（说明本类的 `loadUrl` hook
 * 与 `route()` 确实在跑），但**从来没有任何** `stroke session scheduled` / `笔画提交` 行
 * → `scheduleStroke` 一次都没被调用。
 *
 * ### 根因（两条，都在 URL 判定上）
 *
 *  1. **服务名与页面名之间夹着版本号**。PK 页面走离线 webbundle，真机缓存目录是
 *     `cache/webbundle/leo-web-oral-pk_1789638371210/pk.html`，而旧代码匹配的是
 *     `contains("/bh5/leo-web-oral-pk/exercise.html")` —— `leo-web-oral-pk` 与
 *     `.html` 之间**隔着 `_1789638371210` 和另一层目录**，**字面量永不命中**；
 *  2. **答题页文件名换了**。3.140+ 的答题页是 `pk.html`（SPA，答题态在 hash 路由里），
 *     不再是 `exercise.html`；`animation-oral.html` 只在 `leo-web-math-exercise` 里，
 *     而旧代码写的是 `leo-web-oral-pk/animation-oral.html`（**该路径不存在**）。
 *
 * 于是 `pkPageLoaded` **永不置位** → `jsLoadComplete` 里 `compareAndSet(true, false)`
 * 恒为 false → `injectJs2PkPage()` 从不执行 → `scheduleStroke()` 从不调用。
 *
 * ### 修法
 *
 * 统一走 [PageUrl]：先归一化（去 query / hash / `_<10+位版本号>`），再按**服务名 + 页面名**
 * 宽松判定，不依赖版本号与目录层级；同时补 `#` hash 路由（`pk.html#/exercise`）。
 * 并加 **URL 诊断日志**：每条 `loadUrl`（截断）记一次，命中与否都留痕，真机可直接核对。
 */
class SimianV2WebAutomationHook(self: XposedInterface, classLoader: ClassLoader) : BaseHook(self, classLoader) {
    override val name = "SimianV2WebAutomationHook"

    override fun startHook() {
        val one = WebView::class.java.getDeclaredMethod("loadUrl", String::class.java)
        val two = WebView::class.java.getDeclaredMethod("loadUrl", String::class.java, Map::class.java)
        one.intercept("simianv2_webview_url") { chain ->
            route(chain.thisObject as WebView, chain.getArg(0) as String)
            chain.proceed()
        }
        two.intercept("simianv2_webview_url_headers") { chain ->
            route(chain.thisObject as WebView, chain.getArg(0) as String)
            chain.proceed()
        }
    }

    private fun route(webView: WebView, url: String) {
        if (url.startsWith("javascript:")) return
        val normalized = PageUrl.normalizePage(url)

        when {
            // ★★ 2026-10-16：练习页必须**先判**，否则会被 isPkExercise 抢走（真机日志已复现）。
            //    练习页 = leo-web-math-exercise/animation-oral.html（Vue 2.7，无 System.import），
            //    与 PK 页（Vue 3 + webpack）是两套技术栈 —— 走 PK 逻辑必然 failed。
            PageUrl.isPractice(url) -> {
                logI("SimianV2 route: 练习页 -> $normalized")
                val kp = PageUrl.practiceKeypointId(url)
                logI("SimianV2 route: 练习页参数 keypointId=${kp ?: "?"} ruleType=${PageUrl.ruleType(url) ?: "?"}")
                if (PracticeAutoPrefs.autoStroke || PracticeAutoPrefs.alwaysTrue) {
                    SimianV2PkAutomation.schedulePracticeStroke(webView, PracticeAutoPrefs.interval)
                } else {
                    logI("SimianV2 route: 练习页自动化关闭（autoStroke=${PracticeAutoPrefs.autoStroke} alwaysTrue=${PracticeAutoPrefs.alwaysTrue}）")
                }
            }

            // PK 答题页：3.94-3.13x 的 exercise.html / 3.140+ 的 pk.html
            PageUrl.isPkExercise(url) -> {
                logI("SimianV2 route: PK exercise page -> $normalized")
                logI("SimianV2 route: PK 参数 pointId=${PageUrl.pkPointId(url) ?: "?"} " +
                    "matchSeq=${PkNativeSession.matchSeq}")

                // ★★ 2026-10-16【正解】提交画笔走**页面内判题链**（唯一路径）。
                //
                //   官方 useRecognizeBoard 的抬笔链是：
                //     pad.toData() → G.value(笔画) → f("recognize", {...})   ← 原生桥
                //     → 700ms 去抖 → rt(t) = { recognizeResult, pathPoints: G.value,
                //                              answer: answers.includes(t) }
                //     → J.value(rt)                                          ← onRecognize（提交出口）
                //
                //   判对只看 `answers.includes(...)`；而 pathPoints 取自 `G.value`（不是识别结果）。
                //   所以要「交对 + 交上笔迹」，就把正确答案与自造笔迹一起交给 onRecognize，
                //   原生识别整段跳过。见 util/H5AutoAnswer.kt。
                // 2026-12-11 合并：一个「自动答题」开关控制全部（含首题立即提交）。
                // 旧 effectiveAutoStroke 已 Deprecated，这里直接用合并后的属性。
                if (SimianV2AutomationPrefs.autoAnswerUnified) {
                    // 首题是否跳过固定等待：由 skipFirstDelay 决定（原先的 QUICK_SUBMIT）
                    val firstDelay = if (SimianV2AutomationPrefs.skipFirstDelay) 0L
                                     else SimianV2AutomationPrefs.autoAnswerDelay
                    logI("SimianV2 route: 启动 H5 自动答题（answer=${Simian.answers}, firstDelay=$firstDelay）")
                    SimianV2PkAutomation.scheduleStroke(webView, firstDelay)
                } else {
                    logI("SimianV2 route: 自动答题已关闭（autoAnswer=${SimianV2AutomationPrefs.autoAnswer}, quickSubmit=${SimianV2AutomationPrefs.quickSubmit}, linked=${SimianV2AutomationPrefs.linkedCustomAnswer}）")
                }
            }

            // 2026-12-11 合并：结果页三个动作（开心收下 / 继续 / 继续PK）
            // 合并为一个「自动下一局」—— 它们在同一个结果页上**按顺序**出现，
            // 少开一个就卡在半路，拆三个开关没有自由度只有理解成本。
            PageUrl.isHonorRoll(url) -> {
                logI("SimianV2 route: honor-roll page -> $normalized")
                if (SimianV2AutomationPrefs.autoNextMatch) {
                    // 奖励页先「开心收下」，再「继续」—— 顺序不能反（不领奖出不来继续按钮）
                    SimianV2PkAutomation.clickHappyAccept(webView)
                    SimianV2PkAutomation.clickContinue(webView, delay = 1200L)
                }
            }

            PageUrl.isPkResult(url) -> {
                logI("SimianV2 route: PK result page -> $normalized")
                if (SimianV2AutomationPrefs.autoNextMatch) {
                    SimianV2PkAutomation.clickContinuePk(webView)
                }
            }

            else -> {
                if (PageUrl.isPkRelated(url)) {
                    // PK 链路内的其它页面（pk.html 首页、匹配页、赛季页等）：保留会话，只留痕。
                    logI("SimianV2 route: pk-related page (no action) -> $normalized")
                } else {
                    // 离开 PK 链路时取消未执行的笔画任务，避免旧 session 与新页面抢同一个画板。
                    SimianV2PkAutomation.cancelStrokeSession(webView, "navigated away: " + normalized)
                }
            }
        }
    }
}