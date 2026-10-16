package cn.nizou.sxd.hook

import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.View
import android.webkit.JavascriptInterface
import cn.nizou.sxd.Classname
import cn.nizou.sxd.XposedInit
import cn.nizou.sxd.XposedInit.Companion.moduleRes
import cn.nizou.sxd.entities.AutoAnswerMode
import cn.nizou.sxd.util.AnswerCache
import cn.nizou.sxd.util.Debug
import cn.nizou.sxd.util.PK
import cn.nizou.sxd.util.PageUrl
import cn.nizou.sxd.util.PkBundlePatcher
import cn.nizou.sxd.util.Simian
import cn.nizou.sxd.util.XposedHelpers
import cn.nizou.sxd.util.currentApplication
import cn.nizou.sxd.util.logI
import cn.nizou.sxd.util.moduleStringRes
import cn.nizou.sxd.util.pathPoints
import cn.nizou.sxd.util.toJSONArray
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.HookHandle
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class WebViewHook(
    self: XposedInterface,
    classLoader: ClassLoader
) : BaseHook(self, classLoader) {

    override val name: String
        get() = "WebViewHook"

    private val standardJs by lazy {
        moduleRes.assets.open("js/standard.js")
            .bufferedReader().use { it.readText() }
    }

    private val quickJs by lazy {
        moduleRes.assets.open("js/quick.js")
            .bufferedReader().use { it.readText() }
    }

    private val cyclicJs by lazy {
        moduleRes.assets.open("js/cyclic.js")
            .bufferedReader().use { it.readText() }
    }

    private val fastSettleJs by lazy {
        moduleRes.assets.open("js/fastsettle.js")
            .bufferedReader().use { it.readText() }
    }

    /**
     * H5 网页调试器（Eruda）—— 逆向系老叟同款。
     *
     * 仅在 [PK.h5DebugConsole] 开启时才会被读取/注入。
     * ⚠️ 单例懒加载：474KB 的脚本，只在用户真正开启时才读盘。
     */
    private val erudaJs by lazy {
        moduleRes.assets.open("js/eruda.js")
            .bufferedReader().use { it.readText() }
    }

    /**
     * 注入 Eruda 面板：**两步** —— 先注入脚本，再调 `eruda.init()`。
     *
     * ## 为什么要两步
     *
     * `eruda.js` 只是把 `window.eruda` 挂上去；**不调 `init()` 不会浮面板**。
     *
     * ## ★★ 2026-10-16：改为「所有网页都生效」
     *
     * 旧实现只在 `injectJs2PkPage()`（PK 答题页）里调 [injectEruda]，于是
     * **只有 PK 答题页有控制台** —— 练习页、结算页、荣誉榜、活动页一律没有。
     * 用户诉求是「控制台应该是所有网页都生效」。
     *
     * 现在改成挂在本模块**所有 H5 页面**的共同入口 [startHook] 的 `loadUrl` 拦截里：
     * 任何非 `javascript:` / 非 `data:` 的页面加载，只要开关开着就注入一次。
     *
     * ## 幂等与去重
     *
     * 页内用 `window.__aa_eruda_loaded` 拦一道（页面自己路由切换时不重复注入
     * 474KB 的脚本）；模块侧用 [erudaInjectedOnce] 记录**已注入过的 WebView 代际**，
     * 只在真正换页（新 document）时才重新注入。
     *
         * 注入失败全部静默（日志留痕），绝不影响页面本身。
         */
    private fun injectEruda(webView: View) {
        webView.post {
            // ★ 用**反射**调 evaluateJavascript，不要 `as android.webkit.WebView`：
            // 宿主用的是腾讯 X5（`com.tencent.smtt.sdk.WebView`，见 APK 里的 app_tbs_64），
            // 它不是 `android.webkit.WebView` 的子类 → 直接强转会 ClassCastException，
            // 而被外层 runCatching 吞掉 → 「日志说 injected、页面毫无反应」。
            logI("eruda: injectEruda 进入 post（线程=${Thread.currentThread().name}）")
            val eval = findEvaluateJavascript(webView)
            if (eval == null) {
                logI("eruda: ✗ evaluateJavascript not found on ${webView.javaClass.name}")
                return@post
            }
            val js = erudaJs
            logI("eruda: 开始注入 eruda.js（${js.length} chars）via ${eval.declaringClass.name}")
            runCatching {
                eval.invoke(webView, js, makeValueCallback(eval) { r ->
                    logI("eruda: eruda.js 注入回调 = ${(r ?: "").take(60)}")
                })
            }.onFailure {
                logI("eruda: ✗ eruda.js 注入失败 ${it.javaClass.simpleName}: ${it.message}")
            }
            // 注入完成后调 init()（带重试）。
            initErudaWithRetry(eval, webView, 1)
        }
    }

    /**
     * **所有页面**的 eruda 注入入口（2026-10-16）。
     *
     * ## 去重策略（两层，缺一不可）
     *
     *  1. **页内层**：先探活 `window.eruda._isInit`。为 true → 这一页已经有面板
     *     （页面内部路由切换、或重复 loadUrl），只补一次玻璃皮肤就返回，
     *     **不再注入 474KB 脚本**（重复注入会把页面卡住）。
     *  2. **模块层**：[erudaLastUrl] 记住「上一次已经注入过的 URL」，同一 URL 连续
     *     触发（WebView 会为同一次导航回调多次 `loadUrl`）直接跳过。
     *
     * 注入失败一律静默（只在日志留痕），绝不影响页面本身。
     */
    private fun injectErudaAllPages(webView: View) {
        // ★★ 2026-10-16：**每一步都留痕**。
        //
        // 2.0.9 的教训：这里所有失败都被 `runCatching` 吞掉（连 `onFailure` 都没有），
        // 真机日志里「eruda: 页面加载 → 尝试注入」之后**一条都没有** ——
        // 既不能判断注入成功，也不能判断失败在哪一步。
        // 现在：拿不到 eval / 探活失败 / 注入失败，全部打日志。
        logI("eruda: 全站注入开始（${webView.javaClass.name}）")
        val eval = findEvaluateJavascript(webView) ?: run {
            logI("eruda: ✗ evaluateJavascript 不可用（${webView.javaClass.name}）")
            return
        }
        logI("eruda: evaluateJavascript 就绪 → ${eval.declaringClass.name}")
        val url: String? = runCatching {
            webView.javaClass.getMethod("getUrl").invoke(webView) as? String
        }.getOrNull()
        logI("eruda: 当前页面 url=${url?.take(100) ?: "?"}")
        runCatching {
            eval.invoke(
                webView,
                "String(!!(window.eruda && window.eruda._isInit))",
                makeValueCallback(eval) { r ->
                    val init = (r ?: "").replace("\"", "").trim()
                    logI("eruda: 探活返回 '$init'（init=${init == "true"}）")
                    when {
                        init == "true" -> {
                            logI("eruda: 已有面板，仅补玻璃皮肤")
                            runCatching { eval.invoke(webView, ERUDA_GLASS_JS, makeValueCallback(eval) { }) }
                        }
                        url != null && url == erudaLastUrl -> {
                            logI("eruda: 同一次导航的重复回调，跳过")
                        }
                        else -> {
                            erudaLastUrl = url
                            logI("eruda: 触发注入（url=${url?.take(90) ?: "?"}）")
                            injectEruda(webView)
                        }
                    }
                }
            )
        }.onFailure { logI("eruda: ✗ 探活调用失败 ${it.javaClass.simpleName}: ${it.message}") }
    }

    /** 上一次已触发过 eruda 注入的页面 URL（同一次导航会被回调多次）。 */
    @Volatile
    private var erudaLastUrl: String? = null

    /**
     * 注入后调用 `eruda.init()`，**带重试**。
     *
     * ## ★★ 2026-10-16 真因：`evaluateJavascript` 里**顶层 `return` 是语法错误**
     *
     * 旧脚本是：
     *
     * ```js
     * try{return (function(){ … })()}catch(e){return 'error:'+…}
     * ```
     *
     * `WebView.evaluateJavascript` 把脚本当**程序**执行（不是函数体）→
     * 顶层 `return` 直接 `SyntaxError: Illegal return statement` →
     * **整段脚本一句都没跑** → 回调拿到空串。
     *
     * 真机日志把这三点同时暴露出来，互相印证：
     *
     * ```
     * injectEruda: 开始注入 eruda.js（474486 chars）   ← 脚本注入调用成功
     * eruda init result: null                          ← init 段返回空（≠ 执行失败）
     * eruda probe: _isInit="false"                     ← 但 window.eruda 存在！
     * ```
     *
     * **probe 是关键反证**：它用的 `String(!!(window.eruda && window.eruda._isInit))`
     * 没有 `return`，是合法表达式 → 乖乖返回 `"false"`。
     * 所以「注入通道没问题、eruda 对象也在」，唯独 init 那段没执行。
     *
     * 修法：把 IIFE 提到**最外层** —— 内部 `return` 就属于函数体，完全合法。
     *
     * ## 为什么还要重试
     *
     * `eruda.js` 有 474KB，注入 + 解析耗时不一定在固定延迟内完成；
     * 太早调用会拿到 `'no-eruda'`（对象还没挂上）。所以最多试 [ERUDA_MAX_ATTEMPTS] 次。
     */
    private fun initErudaWithRetry(eval: Method, webView: View, attempt: Int) {
        webView.postDelayed({
            if (!webView.isAttachedToWindow) {
                logI("initEruda 放弃：WebView 已离开窗口")
                return@postDelayed
            }
            // ★ IIFE 在最外层；内部 return 合法。
            val script =
                "(function(){try{" +
                    "if(!window.eruda)return 'no-eruda';" +
                    "if(!window.eruda._isInit){eruda.init({useShadowDom:false,defaultPanel:'console'});}" +
                    "try{eruda.get('console').config.set('displayTimestamps',true);}catch(e){}" +
                    "try{eruda.show();}catch(e){}" +
                    "return 'ok';}catch(e){return 'error:'+(e&&e.message)}})()"
            runCatching {
                eval.invoke(webView, script, makeValueCallback(eval) { result ->
                    // X5 回传的是 JSON 编码字符串（'"ok"'）→ 先剥引号再比。
                    val plain = (result ?: "").replace("\"", "").trim()
                    logI("eruda init result: $plain (attempt=$attempt)")
                    when {
                        plain == "ok" -> {
                            // ★★ 2026-10-16：init 成功后立刻套「液态玻璃」外观。
                            //
                            // eruda 3.4.1 的全部皮肤都由 CSS 变量驱动（已逐行读 eruda.js 确认）：
                            //   --background / --darker-background / --foreground / --primary
                            //   / --highlight / --border / --link-color
                            // 并且它用 `e.id === 'eruda'` 判容器（源码 `Ie()`），
                            // 所以只要给 `#eruda` 重写这几条变量并加 backdrop-filter，
                            // 整个面板就变成半透明玻璃 —— 与 wekit 观感一致。
                            runCatching { eval.invoke(webView, ERUDA_GLASS_JS, makeValueCallback(eval) { }) }
                            runCatching {
                                eval.invoke(
                                    webView,
                                    "try{console.log('[老挂戏老叟] Eruda 已注入（玻璃皮肤）');}catch(e){}",
                                    makeValueCallback(eval) { }
                                )
                            }
                        }
                        attempt < ERUDA_MAX_ATTEMPTS -> initErudaWithRetry(eval, webView, attempt + 1)
                        else -> logI("eruda init 放弃：$plain")
                    }
                })
            }.onFailure { logI("injectEruda init failed: ${it.message}") }
        }, if (attempt <= 1) ERUDA_FIRST_DELAY_MS else ERUDA_RETRY_DELAY_MS)
    }

    /**
     * 给 eruda 套「液态玻璃」皮肤（半透明 + 背景模糊）。
     *
     * ## 为什么能这么改（已逐行读 eruda 3.4.1 产物确认）
     *
     * ```js
     * function Ie(e){for(;e;){if("eruda"===e.id)return!0;e=e.parentNode}return!1}
     * // 样式： ._dev-tools{background:var(--background); ...}
     * //        #_console ._control{background:var(--darker-background);color:var(--primary)}
     * ```
     *
     * ⇒ 面板配色**全部**走 CSS 变量，且容器 id 是 `eruda`。
     * 因此覆盖 `#eruda { --background: rgba(...) }` 即可整体半透明，
     * 再在 `._dev-tools` 上加 `backdrop-filter` 就得到毛玻璃（与 wekit 同款观感）。
     *
     * ## 为什么用 `useShadowDom:false`
     *
     * [initErudaWithRetry] 里 init 时传的就是 `useShadowDom:false` —— 面板挂在**普通 DOM**，
     * 所以这条 `<style>` 能直接命中（若开 shadow DOM，外部样式表进不去）。
     *
     * ## 幂等
     *
     * 用 `__aa_eruda_glass` 标记，重复注入只保留一份样式。
     */
    private val ERUDA_GLASS_JS: String =
        "(function(){try{" +
            "if(window.__aa_eruda_glass)return 'glass-already';" +
            "window.__aa_eruda_glass=true;" +
            "var st=document.createElement('style');" +
            "st.id='__aa_eruda_glass_style';" +
            "st.textContent=[ " +
            "'#eruda{--background:rgba(18,18,22,.55);--darker-background:rgba(10,10,14,.62);" +
            "--foreground:rgba(255,255,255,.92);--primary:rgba(255,255,255,.92);" +
            "--highlight:rgba(255,255,255,.20);--border:rgba(255,255,255,.14);" +
            "--link-color:rgba(130,185,255,1);--select-foreground:rgba(255,255,255,1);}'," +
            "'#eruda ._dev-tools,#eruda .eruda-dev-tools{background:rgba(18,18,22,.55)!important;" +
            "-webkit-backdrop-filter:blur(18px) saturate(165%);backdrop-filter:blur(18px) saturate(165%)!important;}'," +
            "'#eruda ._dev-tools{border-top:1px solid rgba(255,255,255,.14)!important;}'," +
            "'#eruda ._section h2,#eruda ._control{background:rgba(255,255,255,.06)!important;" +
            "-webkit-backdrop-filter:blur(10px);backdrop-filter:blur(10px);}'," +
            "'#eruda ._tab{color:rgba(255,255,255,.78)!important;}'," +
            "'#eruda ._tab._active{color:#fff!important;}'" +
            "].join('');" +
            "(document.head||document.documentElement).appendChild(st);" +
            "return 'glass-ok';" +
            "}catch(e){return 'glass-err:'+(e&&e.message)}})()"

    private companion object {
        /** eruda.js 有 474KB，首次等待给足。 */
        const val ERUDA_FIRST_DELAY_MS = 1500L
        /** 没挂上时重试间隔。 */
        const val ERUDA_RETRY_DELAY_MS = 900L
        /** 最多试几次。 */
        const val ERUDA_MAX_ATTEMPTS = 4
    }

    /**
     * 在**页面加载完成**（`loadUrl` 被调后的一小段窗口）之外，再用 @JavascriptInterface
     * 探活一次 eruda 面板是否存在 —— 真机「看不到面板」时用它区分「没注入成功」与
     * 「注入了但被页面 SPA 切页卸载」。
     */
    private fun probeEruda(webView: View) {
        val eval = findEvaluateJavascript(webView) ?: return
        webView.postDelayed({
            runCatching {
                eval.invoke(
                    webView,
                    "String(!!(window.eruda && window.eruda._isInit))",
                    makeValueCallback(eval) { r -> logI("eruda probe: _isInit=$r") }
                )
            }
        }, 2500L)
    }

    /**
     * 反射找 `evaluateJavascript(String, ValueCallback)`。
     *
     * 兼容系统 `android.webkit.WebView` 与腾讯 X5 `com.tencent.smtt.sdk.WebView`
     * —— 两者是**平行**类型，不能互相强转。
     */
    private fun findEvaluateJavascript(view: View): Method? {
        val cached = evalMethodCache
        if (cached != null && cached.declaringClass.isInstance(view)) return cached
        return runCatching {
            view.javaClass.methods.firstOrNull {
                it.name == "evaluateJavascript" && it.parameterCount == 2 &&
                    it.parameterTypes[0] == String::class.java
            }?.also { it.isAccessible = true; evalMethodCache = it }
        }.getOrNull()
    }

    /**
     * 为第 2 个参数（`ValueCallback`）造一个**匹配该 WebView 实现**的代理。
     *
     * ## ★★ 真机踩坑（2026-10-01）
     *
     * ```
     * injectEruda init failed: method com.tencent.smtt.sdk.WebView.evaluateJavascript
     *   argument 2 has type com.tencent.smtt.sdk.ValueCallback, got q03
     * ```
     *
     * X5 的 `evaluateJavascript(String, com.tencent.smtt.sdk.ValueCallback)` 要求的回调类型
     * **不是**系统的 `android.webkit.ValueCallback`（两者无继承关系）→ 直接传系统回调会
     * `IllegalArgumentException` → 整段注入失败（表现：「日志说 switch=true，但面板不出现」）。
     *
     * 所以这里**先解析方法签名里那个接口**，再用 `Proxy` 动态实现它，
     * 让它同时兼容系统与 X5（以及将来别的 WebView 实现）。
     *
     * 注：X5 旧版本可能没有 `ValueCallback` 接口（第二个参数为 null 即可），
     * 那种情况下返回 null，由调用方按「不要回调」处理。
     */
    private fun makeValueCallback(eval: Method, onResult: (String?) -> Unit): Any? {
        val cbType = eval.parameterTypes.getOrNull(1) ?: return null
        if (!cbType.isInterface) return null
        return runCatching {
            java.lang.reflect.Proxy.newProxyInstance(
                cbType.classLoader,
                arrayOf(cbType),
            ) { _, method, args ->
                when (method.name) {
                    "onReceiveValue" -> {
                        onResult(args?.firstOrNull() as? String)
                        null
                    }
                    // ValueCallback 可能继承别的接口（如 onReceiveValue 之外的方法）：
                    // 一律返回 null，不抛异常——注入流程不能被回调打乱。
                    "toString" -> "AutoOralValueCallback"
                    "hashCode" -> System.identityHashCode(this)
                    "equals" -> false
                    else -> null
                }
            }
        }.getOrNull()
    }

    private val pkPageLoaded = AtomicBoolean(false)

    /** `evaluateJavascript` 方法缓存（系统 WebView 与 X5 各一份，按实例类型校验）。 */
    @Volatile
    private var evalMethodCache: Method? = null



    private val resultPageLoaded = AtomicBoolean(false)

    private val appropriateCostTime = AtomicLong(0L)

    private var webViewRef: WeakReference<View>? = null

    private val webView get() = webViewRef?.get()

    private var loadUrl: Method? = null

    @JavascriptInterface
    fun log(str: String) {
        logI("console.log >>>>>>>")
        logI(str)
        logI("console.log <<<<<<<")
    }

    @JavascriptInterface
    fun targetCostTime(costTime: Long) {
        appropriateCostTime.set(costTime - 100)
    }

    @JavascriptInterface
    fun quickModeAwait(questionCnt: Int, callback: String) {
        val loadUrl = loadUrl ?: return
        val webView = webView ?: return
        val appropriateCostTime = appropriateCostTime.get()
        val waitTime = if (PK.quickModeMustWin && appropriateCostTime > 0) {
            appropriateCostTime
        } else {
            getSimulateCostTime(questionCnt).coerceAtLeast(questionCnt * 200L)
        }
        logI("waitTime: $waitTime, callback: $callback")
        webView.postDelayed({
            injectJsCode("window.$callback && window.$callback();", loadUrl, webView)
        }, waitTime)
    }

    private fun hookConsoleLog() {
        val loadUrl = loadUrl ?: return
        val webView = webView ?: return
        invokeOriginal(
            loadUrl,
            webView,
            arrayOf("javascript: (function() { let backup_log=console.log;console.log=function(){if(arguments.length>=1){let l=arguments[0];window.AutoOral&&window.AutoOral.log(typeof l===l?l:JSON.stringify(l))}return backup_log(arguments)}; })();")
        )
    }

    override fun startHook() {
        // 新版(3.140+) 已移除 vgo BaseWebApp（WebView 架构重构为 kanyun H5BaseWebApp 等），
        // 类不存在时优雅跳过 WebView 注入。
        val baseWebAppClass = XposedHelpers.findClassIfExists(Classname.BASE_WEB_APP, classLoader)
            ?: return logI("WebViewHook: BaseWebApp not found in host, skip webview hooks")
        val simpleWebAppFireworkClass =
            findClass(Classname.SIMPLE_WEB_APP_FIREWORK_ACTIVITY)
        val webViewField =
            simpleWebAppFireworkClass.fields.firstOrNull { it.type == baseWebAppClass }

        loadUrl = baseWebAppClass.methods.firstOrNull {
            it.name == "loadUrl" && it.parameterCount == 1 && it.parameterTypes[0] == String::class.java
        }
        val addJavascriptInterface = baseWebAppClass.methods.firstOrNull {
            it.name == "addJavascriptInterface"
        }
        addJavascriptInterface?.let(::hookAddJavascriptInterface)

        simpleWebAppFireworkClass.findMethod("onCreate", Bundle::class.java)
            .intercept("webapp_onCreate") { chain ->
                val r = chain.proceed()
                logI("simpleWebApp onCreate")
                webViewField?.get(chain.thisObject)?.let {
                    webViewRef = WeakReference(it as View)
                    addJavascriptInterface?.invoke(
                        it,
                        this,
                        "AutoOral"
                    )
                }
                r
            }

        loadUrl?.intercept("webapp_loadUrl") { chain ->
            val r = chain.proceed()
            val str = chain.getArg(0).toString()
            // 诊断：每条真实页面加载都留痕（截断），便于真机核对 URL 形态
            // （离线 webbundle 目录名带 _<版本号>，字面量匹配极易失效）。
            if (!str.startsWith("javascript:") && !str.startsWith("data:")) {
                logI("loadUrl >>> " + str.take(180))
            }
            when {
                str.startsWith("javascript:") -> Unit

                // ★★ 2026-10-16：H5 调试控制台 —— **所有页面**都注入（用户诉求）。
                //
                // ⚠️ 真机踩坑（2.0.9→2.0.10）：这里曾经写成
                //     `webViewField?.get(chain.thisObject)`
                //   但 **`webViewField` 是 `SimpleWebAppFireworkActivity` 的字段**，
                //   而 `loadUrl` 的 `chain.thisObject` 是 **`BaseWebApp` 实例** ——
                //   `Field.get` 遇到类型不匹配直接抛 `IllegalArgumentException`。
                //
                //   后果**双重**（真机日志双重印证）：
                //    ① `injectErudaAllPages` 从未被调用 → 「eruda: 页面加载 → 尝试注入」
                //       之后一条日志都没有（异常把整段吞了）；
                //    ② 异常**中断了整个 loadUrl 拦截块** → 后面设置 `pkPageLoaded` 的
                //       代码从未执行 → `PK exercise page loaded` **0 条**，
                //       连带「自动提交画笔」的注入链路（`jsLoadComplete` 判定）一起静默失效。
                //
                //   正解：`loadUrl` 是 `BaseWebApp` 自己的方法，`chain.thisObject` **就是**
                //   那个 WebView 对象（onCreate 里也是把同一个字段 `as View` 存进 webViewRef 的）。
                !str.startsWith("data:") -> {
                    if (PK.h5DebugConsole) {
                        logI("eruda: 页面加载 → 尝试注入（${str.take(90)}）")
                        runCatching { injectErudaAllPages(chain.thisObject as View) }
                            .onFailure { logI("eruda: ✗ 注入入口异常 ${it.javaClass.simpleName}: ${it.message}") }
                    }
                }
            }
            when {
                PageUrl.isPkExercise(str) -> {
                    logI("PK exercise page loaded: " + PageUrl.normalizePage(str))
                    hookConsoleLog()
                    pkPageLoaded.set(true)
                }

                PageUrl.isEnglishWords(str) -> {
                    logI("english-words.html loaded")
                    hookConsoleLog()
                    pkPageLoaded.set(true)
                }

                PageUrl.isPkResult(str) -> {
                    logI("result.html loaded")
                    hookConsoleLog()
                    resultPageLoaded.set(true)
                }
            }
            r
        }

        hookJsLoadComplete()

        hookShouldInterceptRequest()
    }

    private fun hookJsLoadComplete() {
        val commonWebViewInterfaceClass = findClass(Classname.COMMON_WEB_VIEW_INTERFACE)
        commonWebViewInterfaceClass.findMethod("jsLoadComplete", String::class.java)
            .intercept("jsLoadComplete") { chain ->
                val r = chain.proceed()
                when {
                    pkPageLoaded.compareAndSet(true, false) -> {
                        injectJs2PkPage()
                    }

                    resultPageLoaded.compareAndSet(true, false) -> {
                        injectJs2ResultPage()
                    }
                }
                r
            }
    }

    /** 注入全局配置：`window.$key = $value`（修复旧实现写死 window._$key 字面量、目标键从未被设置的 bug）。 */
    private fun injectConfig(loadUrl: Method, webView: View, key: String, value: Any) {
        invokeOriginal(
            loadUrl,
            webView,
            arrayOf("javascript: (function(){window.$key=$value;})();")
        )
    }

    /** 答题 JS 配置：`window.__aa_config` = {mode, answer, correctCount}（quick.js 读取）。 */
    private fun injectAaConfig(loadUrl: Method, webView: View) {
        val cfg = JSONObject().apply {
            put("mode", PK.mode.value)
            put("answer", if (Simian.modifyAnswer) Simian.answers else "")
            put("correctCount", Simian.customCorrectCount)
        }.toString()
        invokeOriginal(
            loadUrl,
            webView,
            arrayOf("javascript:(function(){window.__aa_config=$cfg;})();")
        )
    }

    /**
     * ★★ 2026-10-16：让答题页的 `toDataURL` / `toSVG` **直接返回一个极小的常量**。
     *
     * ## 为什么（真机日志实证）
     *
     * ```
     * 20:39:58  笔画提交 1/1 result: null
     * 20:39:59  final: {"status":"finding-pad","scans":0}
     * 20:40:00  笔画提交 result: null
     * 20:40:02  route: PK result page -> result.html      ← 页面自己退了！
     * ```
     *
     * 画板库（signature_pad 同源实现）在**每次 `endStroke` 之后**会调 `toDataURL()`
     * 把整张画布编码成 PNG —— 一个 **全屏尺寸的 `canvas.toDataURL('image/png')`**。
     * 在 1080×2400 的 X5 WebView 上这是 **几百 KB 的同步编码 + 内存拷贝**，
     * 每次抬笔都做一次。实测的结果就是：
     *
     *  - 主线程被卡住 → 我们的 `evaluateJavascript` 回调**一直不回来**（日志 `result: null`）；
     *  - 页面卡到自己的定时器/看门狗触发 → **SPA 自己退回主页**（`result.html`）。
     *
     * 而这个 PNG 对我们**毫无用处**（判对只看 `recognizeConfig.answers`，
     * 提交只要 `pathPoints`）。所以直接让它返回常量：
     *  - 主线程不再卡；
     *  - 页面不再自己刷新；
     *  - 我们的注入回调能正常回来（下一轮日志就能看到真实状态）。
     *
     * ## 为什么是「覆盖一次」而不是「改 prototype」
     *
     * 画板实例是懒创建的，脚本注入时它还不存在。所以这里**同时**做两件事：
     *  1. 覆盖 `HTMLCanvasElement.prototype.toDataURL` / `toSVG` 兜底（对所有实例生效）；
     *  2. 留一个 `__aa_png_off` 标记，便于日志确认到底有没有生效。
     *
     * 返回值是一个 **1×1 的透明 PNG dataURL**（合法格式，页面若真用它当图片也能渲染）。
     */
    private fun injectPngShortCircuit(loadUrl: Method, webView: View) {
        val script = """
(function(){
  if (window.__aa_png_off) return 'already';
  window.__aa_png_off = true;
  var TINY = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=';
  try {
    var P = HTMLCanvasElement.prototype;
    P.toDataURL = function(){ return TINY; };
    // 有些版本走 toSVG（jsPDF 风格），一并短路
    if (P.toSVG) P.toSVG = function(){ return '<svg xmlns="http://www.w3.org/2000/svg" width="1" height="1"></svg>'; };
    // OffscreenCanvas / ImageBitmap 路径也兜一下
    if (window.OffscreenCanvas && OffscreenCanvas.prototype) {
      OffscreenCanvas.prototype.convertToBlob = function(){ return Promise.resolve(new Blob([])); };
    }
  } catch(e) {}
  return 'png-off';
})();
        """.trimIndent()
        invokeOriginal(loadUrl, webView, arrayOf("javascript:(function(){ $script })();"))
        logI("png 短路已注入（阻止全屏 canvas.toDataURL 卡死页面）")
    }

    private fun injectJsCode(jsCode: String, loadUrl: Method, webView: View) {
        invokeOriginal(
            loadUrl,
            webView,
            arrayOf("javascript:(function() { $jsCode })();")
        )
        logI("js injected")
    }

    private fun injectJs2PkPage() {
        val loadUrl = loadUrl ?: return
        val webView = webView ?: return
        webView.post {
            // 2026-08-29：整体 try-catch，防止任一环节异常（如 PK.mode 越界）吞掉注入导致
            // 「注入日志消失/JS 不注入」；任何失败都留痕。
            try {
                // ★ H5 网页调试器（Eruda）：独立于答题模式，只要开关开着就注入。
                //
                // 真机踩坑（2026-10-01）：日志里**一次 eruda 都没有** —— 因为 prefs 里压根没有
                // `h5_debug_console` 这个键（开关从未被写入，读到的就是默认 false）。
                // 所以这里**无论开没开都打一行日志**，真机可直接确认「是开关没开」还是「注入了但失败」。
                val erudaOn = PK.h5DebugConsole
                logI("SimianV2 eruda: switch=$erudaOn (prefs key=${moduleStringRes.KEY_H5_DEBUG_CONSOLE}; " +
                    "PK 答题页这里只补探活，实际注入由 loadUrl 的全站入口负责)")
                if (erudaOn) {
                    // ★★ 2026-10-16：注入已上移到 loadUrl（所有页面都生效），
                    // 这里只留一次探活，便于真机核对「这页到底有没有面板」。
                    probeEruda(webView)
                }
                val mode = PK.mode
                // ★★ 2026-10-16：**最先**注入 PNG 短路 —— 必须在页面自己拿到画布之前。
                //    全屏 canvas.toDataURL 是主线程杀手（真机实证会让页面自己退回主页）。
                injectPngShortCircuit(loadUrl, webView)
                // 答题 JS 配置（mode/自定义答案/自定义正确题数），quick.js 读取；标准模式同样注入。
                injectAaConfig(loadUrl, webView)
                // 题目答案注入 window.aa_answers（不依赖 JS bridge addJavascriptInterface——
                // 答题 WebView 上 window.AutoOral 可能未注册，getAnswers() 拿不到 → 直接注入变量）
                if (AnswerCache.answers != "[]") {
                    injectConfig(loadUrl, webView, "aa_answers", AnswerCache.answers)
                    logI("aa_answers injected: " + AnswerCache.answers.length + " chars")
                }
                val jsCode = when (mode) {
                    // QUICK/STANDARD 统一用通用答题脚本（Vue2/Vue3 双适配，mode 由 __aa_config 区分）；
                    // 标准模式 3.140 前用旧 standard.js（Vue2 专属），在 Vue3 exercise.html 上已失效，废弃。
                    AutoAnswerMode.QUICK -> quickJs

                    AutoAnswerMode.CUSTOM -> PK.customJs

                    AutoAnswerMode.STANDARD -> quickJs

                    AutoAnswerMode.DISABLE -> ""
                }
                // 极速模式 = 秒结算：环境加速（CSS 动画 0s/静音/自动画线/跳题 0ms）+ 秒结算答题。
                if (mode == AutoAnswerMode.QUICK) {
                    injectJsCode(fastSettleJs, loadUrl, webView)
                    logI("fastsettle injected")
                }
                if (jsCode.isEmpty()) {
                    logI("自动答题配置: ${mode.value}")
                } else {
                    injectJsCode(jsCode, loadUrl, webView)
                }
            } catch (e: Throwable) {
                logI("injectJs2PkPage failed: ${e.message}")
            }
        }
    }

    private fun injectJs2ResultPage() {
        val loadUrl = loadUrl ?: return
        val webView = webView ?: return
        webView.post {
            injectConfig(loadUrl, webView, "pk_cyclic_interval", PK.pkCyclicInterval)
            injectConfig(loadUrl, webView, "pk_cyclic_mode", PK.pkCyclicMode)

            if (PK.pkCyclic) {
                injectJsCode(cyclicJs, loadUrl, webView)
            }
        }
    }

    private fun hookAddJavascriptInterface(addJavascriptInterface: Method) {
        val openSchemaBeanClass = findClass(Classname.OPEN_SCHEMA_BEAN)
        val dataEncryptBeanClass = findClass(Classname.DATA_ENCRYPT_BEAN)
        var handle: HookHandle? = null
        var count = 0
        handle = addJavascriptInterface.also { it.isAccessible = true }
            .intercept("addJavascriptInterface") { chain ->
                val obj = chain.getArg(0)
                val name = chain.getArg(1)
                logI(name)
                when (name) {
                    "CommonWebView" -> {
                        val caller = XposedHelpers.callMethod(obj!!, "get", openSchemaBeanClass)!!
                        hookOpenSchema(caller.javaClass)
                        count++
                    }

                    "LeoSecureWebView" -> {
                        obj!!.javaClass.declaredFields.firstOrNull {
                            Map::class.java.isAssignableFrom(it.type)
                        }?.let {
                            val caller = (it.get(obj) as Map<*, *>)[dataEncryptBeanClass]!!
                            hookDataEncrypt(caller.javaClass)
                            // 2026-08-29：hook 解密命令拿题目答案（examVO.questions[].answer），
                            // 经 getAnswers() JS bridge 喂给 quick.js 顺序绘制（绕开 Vue 树取答案失败）。
                            runCatching {
                                (it.get(obj) as Map<*, *>)[findClass(Classname.DATA_DECRYPT_BEAN)]
                                    ?.let { dec -> hookDataDecrypt(dec.javaClass) }
                            }.onFailure { e -> logI("hookDataDecrypt setup failed: ${e.message}") }
                        }
                        count++
                    }

                    else -> {}
                }
                if (count >= 2) {
                    handle?.unhook()
                }
                chain.proceed()
            }
    }

    private fun hookOpenSchema(caller: Class<*>) {
        var lastSchemas: Any? = null
        caller.allMethod("call").forEach { m ->
            m.also { it.isAccessible = true }.intercept("openSchema_call") { chain ->
                if (!PK.pkCyclic && !PK.skipRanking) {
                    return@intercept chain.proceed()
                }
                val arg0 = chain.getArg(0)!!
                val schemas = XposedHelpers.getObjectField(arg0, "schemas") as Array<*>
                val url = Uri.parse(schemas[0].toString()).getQueryParameter("url")!!
                val targetUri = Uri.parse(url)
                when (targetUri.path) {
                    "/bh5/leo-web-study-group/motivation-honor-roll.html" -> {
                        when (targetUri.getQueryParameter("fromType")) {
                            "oralPkResult" -> {
                                XposedHelpers.callMethod(
                                    arg0,
                                    "trigger",
                                    webView,
                                    null,
                                    emptyArray<Any>()
                                )
                                null
                            }

                            "resultPageJs" -> {
                                // 防御：lastSchemas 未捕获（版本漂移/流程变化）时不再回放，放行原跳转避免 NPE
                                if (lastSchemas != null) {
                                    XposedHelpers.setObjectField(arg0, "schemas", lastSchemas)
                                    XposedHelpers.setBooleanField(arg0, "close", true)
                                }
                                chain.proceed()
                            }

                            else -> chain.proceed()
                        }
                    }

                    "/bh5/leo-web-oral-pk/result.html" -> chain.proceed()

                    else -> {
                        lastSchemas = schemas.copyOf(schemas.size)
                        chain.proceed()
                    }
                }
            }
        }
    }

    /**
     * 生成一条「真实连续线段」手写笔画（多点密集，含起笔/抬笔），供提交包 script/pathPoints 使用。
     *
     * 外挂检测点 = 答案只有单个点而非线段：若提交包 pathPoints 只有 1~3 个稀疏点，
     * 服务端会判定为「未作画 / 单点异常」。此方法沿一条略微弯曲的竖线生成 ~24 个连续点
     * （x 带轻微摆动、y 递增、首尾端点明确），构成完整笔画，避免被判单点。
     */
    private fun buildStrokeLine(): JSONArray {
        val pts = JSONArray()
        val x0 = 40.0
        val y0 = 30.0
        val n = 24
        for (i in 0 until n) {
            val t = i.toDouble() / (n - 1)
            // x 轻微左右摆动（模拟手写抖动），y 平滑下移，形成连续长线段
            val x = x0 + Math.sin(t * Math.PI) * 2.0 + (if (i % 2 == 0) 0.4 else -0.4)
            val y = y0 + t * 60.0
            pts.put(JSONObject().put("x", x).put("y", y))
        }
        return pts
    }

    private fun getSimulateCostTime(questionCnt: Int): Long {
        val interval = PK.quickModeInterval
        return questionCnt * interval.toLong()
    }

    /** quick.js 轮询取题目答案（JSON 数组 [{content,answer}]）。 */
    @JavascriptInterface
    fun getAnswers(): String = AnswerCache.answers

    /**
     * hook DataDecryptBean 解密命令：拦截解密结果明文（examVO.questions 带 answer），
     * 缓存答案列表供 quick.js 顺序绘制。失败静默（可能不是 PK 数据）。
     */
    private fun hookDataDecrypt(caller: Class<*>) {
        caller.allMethod("call").forEach { m ->
            m.also { it.isAccessible = true }.intercept("dataDecrypt_call") { chain ->
                val r = chain.proceed()
                if (r is String && r.contains("questions") && r.contains("pkIdStr")) {
                    runCatching {
                        val json = JSONObject(r)
                        val examVO = json.optJSONObject("examVO") ?: return@runCatching
                        val questions = examVO.getJSONArray("questions")
                        val arr = JSONArray()
                        for (i in 0 until questions.length()) {
                            val q = questions.getJSONObject(i)
                            val answer = q.optString("answer").ifBlank {
                                runCatching {
                                    q.optJSONArray("answers")?.takeIf { it.length() > 0 }?.getString(0).orEmpty()
                                }.getOrDefault("")
                            }
                            if (answer.isNotEmpty()) {
                                arr.put(JSONObject().put("content", q.optString("content")).put("answer", answer))
                            }
                        }
                        if (arr.length() > 0) {
                            AnswerCache.answers = arr.toString()
                            logI("answers cached via dataDecrypt: " + arr.length() + " questions")
                        }
                    }.onFailure {
                        logI("answers parse failed: ${it.message}")
                    }
                }
                r
            }
        }
    }

    private fun hookDataEncrypt(caller: Class<*>) {
        caller.allMethod("call").forEach { m ->
            m.also { it.isAccessible = true }.intercept("dataEncrypt_call") { chain ->
                val mode = PK.mode
                // 3.140 提交载荷兜底（秒结算/标准模式）：把提交包已有题的 userAnswer 修正为正确答案 + status=1。
                // 2026-08-29 真机 dump 实证（userAnswer="1" vs answer="<"）：**不**在此覆盖 userAnswer 为自定义答案
                // （Simian 改答案由 SimianHook EncryptResult 处理前端数据层，提交层覆盖会导致服务端判错）；
                // 也不改变 questions 结构（前端原生链推进后提交包是完整 N 题，兜底只修正答案字段）。
                // 2026-08-30：自定义结算时间独立开关（PK.settleEnabled）开启时，任意 PK 模式也进入改包（只改 costTime）。
                if (!Debug.debug && mode !in arrayOf(AutoAnswerMode.QUICK, AutoAnswerMode.STANDARD) && !PK.settleEnabled) {
                    return@intercept chain.proceed()
                }
                val bean = chain.getArg(0)
                val base64 = XposedHelpers.getObjectField(bean!!, "base64").toString()
                if (base64.isBlank()) {
                    return@intercept chain.proceed()
                }
                val json =
                    kotlin.runCatching { JSONObject(Base64.decode(base64, 0).decodeToString()) }
                        .getOrNull()
                        ?: return@intercept chain.proceed()
                if (!json.has("pkIdStr")) {
                    return@intercept chain.proceed()
                }
                if (!Debug.debug && mode !in arrayOf(AutoAnswerMode.QUICK, AutoAnswerMode.STANDARD) && !PK.settleEnabled) {
                    return@intercept chain.proceed()
                }
                runCatching {
                    val questions = json.getJSONArray("questions")
                    val correctLimit = Simian.customCorrectCount
                    var anyRewritten = false
                    for (i in 0 until questions.length()) {
                        val question = questions.getJSONObject(i)
                        val curTrueAnswer = question.optJSONObject("curTrueAnswer")
                        // 正确答案来源：question.answer -> answers[0]。
                        // **不**用 curTrueAnswer.recognizeResult（那是识别结果，可能错）；
                        // 都拿不到时不动该题（保留前端状态），避免写错答案/误判。
                        val correct = question.optString("answer").ifBlank {
                            runCatching {
                                question.optJSONArray("answers")?.takeIf { it.length() > 0 }?.getString(0).orEmpty()
                            }.getOrDefault("")
                        }
                        val shouldCorrect = correctLimit <= 0 || i < correctLimit
                        if (shouldCorrect && correct.isNotEmpty()) {
                            // 秒结算/标准：userAnswer=正确答案 + status=1（服务端按 userAnswer 判分）
                            question.put("userAnswer", correct)
                            question.put("status", 1)
                            anyRewritten = true
                        } else if (!shouldCorrect) {
                            question.put("status", 0)
                        }
                        // 2026-08-29 用户方案（画竖线不触发风控）：给提交包补一条**真实连续线段**手写笔画。
                        // 外挂检测点是「答案只有单个点而非线段」——必须生成多点密集的连续笔画路径
                        // （几十个点随 x/y 平滑前移），让服务端识别为真实手写，而非单点/稀疏断点。
                        val line = buildStrokeLine()
                        if (!question.has("script") || question.optString("script").isBlank()) {
                            question.put("script", JSONArray().put(line).toString())
                        }
                        curTrueAnswer?.put("pathPoints", JSONArray().put(line))
                    }
                    val questionCnt = json.getInt("questionCnt")
                    // 2026-08-30：结算时间覆盖 QUICK/STANDARD，或自定义结算时间独立开关（任意模式）
                    if (mode == AutoAnswerMode.QUICK || mode == AutoAnswerMode.STANDARD || PK.settleEnabled) {
                        val appropriateCostTime = appropriateCostTime.get()
                        // 2026-08-29：外挂检测点=答题时间 0.00s 触发封禁 → costTime 必须 >= 10ms(0.01s)。
                        // 自定义结算时间（秒转毫秒）低于 limit 时也保底，绝不出现 0.00s。
                        val settleMs = if (PK.settleTime > 0) PK.settleTime.toLong() else 0L
                        val costTime = when {
                            PK.quickModeMustWin && appropriateCostTime > 0 -> appropriateCostTime
                            settleMs > 0 -> settleMs
                            else -> getSimulateCostTime(questionCnt).coerceAtLeast(questionCnt.toLong())
                        }.coerceAtLeast(10L) // 最短 0.01s，防 0.00s 判外挂
                        logI("originCostTime: ${json.get("costTime")}, costTime: $costTime")
                        json.put("costTime", costTime)
                    }
                    // correctCnt 仅在实际改写发生时按 status==1 统计（自定义正确题数生效）；
                    // 未改写（前端自答/无正确答案源）时不动 correctCnt，避免覆盖服务端逻辑。
                    if (anyRewritten) {
                        var correctCnt = 0
                        for (i in 0 until questions.length()) {
                            if (questions.getJSONObject(i).optInt("status") == 1) correctCnt++
                        }
                        json.put("correctCnt", correctCnt)
                        logI("submit payload rewritten: correctCnt: $correctCnt/$questionCnt")
                    }
                    if (Debug.debug) {
                        thread {
                            val file = File(
                                currentApplication().externalCacheDir,
                                "${System.currentTimeMillis()}.json"
                            )
                            file.writeText(json.toString())
                        }
                    }
                    val newBase64 = Base64.encode(json.toString().toByteArray(), 0).decodeToString()
                    XposedHelpers.setObjectField(bean, "base64", newBase64)
                }.onFailure {
                    logI(it)
                }
                chain.proceed()
            }
        }
    }

    /** 等价旧 XposedBridge.invokeOriginalMethod：跳过所有 Hook 调用原方法。 */
    private fun invokeOriginal(loadUrl: Method, thisObject: Any?, args: Array<out Any?>): Any? {
        val invoker = XposedInit.self.getInvoker(loadUrl)
        invoker.setType(XposedInterface.Invoker.Type.ORIGIN)
        return invoker.invoke(thisObject, *args)
    }

    // ---------------------------------------------------------------------------
    // 秒结算 7 patch 挂点（2026-08-30）：PK 页 JS bundle 走 WebView 网络栈，不经 Retrofit，
    // 必须 hook WebViewClient.shouldInterceptRequest 拦截 .js 响应做文本 patch。
    // ---------------------------------------------------------------------------
    private fun hookShouldInterceptRequest() {
        val webViewClientClass = runCatching { findClass("android.webkit.WebViewClient") }.getOrNull()
            ?: return logI("WebViewHook: WebViewClient not found, skip intercept")
        val method = webViewClientClass.methods.firstOrNull {
            it.name == "shouldInterceptRequest" && it.parameterCount == 2 &&
                it.parameterTypes[0] == android.webkit.WebView::class.java
        } ?: return logI("WebViewHook: shouldInterceptRequest(WebView,String) not found, skip intercept")
        method.intercept("webview_intercept_js") { chain ->
            if (PK.mode != AutoAnswerMode.QUICK) {
                return@intercept chain.proceed()
            }
            val url = chain.getArg(1) as? String
            if (url == null || !shouldPatchPkBundle(url)) {
                return@intercept chain.proceed()
            }
            val patched = fetchAndPatchJs(url)
            if (patched == null) {
                return@intercept chain.proceed()
            }
            logI("PK bundle intercepted+patched: $url")
            patched
        }
    }

    private fun shouldPatchPkBundle(path: String): Boolean {
        val pkPage = path.contains("leo-web-oral-pk") ||
            path.contains("leo-web-math-exercise") ||
            path.contains("animation-oral")
        val jsFile = path.endsWith(".js") || path.contains(".js?")
        return pkPage && jsFile
    }

    private fun fetchAndPatchJs(url: String): android.webkit.WebResourceResponse? {
        return runCatching {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 16; Build/QQ) AppleWebKit/537.36")
            conn.instanceFollowRedirects = true
            val bytes = conn.inputStream.use { it.readBytes() }
            val text = String(bytes, Charsets.UTF_8)
            val (newJs, cnt) = PkBundlePatcher.patch(text)
            if (cnt > 0) {
                logI("PK bundle fetched ${bytes.size}B patched x$cnt: $url")
                android.webkit.WebResourceResponse(
                    "application/javascript", "utf-8",
                    java.io.ByteArrayInputStream(newJs.toByteArray(Charsets.UTF_8))
                )
            } else {
                logI("PK bundle fetched but no patch match (version drift?): $url")
                null
            }
        }.getOrElse {
            logI("PK bundle fetch failed: ${it.message}")
            null
        }
    }
}