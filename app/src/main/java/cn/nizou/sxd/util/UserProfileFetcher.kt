package cn.nizou.sxd.util

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * 用户资料拉取器 —— **逆向自老挂（cn.apixiaoyuan.app）同款逻辑**。
 *
 * ## 为什么要它（2026-10-16）
 *
 * 之前模块的身份只靠 `RetrofitHook` **被动嗅探**宿主响应，有两个硬伤：
 *
 * 1. **被后到的坏响应覆盖**。真机日志（`auto_oral-2026-10-16.log`）：
 *    ```
 *    20:17:28.780  UserInfoStore ingest: uid=1157242893 name=sxd46372～ avatar=https://.../16a9fd0c5
 *    20:17:28.781  UserInfoStore updateFromJson: uid=1157242893 name=sxd46372～ avatar=https://...   ← 好
 *    20:17:28.871  UserInfoStore updateFromJson: uid=1157242893 name=null avatar=                        ← 坏，覆盖了
 *    20:17:29.001  UserInfoStore updateFromJson: uid= name=/#、；/）～sxdWWWW... avatar=https://leon...  ← 更坏
 *    ```
 *    同一秒里三次写入，最后一次的 `uid` 是**空的**、`name` 是一串乱码。
 *    界面最终显示的就是这条 —— 名字/头像因此「时好时坏、经常不对」。
 *
 * 2. **要等宿主自己发请求**。宿主没打开个人中心就永远采不到。
 *
 * ## 老挂的做法（本类逐条对齐）
 *
 * 老挂不靠嗅探，而是**拿会话 cookie 主动请求**：
 *
 * | 用途 | 接口 | 域 | 需要设备链 |
 * |---|---|---|---|
 * | 当前用户资料 | `GET /profile/android/user-info` | **账号域** `ape-api.yuanfudao.com` | ❌ 不需要 |
 * | 子账号列表（名字+头像） | `GET /leo-profile/android/user-infos/batchGet` | 主域 | ✅ 需要 |
 * | 子账号 ID 列表 | `GET /leo-profile/api/user-infos/context` | 主域 | ❌ 不需要 |
 *
 * 老挂源码（`SessionStore` KDoc + `YtkUserCenterApiService` + `SubAccountApiService`）：
 *
 * ```kotlin
 * // 账号域，不需要设备链 —— 回填昵称/头像的可靠通道
 * @GET("/profile/android/user-info") suspend fun getUserProfile(@Query("YFD_U") yfdU: Long?): UserProfileVO
 * // {userId, nickname, avatarId, grade}；avatarUrl = "https://leo-online.fbcontent.cn/leo-gallery/$avatarId"
 *
 * // 主域，**无参**，按 cookie 返回谁名下就返回谁 —— 名字头像的真来源
 * @GET("/leo-profile/android/user-infos/batchGet") suspend fun getSubAccounts(): List<UserVO>
 * ```
 *
 * ## 关键约束（照抄老挂踩过的坑）
 *
 * - **`avatarId` 只是文件名**，要拼 CDN 前缀 `https://leo-online.fbcontent.cn/leo-gallery/`
 *   才是完整 URL（老挂 `UserProfileVO.avatarUrl` 逐字如此）。
 * - **`batchGet` 无任何参数**。老挂注释明确写过：早先多传 `userIds` 是错的，
 *   而且那个字段在 3.141.1 dex 里根本不存在 → ID 恒空 → 接口从不被调用。
 * - 请求带 `YFD_U` 查询参数（业务参数，不是 cookie）。
 *
 * ## 为什么不引入 OkHttp
 *
 * 模块目标是**零依赖**（宿主有自己的 okhttp，模块直接用 `HttpURLConnection`
 * 已足够 —— 这两个接口都是小 JSON，无重定向、无流式需求）。
 */
object UserProfileFetcher {

    /** 账号域（对齐老挂 `BASE_YTK`）。不需要设备链。 */
    private const val HOST_YTK = "https://ape-api.yuanfudao.com"
    /** 主域（对齐老挂 `BASE_LEO`）。 */
    private const val HOST_LEO = "https://xyks.yuanfudao.com"
    /** 头像 CDN 前缀（老挂 `UserProfileVO.avatarUrl` 逐字）。 */
    const val AVATAR_CDN = "https://leo-online.fbcontent.cn/leo-gallery/"

    /** 超时（毫秒）——这两个接口都很快，短超时避免占线程。 */
    private const val CONNECT_TIMEOUT = 6000
    private const val READ_TIMEOUT = 8000

    /**
     * 拉「当前用户」资料并通过 [UserInfoStore] 落库。
     *
     * 走**账号域** `GET /profile/android/user-info?YFD_U=<uid>`：
     * 老挂实测该接口**不需要设备链**（`batchGet` 需设备链且常 417），
     * 是回填昵称/头像最可靠的通道。
     *
     * @param yfdU 当前身份（取自 cookie `userid`）
     * @return 是否成功拉到并写入
     */
    fun fetchCurrentUser(yfdU: String?): Boolean {
        if (yfdU.isNullOrBlank()) return false
        val json = getJson("$HOST_YTK/profile/android/user-info?YFD_U=$yfdU") ?: return false
        val uid = json.optStringOrNum("userId").ifBlank { yfdU }
        val name = json.optString("nickname").takeIf { it.isNotBlank() && it != "null" } ?: ""
        // ★ avatarId 只是文件名，必须拼 CDN 前缀（照抄老挂）
        val avatarId = json.optString("avatarId").takeIf { it.isNotBlank() && it != "null" }
        val avatar = avatarId?.let { AVATAR_CDN + it } ?: ""
        if (name.isBlank() && avatar.isBlank()) return false
        UserInfoStore.ingestAuthoritative(uid = uid, name = name, avatar = avatar)
        return true
    }

    /**
     * 拉「全部子账号」通过 [UserInfoStore] 落库。
     *
     * 走主域 `GET /leo-profile/android/user-infos/batchGet`，**无参数**
     * （老挂注释：服务端按当前 cookie 决定返回谁名下账号，客户端不该传 userIds）。
     *
     * @return 实际写入的账号数
     */
    fun fetchSubAccounts(yfdU: String?): Int {
        val arr = getJsonArray("$HOST_LEO/leo-profile/android/user-infos/batchGet") ?: return 0
        var n = 0
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (ingestOne(item)) n++
        }
        return n
    }

    /**
     * 拉「子账号 ID 列表」。
     *
     * 走主域 `GET /leo-profile/api/user-infos/context` —— 老挂实测
     * **不需要设备链**，是「无设备链也能知道有哪些子账号」的唯一通道：
     * ```json
     * {"deviceId":0,"originUserId":511467407,"ytkUserId":511467407,
     *  "primarySubUserId":511467407,"allSubUserIds":[511467407,1066052990,1155551346]}
     * ```
     */
    fun fetchSubAccountIds(): Int {
        val json = getJson("$HOST_LEO/leo-profile/api/user-infos/context?_productId=241") ?: return 0
        val arr = json.optJSONArray("allSubUserIds") ?: return 0
        var n = 0
        for (i in 0 until arr.length()) {
            val id = arr.optStringOrNum(i)
            if (id.isNotBlank()) { UserInfoStore.registerSubId(id); n++ }
        }
        return n
    }

    /**
     * 一次拉齐（当前用户 + 子账号列表 + ID 列表）。
     *
     * 三个接口都**独立容错** —— 任一失败不影响其余，且全部失败也只是没数据，
     * 不抛异常（调用方在宿主主线程之外的线程跑）。
     *
     * @return 三段的成功情况，便于日志定位
     */
    fun fetchAll(): String {
        val cookie = UserInfoStore.cookie.takeIf { it.isNotBlank() }
        if (cookie == null) return "no-cookie"
        val yfdU = cookieValue(cookie, "userid")
        val a = runCatching { fetchCurrentUser(yfdU) }.getOrDefault(false)
        val b = runCatching { fetchSubAccounts(yfdU) }.getOrDefault(0)
        val c = runCatching { fetchSubAccountIds() }.getOrDefault(0)
        return "current=${if (a) "ok" else "miss"} sub=$b ids=$c"
    }

    // ---------------------------------------------------------------
    // HTTP（用会话 cookie，与老挂的 AuthInterceptor 等价语义）
    // ---------------------------------------------------------------

    private fun getJson(url: String): JSONObject? = runCatching {
        val text = get(url) ?: return null
        JSONObject(text)
    }.getOrNull()

    private fun getJsonArray(url: String): JSONArray? = runCatching {
        val text = get(url) ?: return null
        val t = text.trim()
        // batchGet 可能直接返回数组，也可能包在 data / 对象里
        if (t.startsWith("[")) JSONArray(t)
        else JSONObject(t).let { it.optJSONArray("data") ?: it.optJSONArray("userInfos") }
    }.getOrNull()

    /**
     * 发 GET 并读回文本。
     *
     * cookie 来自 [UserInfoStore]（模块从宿主所有响应里拼起来的会话）。
     * 这正是「通过模块抓取的 cookie 获取头像/子账号/名字」的落点。
     */
    private fun get(url: String): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT
            readTimeout = READ_TIMEOUT
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json, text/plain, */*")
            setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            // 与宿主一致的 UA 形态，避免被风控按「陌生客户端」拦
            setRequestProperty(
                "User-Agent",
                "Leo/" + (runCatching { android.os.Build.VERSION.SDK_INT }.getOrDefault(30)) +
                    " (" + android.os.Build.MODEL + "; Android " + android.os.Build.VERSION.RELEASE + "; Scale/3.25)"
            )
            UserInfoStore.cookie.takeIf { it.isNotBlank() }?.let {
                setRequestProperty("Cookie", it)
            }
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use(BufferedReader::readText) ?: ""
            logI("UserProfileFetcher: $code ${url.substringBefore('?')} len=${text.length}")
            if (code in 200..299) text else null
        } finally {
            runCatching { conn.disconnect() }
        }
    }.onFailure { logI("UserProfileFetcher failed: ${it.message}") }.getOrNull()

    // ---------------------------------------------------------------
    // 解析工具
    // ---------------------------------------------------------------

    /** 从 `a=b; c=d` 里取某个 cookie 的值。 */
    fun cookieValue(cookieHeader: String, name: String): String? =
        cookieHeader.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotBlank() }

    /** 从**单个**子账号对象取 uid/name/avatar 并落库。 */
    private fun ingestOne(item: JSONObject): Boolean {
        val scopes = buildList {
            add(item)
            item.optJSONObject("baseUserInfoVO")?.let { add(it) }
            item.optJSONObject("userInfo")?.let { add(it) }
        }
        fun pick(vararg keys: String): String {
            for (s in scopes) for (k in keys) {
                val v = s.optStringOrNum(k)
                if (v.isNotBlank() && v != "null") return v
            }
            return ""
        }
        val uid = pick("userId", "userid", "uid", "id")
        if (uid.isBlank()) return false
        val name = pick("userName", "nickName", "nickname", "name")
        var avatar = pick("avatarUrl", "headUrl", "avatar", "headImg", "portrait")
        // avatarId 是文件名 → 补 CDN 前缀（老挂同款）
        if (avatar.isNotBlank() && !avatar.startsWith("http")) avatar = AVATAR_CDN + avatar
        UserInfoStore.ingestAuthoritative(uid, name, avatar)
        return name.isNotBlank() || avatar.isNotBlank()
    }

    /** JSONObject.optString 对数字值会返回 ""，这里补一个「数字也当字符串」的取法。 */
    private fun JSONObject.optStringOrNum(key: String): String {
        if (!has(key) || isNull(key)) return ""
        val v = opt(key) ?: return ""
        return if (v is Number) v.toString() else v.toString().takeIf { it != "null" } ?: ""
    }

    private fun JSONArray.optStringOrNum(index: Int): String {
        val v = opt(index) ?: return ""
        return if (v is Number) v.toString() else v.toString().takeIf { it != "null" } ?: ""
    }
}
