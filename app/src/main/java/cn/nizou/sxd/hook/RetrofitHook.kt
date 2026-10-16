package cn.nizou.sxd.hook

import cn.nizou.sxd.Classname
import cn.nizou.sxd.api.ScorePump
import cn.nizou.sxd.entities.AutoAnswerMode
import cn.nizou.sxd.util.PK
import cn.nizou.sxd.util.Packet
import cn.nizou.sxd.util.PkInstantPrefs
import cn.nizou.sxd.util.PkNativePrefs
import cn.nizou.sxd.util.PacketTool
import cn.nizou.sxd.util.PkBundlePatcher
import cn.nizou.sxd.util.PkSubmitPatcher
import cn.nizou.sxd.util.ProvinceRegionPrefs
import cn.nizou.sxd.util.Practice
import cn.nizou.sxd.util.SimianV2AutomationPrefs
import cn.nizou.sxd.util.SettingsPrefs
import cn.nizou.sxd.util.UserInfoStore
import cn.nizou.sxd.util.XposedHelpers
import cn.nizou.sxd.util.logI
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

class RetrofitHook(
    self: XposedInterface,
    classLoader: ClassLoader
) : BaseHook(self, classLoader), InvocationHandler {

    override val name: String
        get() = "RetrofitHook"

    override fun startHook() {
        val retrofitClass = findClass(Classname.RETROFIT)
        // 2026-08-29：对**所有** Retrofit.create 加拦截器（不只 OralApiService）——
        // 用户信息/cookie 可能来自其它 service（pk/home、user 等）；identity 去重防重复代理。
        retrofitClass.findMethod("create", Class::class.java).intercept("retrofit_create") { chain ->
            val r = chain.proceed()
            chain.thisObject?.let(::addInterceptor)
            r
        }
    }

    private val patchedRetrofits = java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<Any, Boolean>()
    )

    /** 用户资料主动拉取：是否已成功（成功后本进程不再重复）。 */
    private val profileFetched = java.util.concurrent.atomic.AtomicBoolean(false)
    /** 尝试次数计数。 */
    private val profileFetchAttempts = java.util.concurrent.atomic.AtomicInteger(0)
    /** 上次尝试时间（限流用）。 */
    @Volatile private var lastProfileFetchAt = 0L
    /** 两次尝试最小间隔。 */
    private val FETCH_MIN_INTERVAL_MS = 15_000L
    /** 每进程最多尝试几次。 */
    private val MAX_FETCH_ATTEMPTS = 6

    private fun addInterceptor(retrofit: Any) {
        if (!patchedRetrofits.add(retrofit)) return
        logI("addInterceptor")
        // 2026-08-29（真机定案）：retrofit.callFactory **不是** okhttp3.OkHttpClient，而是 leo-network 的
        // Call.Factory 装饰器（3.140 上为包 aq 的类 g，其字段 a 持有真正的 OkHttpClient）。直接在装饰器上读
        // 「interceptors」字段/方法全部失败（真机 logcat：interceptors(0 args) in class aq.g），此前 3 路径
        // 兜底并不生效。正确做法：沿 Call.Factory 装饰器链向下解包到真正的 okhttp3.OkHttpClient
        // （okhttp3 在本宿主**未混淆**，类名/字段名保持原名），把本模块拦截器注入其 interceptors 字段。
        // 该字段是 final List，用 setObjectField 整体替换成新列表（与旧方案一致）。失败容错跳不崩。
        runCatching {
            val clientClass = findClass("okhttp3.OkHttpClient")
            val realClient = unwrapToOkHttpClient(
                XposedHelpers.getObjectField(retrofit, "callFactory"), clientClass
            )
            if (realClient == null) {
                logI("addInterceptor skipped (no OkHttpClient in callFactory chain)")
                return@runCatching
            }
            val interceptorClass = findClass(Classname.INTERCEPTOR)
            val myInterceptor =
                Proxy.newProxyInstance(interceptorClass.classLoader, arrayOf(interceptorClass), this)
            val interceptors = XposedHelpers.getObjectField(realClient, "interceptors") as List<*>
            XposedHelpers.setObjectField(realClient, "interceptors", (interceptors + myInterceptor).toList())
            logI("addInterceptor OK: " + (interceptors.size + 1))
        }.onFailure {
            logI("addInterceptor skipped (field drift): " + it.message)
        }
    }

    /**
     * 沿着 Call.Factory 装饰器链（如 aq.g 包装 okhttp3.OkHttpClient）向下解包，返回真正的
     * okhttp3.OkHttpClient；找不到返回 null。只要目标类 / Call.Factory 接口名匹配即跟随。
     */
    private fun unwrapToOkHttpClient(start: Any?, clientClass: Class<*>): Any? {
        var obj = start
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        while (obj != null && seen.add(obj)) {
            if (clientClass.isInstance(obj)) return obj
            var next: Any? = null
            for (f in obj.javaClass.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                f.isAccessible = true
                val v = runCatching { f.get(obj) }.getOrNull() ?: continue
                if (clientClass.isInstance(v)) { next = v; break }
                // 仅跟随 Call.Factory 装饰器链，避免误入无关对象
                if (v.javaClass.interfaces.any { it.name == "okhttp3.Call\$Factory" }) { next = v; break }
            }
            obj = next
        }
        return obj
    }

    /**
     * 主动拉取用户资料（带限流）。
     *
     * ## 为什么要限流
     *
     * 本方法挂在**每个 okhttp 响应**后，而宿主一开机就有几十个请求。
     * 无限流会导致：
     *  - 每次响应都发 3 个 HTTP 请求 → 网络与线程雪崩；
     *  - 可能触发服务端风控。
     *
     * 所以三重约束：
     *  1. **只在已有 cookie 时**（没登录态去了也是 401）；
     *  2. **每进程最多 [MAX_FETCH_ATTEMPTS] 次**（成功一次后不再重复）；
     *  3. **两次之间至少 [FETCH_MIN_INTERVAL_MS]**。
     *
     * 且整体丢到**后台线程** —— 绝不能在 okhttp 拦截器线程里直接发网络请求
     * （那会串行阻塞宿主自己的请求）。
     */
    private fun maybeFetchUserProfile() {
        if (UserInfoStore.cookie.isBlank()) return
        if (profileFetched.get()) return
        val now = System.currentTimeMillis()
        if (now - lastProfileFetchAt < FETCH_MIN_INTERVAL_MS) return
        lastProfileFetchAt = now
        val n = profileFetchAttempts.incrementAndGet()
        if (n > MAX_FETCH_ATTEMPTS) return
        val single = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "AutoOral-UserProfile").apply { isDaemon = true }
        }
        single.execute {
            runCatching {
                val r = cn.nizou.sxd.util.UserProfileFetcher.fetchAll()
                logI("UserProfileFetcher #$n: $r")
                // 拿到「当前用户」就算成功，不再重试（子账号可能因设备链缺失拿不到，
                // 但那是另一条链路的问题，不该反复打网络）。
                if (r.contains("current=ok")) profileFetched.set(true)
            }.onFailure { logI("UserProfileFetcher #$n failed: ${it.message}") }
            runCatching { single.shutdown() }
        }
    }

    override fun invoke(proxy: Any?, method: Method, args: Array<out Any>?): Any? {
        if (method.name != "intercept") {
            return if (args == null) {
                method.invoke(this)
            } else {
                method.invoke(this, *args)
            }
        }
        val chain = args!![0]
        return intercept(chain)
    }

    private fun intercept(chain: Any): Any? {
        val request = XposedHelpers.callMethod(chain, "request")!!
        val httpUrl = XposedHelpers.callMethod(request, "url")!!
        val method = XposedHelpers.callMethod(request, "method").toString()
        val fullPath = XposedHelpers.callMethod(httpUrl, "encodedPath")?.toString() ?: "/"

        // AutoPK 原生链路：捕获 PK match 请求 pointId（纯只读，见 PkNativeSession），受 PkNativePrefs 控制
        runCatching {
            if (PkNativePrefs.enabled && fullPath.endsWith("/math/pk/match") && method == "POST") {
                val pointIdQuery = XposedHelpers.callMethod(httpUrl, "queryParameter", "pointId") as? String
                PkNativeSession.onMatchRequest(pointIdQuery)
            }
        }.onFailure { }

        // 1) 保持现有 isBackground 逻辑不破坏（自动上分）
        var req: Any = request
        if (Practice.autoHonor && fullPath.startsWith("/leo-math/android/exams") && method in arrayOf("POST", "PUT")) {
            req = buildIsBackground0(request)
        }
        // Host-confirmed endpoint: GET /leo-exam/android/paper/list uses provinceId.
        if (method == "GET" && fullPath == PAPER_LIST_PATH && ProvinceRegionPrefs.enabled) {
            ProvinceRegionPrefs.selectedProvinceId()?.let { provinceId ->
                req = buildProvinceId(req, provinceId)
                logI("province override: " + ProvinceRegionPrefs.selectedName + " -> " + provinceId)
            }
        }

        // 2) 通用抓包 / 改包（开关默认关；改包失败安全回落放行原请求）
        if (Packet.capture || Packet.rewrite) {
            PacketTool.processRequest(req, fullPath, method, classLoader, Packet.capture, Packet.writeFile)
                ?.let { req = it }
        }

        // 2.5) ★★ 2026-10-16 【发包】PK / 练习提交体原地改写
        //
        // 「提交画笔」连续两版失效的根因是方向错了：一直想在 H5 里找画板（实例在闭包、
        // 懒创建、练习页连 System.import 都没有）。pk-node 走的是另一条已被真机验证的路 ——
        // **不碰页面，直接改提交体**：密文 = XOR_keystream(gzip(json))，等长、无 AES。
        //
        // 所以这里在 okhttp 层原地解密 → 改成「全对 + 真实手写笔迹」→ 重加密。
        // 官方 JS 原文（exercise-legacy.C5DFMay0.js）：
        //   static postPkExerciseResult(t){ return n(t).then(t =>
        //     a.put("/leo-game-pk/{client}/math/pk/submit", t,
        //           {headers:{"content-type":"application/octet-stream"}})) }
        // 其中 n(t) 就是上面那个编码器；练习端点（/leo-math/android/exams/v2/）同源同编码。
        //
        // 任何一步失败都原样放行（PkSubmitPatcher 内部全程 runCatching），
        // 绝不发出服务端解不开的包。
        runCatching {
            if (PkInstantPrefs.submitPatch && method in arrayOf("PUT", "POST") && PkSubmitPatcher.isSubmitPath(fullPath)) {
                req = patchSubmitBody(req, fullPath, classLoader)
            }
        }.onFailure { logI("submit patch failed: ${it.message}") }

        // 3) proceed
        var response = XposedHelpers.callMethod(chain, "proceed", req)

        // 3.5) PK 秒结算 7 patch（MITM 移植，见 util/PkBundlePatcher.kt）：
        //      仅极速(QUICK)模式 + PK 相关 .js bundle 响应；对 body 文本做判题恒真/跳题0ms/
        //      OCR回调恒真等替换（进页即改源码，绕开 Vue3 closure 拿不到组件实例的问题）。
        runCatching {
            if (response != null && (PK.mode == AutoAnswerMode.QUICK || SimianV2AutomationPrefs.quickSubmit) && shouldPatchPkBundle(fullPath)) {
                val body = XposedHelpers.callMethod(response, "body")
                val text = XposedHelpers.callMethod(body, "string") as? String
                if (text != null) {
                    val (newJs, cnt) = PkBundlePatcher.patch(text)
                    if (cnt > 0) {
                        val newBody = rebuildResponseBody(response, newJs)
                        XposedHelpers.setObjectField(response, "body", newBody)
                        logI("PK bundle patched x$cnt: $fullPath")
                    }
                }
            }
        }.onFailure { logI("pk bundle patch failed: ${it.message}") }

        // 3.75) /paper/selectors returns the live FilterItem{id,name} mapping for provinces.
        runCatching {
            if (response != null && fullPath == PAPER_SELECTOR_PATH) {
                val body = XposedHelpers.callMethod(response, "peekBody", 1024L * 1024L)
                ProvinceRegionPrefs.captureSelectorMapping(XposedHelpers.callMethod(body, "string") as? String)
            }
        }.onFailure { logI("province selector capture failed: " + it.message) }

        // 4) 响应抓包（capture 开启才用 peekBody 读，不消费真正的 body 流）
        if (Packet.capture) {
            PacketTool.captureResponse(response!!, fullPath, method, Packet.writeFile)
        }

        // 5) 用户信息 + Cookie 采集（用户信息卡片数据源，peekBody 不消费 body 流）
        runCatching {
            if (response != null) {
                val headers = XposedHelpers.callMethod(response, "headers")
                val setCookie = XposedHelpers.callMethod(headers, "get", "Set-Cookie") as? String
                UserInfoStore.updateCookie(setCookie)
                if (fullPath.contains("user") || fullPath.contains("home") || fullPath.contains("account") || fullPath.contains("profile") || fullPath.contains("pk/home")) {
                    val body = XposedHelpers.callMethod(response, "peekBody", 1024L * 1024L)
                    val text = XposedHelpers.callMethod(body, "string") as? String
                    UserInfoStore.updateFromJson(text)
                }
                // ★★ 2026-10-16：拿到会话 cookie 后，**主动**去拉一次用户资料。
                //
                // 逆向自老挂（cn.apixiaoyuan.app）同款逻辑：不靠嗅探，直接拿
                // 模块抓到的 cookie 打官方接口（见 UserProfileFetcher）。
                // 被动嗅探会被残缺响应覆盖（真机日志同一秒三次写入，最后一条 uid 为空），
                // 主动拉取拿到的才是权威值。
                //
                // 三重限流：① 只在有 cookie 时；② 每进程最多 N 次；③ 两次之间最小间隔。
                maybeFetchUserProfile()
            }
            // 6) 推荐知识点自动记录（真自定义分数默认值）：App 首页自动请求
            // GET /leo-math/android/recommend/keypoint，返回第一个推荐知识点 keypointId + 每局题数
            if (fullPath.contains("/leo-math/android/recommend/keypoint")) {
                val body = XposedHelpers.callMethod(response, "peekBody", 1024L * 1024L)
                val text = XposedHelpers.callMethod(body, "string") as? String
                captureRecommendKeypoint(text)
            }
        }.onFailure {
            // 用户信息采集属可选功能，失败静默，不打扰正常请求
        }

        // AutoPK 原生链路：只读解析 PK match / history/detail 响应（明文 JSON 时才有 pkIdStr），受 PkNativePrefs 控制
        runCatching {
            if (PkNativePrefs.enabled && response != null && fullPath.contains("/leo-game-pk/") &&
                (fullPath.endsWith("/math/pk/match") || fullPath.endsWith("/math/pk/history/detail"))
            ) {
                val body = XposedHelpers.callMethod(response, "peekBody", 4L * 1024L * 1024L)
                val text = XposedHelpers.callMethod(body, "string") as? String
                PkNativeSession.onMatchResponse(text)
                // 战绩详情：有些版本 match 只给 id，对手信息在详情里
                if (fullPath.endsWith("/math/pk/history/detail")) {
                    PkNativeSession.onHistoryDetailResponse(text)
                }
            }
        }.onFailure { error -> logI("AutoPK response parse skipped: " + error.message) }

        return response
    }

    /**
     * 解析推荐知识点响应 `{"results":[{"name":"8、7、6加几","keypointId":41,"questionCnt":10,...}],...}`。
     *
     * 2026-10-01：由「只取第一条」改为**全量缓存**（`ScorePump.updateKeypointOptions`），
     * 供自定义分数页做知识点下拉 —— 与 pk-node 的能力对齐（不再需要手填 id / 盲扫）。
     * 第一条仍写入 `custom_score_keypoint` 作为默认值。
     */
    private fun captureRecommendKeypoint(text: String?) {
        if (text.isNullOrBlank()) return
        runCatching {
            val json = JSONObject(text)
            val results = json.optJSONArray("results") ?: return
            if (results.length() == 0) return
            val all = ArrayList<Triple<String, String, Int>>(results.length())
            for (i in 0 until results.length()) {
                val o = results.getJSONObject(i)
                val id = o.optInt("keypointId", 0)
                if (id <= 0) continue
                all += Triple(id.toString(), o.optString("name"), o.optInt("questionCnt", 0))
            }
            if (all.isEmpty()) return
            ScorePump.updateKeypointOptions(all)
            val first = results.getJSONObject(0)
            val kp = first.optInt("keypointId", 0)
            val cnt = first.optInt("questionCnt", 0)
            if (kp > 0) {
                SettingsPrefs.writeString("custom_score_keypoint", kp.toString())
                logI("recommend keypoint auto-recorded: id=$kp questionCnt=$cnt (options=${all.size})")
            }
            if (cnt > 0) {
                SettingsPrefs.writeString("custom_score_limit", cnt.toString())
            }
        }.onFailure {
            logI("captureRecommendKeypoint failed: ${it.message}")
        }
    }
    private fun buildProvinceId(request: Any, provinceId: Int): Any {
        val url = XposedHelpers.callMethod(request, "url")!!
        val urlBuilder = XposedHelpers.callMethod(url, "newBuilder")!!
        XposedHelpers.callMethod(urlBuilder, "setQueryParameter", "provinceId", provinceId.toString())
        val newBuilder = XposedHelpers.callMethod(request, "newBuilder")!!
        XposedHelpers.callMethod(newBuilder, "url", XposedHelpers.callMethod(urlBuilder, "build")!!)
        return XposedHelpers.callMethod(newBuilder, "build")!!
    }

    /** 把 exams 请求 query 加 isBackground=0。 */
    private fun buildIsBackground0(request: Any): Any {
        val url = XposedHelpers.callMethod(request, "url")!!
        val urlBuilder = XposedHelpers.callMethod(url, "newBuilder")!!
        XposedHelpers.callMethod(urlBuilder, "setQueryParameter", "isBackground", "0")
        val newUrl = XposedHelpers.callMethod(urlBuilder, "build")!!
        val newBuilder = XposedHelpers.callMethod(request, "newBuilder")!!
        XposedHelpers.callMethod(newBuilder, "url", newUrl)
        return XposedHelpers.callMethod(newBuilder, "build")!!
    }

    private companion object {
        const val PAPER_LIST_PATH = "/leo-exam/android/paper/list"
        const val PAPER_SELECTOR_PATH = "/leo-exam/android/paper/selectors"
    }

    /**
     * **发包**：把 PK / 练习提交体（密文）原地改成「全对 + 真实手写笔迹」。
     *
     * ## 为什么在 okhttp 层做（而不是在 H5 里）
     *
     * 页面自己的提交链是 `vt()` → `postPkExerciseResult(payload)`：
     *
     * ```js
     * o.status     = answer;                 // 1 = 对
     * o.userAnswer = recognizeResult;
     * o.script     = JSON.stringify(pathPoints);
     * o.curTrueAnswer = d.value;
     * ```
     *
     * 其中 `pathPoints` 来自**画板**。而画板这条路已被逐行读官方 JS + 真机日志双重否证：
     *  - `useRecognizeBoard` 的 `pad` 是模块级 ref，**实例在闭包里**，组件不暴露；
     *  - 画板**懒创建**，`initWritingPad(canvas)` 之后才有值；
     *  - 练习页是 Vue 2.7 传统打包，**没有 `System.import`**；
     *  - 2.0.8 那版注入脚本本身还有语法错（`padFrom` 缺闭合 `}`）→ 整段一句不执行。
     *
     * 于是改用 pk-node 的验证过的做法：**读到密文 → 自己填全对 + 自造真实笔迹**。
     * 页面完全无感（它照常发它自己的包，只是包里每题都成了对题）。
     *
     * ## 链路
     *
     * ```
     * Request.body → okio.Buffer(反射) → ByteArray（密文）
     *   → PkSubmitPatcher.decrypt → 明文 JSON
     *   → PkSubmitPatcher.rewrite → 全对 + script/curTrueAnswer
     *   → PkSubmitPatcher.encrypt → 新密文
     *   → 换掉 Request.body（保留原 content-type: octet-stream）
     * ```
     *
     * ## 失败语义
     *
     * 返回**原 request**（调用方拿到后照常 proceed），绝不让宿主请求因我们而失败。
     */
    private fun patchSubmitBody(request: Any, fullPath: String, classLoader: ClassLoader): Any {
        val body = XposedHelpers.callMethod(request, "body") ?: return request
        val bytes = readRequestBodyBytes(body, classLoader) ?: return request
        if (!PkSubmitPatcher.looksEncrypted(bytes)) {
            logI("submit patch: 请求体不是已知编码（${bytes.size}B），放行 —— $fullPath")
            return request
        }
        val (plain, off) = PkSubmitPatcher.decrypt(bytes) ?: run {
            logI("submit patch: 解密失败（${bytes.size}B），放行")
            return request
        }
        if (off != 0) {
            // 前缀非 0 = 密文前面还有我们没建模的字节，重建必然对不上 → 放行。
            logI("submit patch: 密文前缀 offset=$off ≠ 0，放弃改写（避免发出服务端解不开的包）")
            return request
        }
        val parsed = runCatching { String(plain, Charsets.UTF_8) }.getOrNull() ?: return request
        val isPk = PkSubmitPatcher.isPkSubmitPath(fullPath)
        val rewritten = if (isPk) PkSubmitPatcher.rewrite(parsed, instant = PkInstantPrefs.enabled)
        else PkSubmitPatcher.rewritePractice(parsed)
        if (rewritten == null) {
            logI("submit patch: 提交体不符合预期结构（未找到 questions/答案源），放行 —— $fullPath")
            return request
        }
        val (newJson, result) = rewritten
        val cipher = PkSubmitPatcher.encrypt(newJson.toByteArray(Charsets.UTF_8)) ?: run {
            logI("submit patch: 重加密失败，放行")
            return request
        }
        logI(
            "submit patch ✓ $fullPath 每题全对 ${result.questionCnt} 题 / 笔迹 ${result.strokePoints} 点 / " +
                "明文 ${plain.size}B → ${newJson.toByteArray(Charsets.UTF_8).size}B / 密文 ${bytes.size}B → ${cipher.size}B"
        )
        return replaceRequestBody(request, cipher, classLoader) ?: request
    }

    /** 反射读 RequestBody 字节（RequestBody.writeTo(okio.Buffer) → readByteString）。 */
    private fun readRequestBodyBytes(body: Any, classLoader: ClassLoader): ByteArray? = runCatching {
        val bufferClass = Class.forName("okio.Buffer", false, classLoader)
        val buffer = bufferClass.getDeclaredConstructor().newInstance()
        XposedHelpers.callMethod(body, "writeTo", buffer)
        val byteString = XposedHelpers.callMethod(buffer, "readByteString")
        XposedHelpers.callMethod(byteString, "toByteArray") as ByteArray
    }.getOrNull()

    /**
     * 用新密文替换 Request.body（保留原 method 与 content-type）。
     *
     * 实现与 [PacketTool.wrapBody] 同款：把字节包成实现 `okhttp3.RequestBody` 的 Proxy，
     * `writeTo` 时重放字节、`contentLength` 返回长度、`contentType` 透传原值。
     */
    private fun replaceRequestBody(request: Any, bytes: ByteArray, classLoader: ClassLoader): Any? = runCatching {
        val bodyInterface = Class.forName("okhttp3.RequestBody", false, classLoader)
        val original = XposedHelpers.callMethod(request, "body")
        val proxy = Proxy.newProxyInstance(
            classLoader, arrayOf(bodyInterface)
        ) { _, m, args ->
            when (m.name) {
                "contentType" -> if (original != null) XposedHelpers.callMethod(original, "contentType") else null
                "contentLength" -> bytes.size.toLong()
                "writeTo" -> {
                    XposedHelpers.callMethod(args!![0], "write", bytes)
                    null
                }
                "isOneShot", "isDuplex" -> false
                "toString" -> "PkSubmitPatchedBody(${bytes.size}B)"
                else -> null
            }
        }
        val method = XposedHelpers.callMethod(request, "method").toString()
        val builder = XposedHelpers.callMethod(request, "newBuilder")!!
        XposedHelpers.callMethod(builder, "method", method, proxy)
        XposedHelpers.callMethod(builder, "build")
    }.getOrNull()

    /** PK 相关前端 JS bundle（leo-web-oral-pk / leo-web-math-exercise / animation-oral 下的 .js）。 */
    private fun shouldPatchPkBundle(path: String): Boolean {
        val pkPage = path.contains("leo-web-oral-pk") ||
            path.contains("leo-web-math-exercise") ||
            path.contains("animation-oral")
        val jsFile = path.endsWith(".js") || path.contains(".js?")
        return pkPage && jsFile
    }

    /**
     * 反射重建 okhttp3.ResponseBody（避免模块直接依赖 okhttp 类型；兼容 3.x static create /
     * 4.x Companion.create）。替换原 body 字段（private final，反射 setAccessible 可改）。
     */
    private fun rebuildResponseBody(response: Any, newText: String): Any {
        val body = XposedHelpers.callMethod(response, "body")
        val contentType = XposedHelpers.callMethod(body, "contentType")
        val mediaTypeClass = Class.forName("okhttp3.MediaType")
        val create = runCatching {
            Class.forName("okhttp3.ResponseBody\$Companion")
                .getMethod("create", mediaTypeClass, String::class.java)
        }.getOrElse {
            Class.forName("okhttp3.ResponseBody")
                .getMethod("create", mediaTypeClass, String::class.java)
        }
        create.isAccessible = true
        return create.invoke(null, contentType, newText)
    }
}