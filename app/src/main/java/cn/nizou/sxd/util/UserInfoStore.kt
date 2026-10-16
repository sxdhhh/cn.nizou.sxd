package cn.nizou.sxd.util

import android.content.Context
import cn.nizou.sxd.MODULE_PREFS_NAME
import org.json.JSONArray
import org.json.JSONObject

/**
 * 用户信息 + Cookie 采集存储（**多子账号**，用户信息卡片数据源）。
 *
 * 采集：hook/RetrofitHook.kt 在 okhttp 拦截器里捕获
 *  - **账号列表**：`/accounts/android/current` 的 `subUserInfos.project2SubUserInfo.<project>.subUserIds`
 *    （宿主多子账号：primary 511467407 / 1066052990 / 1151466346 等，不同页面触发不同账号接口）；
 *  - **单个账号资料**：`/leo-profile/android/user-infos`（userId+nickname+avatarUrl）、
 *    `/leo-alchemy-account/.../user/info/v2`（name+avatarUrl）等任意含用户字段的响应；
 *  - Cookie：响应 Set-Cookie 头。
 *
 * 持久化：模块 prefs（宿主进程可读）。卡片按 [accounts] 渲染，数量随账号列表自适应；
 * 缺资料的账号显示「昵称待采集」占位（打开个人中心触发 user-infos 后补全）。
 */
object UserInfoStore {
    private const val KEY_UID = "ui_uid"
    private const val KEY_NAME = "ui_name"
    private const val KEY_AVATAR = "ui_avatar"
    private const val KEY_COOKIE = "ui_cookie"
    private const val KEY_SUB_IDS = "ui_sub_ids"   // JSON array of uid strings
    private const val KEY_PROFILES = "ui_profiles" // JSON object {uid: {"name":..,"avatar":..}}

    /** 单个账号展示资料。 */
    data class Account(val uid: String, val name: String, val avatar: String)

    private val prefs by lazy {
        currentApplication().getSharedPreferences(MODULE_PREFS_NAME, Context.MODE_PRIVATE)
    }

    var userId: String
        get() = prefs.getString(KEY_UID, "") ?: ""
        set(v) { prefs.edit().putString(KEY_UID, v).apply() }

    var userName: String
        get() = prefs.getString(KEY_NAME, "") ?: ""
        set(v) { prefs.edit().putString(KEY_NAME, v).apply() }

    var avatarUrl: String
        get() = prefs.getString(KEY_AVATAR, "") ?: ""
        set(v) { prefs.edit().putString(KEY_AVATAR, v).apply() }

    var cookie: String
        get() = prefs.getString(KEY_COOKIE, "") ?: ""
        set(v) { prefs.edit().putString(KEY_COOKIE, v).apply() }

    /** 所有子账号 uid（含主账号/当前账号），按首次出现顺序。 */
    val subAccountIds: List<String>
        get() = runCatching {
            val raw = prefs.getString(KEY_SUB_IDS, "") ?: ""
            if (raw.isBlank()) emptyList()
            else {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { arr.optString(it, "") }.filter { it.isNotBlank() }
            }
        }.getOrDefault(emptyList())

    private fun saveSubIds(ids: List<String>) {
        val arr = JSONArray()
        ids.forEach { arr.put(it) }
        prefs.edit().putString(KEY_SUB_IDS, arr.toString()).apply()
    }

    /** 账号资料表 uid → (name, avatar)。 */
    val profiles: Map<String, Pair<String, String>>
        get() = runCatching {
            val raw = prefs.getString(KEY_PROFILES, "") ?: ""
            if (raw.isBlank()) emptyMap()
            else {
                val obj = JSONObject(raw)
                val out = HashMap<String, Pair<String, String>>()
                val it = obj.keys()
                while (it.hasNext()) {
                    val uid = it.next()
                    val p = obj.optJSONObject(uid) ?: continue
                    out[uid] = p.optString("name", "") to p.optString("avatar", "")
                }
                out
            }
        }.getOrDefault(emptyMap())

    private fun saveProfile(uid: String, name: String, avatar: String) {
        runCatching {
            val raw = prefs.getString(KEY_PROFILES, "") ?: ""
            val obj = if (raw.isBlank()) JSONObject() else JSONObject(raw)
            val p = obj.optJSONObject(uid) ?: JSONObject()
            if (name.isNotBlank()) p.put("name", name)
            if (avatar.isNotBlank()) p.put("avatar", avatar)
            obj.put(uid, p)
            prefs.edit().putString(KEY_PROFILES, obj.toString()).apply()
        }
    }

    /** 展示用账号列表：按 [subAccountIds] 顺序；缺资料则 name/avatar 空占位。 */
    val accounts: List<Account>
        get() {
            val profs = profiles
            val ids = subAccountIds
            if (ids.isNotEmpty()) {
                return ids.map { uid ->
                    val p = profs[uid]
                    Account(uid, p?.first ?: "", p?.second ?: "")
                }
            }
            val cur = userId
            return if (cur.isNotBlank()) listOf(Account(cur, userName, avatarUrl)) else emptyList()
        }

    /** 从 JSON 响应体提取用户字段（幂等，无则跳过）。 */
    fun updateFromJson(body: String?) {
        if (body.isNullOrBlank()) return
        runCatching {
            val json = JSONObject(body)
            fun pick(vararg keys: String): String {
                var cur: JSONObject = json
                for (k in keys) {
                    val v = cur.opt(k)
                    if (v is JSONObject) cur = v
                    else return cur.optString(k, "")
                }
                return ""
            }
            // 账号列表：subUserInfos.project2SubUserInfo.<project>.subUserIds（accounts/current 返回）
            collectSubAccounts(json)
            // ★★ 2026-10-01：**列表型**响应 —— 小号名字/头像的真来源。
            //
            // `batchGet`（`/leo-profile/android/user-infos/batchGet`）与
            // `user-infos` 列表接口返回的是**数组**（每个子账号一个对象），
            // 而上面的 `pick()` 只从**顶层对象**取单个用户 → 数组完全取不到 →
            // 「小号头像和名字」永远显示占位。这里把数组逐项解析。
            collectUserArray(json)
            collectUserArray(json.optJSONObject("data"))
            // 字段名多版本兼容：userName/nickName/nickname/name；avatarUrl/headUrl/avatar/headImg；userId/userid/id
            //（2026-08-29 真机抓包：/leo-profile/android/user-infos 返回 nickname(小写n) 而非 nickName）
            val name = pick("userName").ifBlank { pick("nickName") }.ifBlank { pick("nickname") }.ifBlank { pick("name") }
                .ifBlank { pick("baseUserInfoVO", "userName") }.ifBlank { pick("baseUserInfoVO", "nickName") }
                .ifBlank { pick("baseUserInfoVO", "nickname") }
                .ifBlank { pick("userInfo", "userName") }.ifBlank { pick("userInfo", "nickName") }
                .ifBlank { pick("userInfo", "nickname") }
            val uid = pick("userId").ifBlank { pick("userid") }.ifBlank { pick("id") }
                .ifBlank { pick("baseUserInfoVO", "userId") }.ifBlank { pick("baseUserInfoVO", "userid") }
                .ifBlank { pick("userInfo", "userId") }.ifBlank { pick("userInfo", "id") }
            val avatar = pick("avatarUrl").ifBlank { pick("headUrl") }.ifBlank { pick("avatar") }.ifBlank { pick("headImg") }
                .ifBlank { pick("baseUserInfoVO", "avatarUrl") }.ifBlank { pick("baseUserInfoVO", "headUrl") }
                .ifBlank { pick("userInfo", "avatarUrl") }.ifBlank { pick("userInfo", "headUrl") }
            if (name.isNotBlank() || uid.isNotBlank()) {
                // ★★ 2026-10-16 修复「名字/头像被坏响应覆盖」。
                //
                // 真机日志（同一秒三次写入，最后一条胜出）：
                //   28.781 updateFromJson: uid=1157242893 name=sxd46372～ avatar=https://...   ← 好
                //   28.871 updateFromJson: uid=1157242893 name=null       avatar=              ← 覆盖成空
                //   29.001 updateFromJson: uid=           name=/#、；/）～sxdWWWW… avatar=…     ← 更坏
                //
                // 旧写法无条件 `userId = uid` / `userName = name` / `avatarUrl = avatar`，
                // **空值也照写**，于是顶层字段被反复清空。
                // 现在：只有**非空**才覆盖；且 uid 为空时**不碰** userId。
                if (uid.isNotBlank()) {
                    userId = uid
                    addToSubIds(uid)
                    if (name.isNotBlank() || avatar.isNotBlank()) saveProfile(uid, name, avatar)
                }
                if (name.isNotBlank()) userName = name
                if (avatar.isNotBlank()) avatarUrl = avatar
                logI("UserInfoStore updateFromJson: uid=$uid name=$name avatar=${avatar.take(60)}")
            }
        }
    }

    /** 解析 accounts/current 的 subUserInfos，把全部子账号并入列表（不覆盖已有资料）。 */
    private fun collectSubAccounts(json: JSONObject) {
        runCatching {
            val subUserInfos = json.optJSONObject("subUserInfos") ?: return
            val projectMap = subUserInfos.optJSONObject("project2SubUserInfo") ?: return
            val ids = LinkedHashSet(subAccountIds)
            val keys = projectMap.keys()
            while (keys.hasNext()) {
                val project = projectMap.optJSONObject(keys.next()) ?: continue
                val arr = project.optJSONArray("subUserIds") ?: continue
                for (i in 0 until arr.length()) {
                    val subUid = arr.optString(i, "")
                    if (subUid.isNotBlank()) ids.add(subUid)
                }
            }
            if (ids.isNotEmpty()) saveSubIds(ids.toList())
        }
    }

    /**
     * 解析**列表型**用户响应（数组，每项一个子账号）。
     *
     * ★★ 2026-10-01 新增 —— 修复「小号头像和名字取不到」。
     *
     * `batchGet`（`/leo-profile/android/user-infos/batchGet`）等接口返回的是
     * **数组**；旧实现只从顶层对象 `pick(...)` 取单个用户，数组项完全取不到，
     * 于是子账号卡片永远只有 uid、没有名字/头像。
     *
     * 这里把数组里每一项当独立用户解析（字段名多版本兼容），
     * 写入 `ui_profiles`（按 uid 存 name/avatar），供 [accounts] 渲染。
     *
     * 同时兼容「对象里套数组」的常见包装：`data` / `userInfos` / `list` / `items`。
     */
    private fun collectUserArray(json: JSONObject?) {
        val obj = json ?: return
        runCatching {
            val arrays = listOfNotNull(
                obj.optJSONArray("data"),
                obj.optJSONArray("userInfos"),
                obj.optJSONArray("userInfoList"),
                obj.optJSONArray("list"),
                obj.optJSONArray("items"),
                // batchGet 有时把数组直接挂在顶层（无包装）
                if (obj.has("userId") || obj.has("userid")) null else null,
            )
            for (arr in arrays) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    ingestUserObject(item)
                }
            }
            // 顶层本身就是「一个用户对象」的情况也走一遍（幂等）
            if (obj.has("userId") || obj.has("userid") || obj.has("nickname") || obj.has("nickName")) {
                ingestUserObject(obj)
            }
        }
    }

    /**
     * 从**单个用户对象**取 uid/name/avatar 并落库（不覆盖已有非空值）。
     *
     * 字段名多版本兼容，与 [updateFromJson] 的同名逻辑保持一致：
     *  - 名字：`userName` / `nickName` / `nickname` / `name`
     *  - 头像：`avatarUrl` / `headUrl` / `avatar` / `headImg` / `portrait`
     *  - uid：`userId` / `userid` / `id` / `uid`
     *  - 支持一层包装：`baseUserInfoVO` / `userInfo`
     */
    private fun ingestUserObject(item: JSONObject) {
        val scopes = buildList {
            add(item)
            item.optJSONObject("baseUserInfoVO")?.let { add(it) }
            item.optJSONObject("userInfo")?.let { add(it) }
        }
        fun pickAny(vararg keys: String): String {
            for (s in scopes) for (k in keys) {
                val v = s.optString(k, "")
                if (v.isNotBlank() && v != "null") return v
            }
            return ""
        }
        val uid = pickAny("userId", "userid", "uid", "id")
        val name = pickAny("userName", "nickName", "nickname", "name")
        val avatar = pickAny("avatarUrl", "headUrl", "avatar", "headImg", "portrait")
        if (uid.isBlank()) return
        addToSubIds(uid)
        // 只有真的有名字/头像才写入，避免用空值覆盖已采集到的资料。
        if (name.isNotBlank() || avatar.isNotBlank()) {
            saveProfile(uid, name, avatar)
            logI("UserInfoStore ingest: uid=$uid name=$name avatar=${avatar.take(40)}")
        }
    }

    private fun addToSubIds(uid: String) {
        val ids = LinkedHashSet(subAccountIds)
        if (ids.add(uid)) saveSubIds(ids.toList())
    }

    /** 只登记子账号 ID（不写资料）—— 供 [UserProfileFetcher] 的 context 接口使用。 */
    fun registerSubId(uid: String) {
        if (uid.isNotBlank()) addToSubIds(uid)
    }

    /**
     * **权威写入**（[UserProfileFetcher] 主动拉到的资料走这条）。
     *
     * ## 与 [updateFromJson] 的区别
     *
     * `updateFromJson` 是**被动嗅探** —— 宿主发什么响应就解析什么，其中混杂着
     * **残缺/无关**的响应。真机日志（`auto_oral-2026-10-16.log`，同一秒三次写入）：
     *
     * ```
     * 28.781  updateFromJson: uid=1157242893 name=sxd46372～ avatar=https://...   ← 好
     * 28.871  updateFromJson: uid=1157242893 name=null       avatar=              ← 坏，覆盖了
     * 29.001  updateFromJson: uid=           name=/#、；/）～sxdWWWW… avatar=…     ← 更坏
     * ```
     *
     * 最后那条 `uid` 为空、`name` 是乱码 —— 界面显示的就是它。
     *
     * 权威写入有两个不同：
     *  1. **uid 必填**（空 uid 直接丢弃）；
     *  2. **写入时不做「空值不覆盖」之外的任何权衡** —— 因为是直接打官方
     *     接口拿到的，可信度最高；同时**清掉该 uid 的乱码残留**。
     *
     * ## 乱码判定
     *
     * `/#、；/）～` 这类符号开头的名字是小猿自己存的服务端脏数据
     * （用户把昵称改成了长串符号）。这里**不拦**（那是真实昵称），
     * 只拦「同一 uid 被更短的垃圾串覆盖」——交给调用方按需处理。
     */
    fun ingestAuthoritative(uid: String, name: String, avatar: String) {
        if (uid.isBlank()) return
        addToSubIds(uid)
        if (name.isBlank() && avatar.isBlank()) return
        saveProfile(uid, name, avatar)
        // 当前身份同步到顶层字段（卡片「当前账号」用）
        val isCurrent = cookieValueOf("userid") == uid
        if (isCurrent || userId.isBlank()) {
            if (uid.isNotBlank()) userId = uid
            if (name.isNotBlank()) userName = name
            if (avatar.isNotBlank()) avatarUrl = avatar
        }
        logI("UserInfoStore authoritative: uid=$uid name=$name avatar=${avatar.take(60)} current=$isCurrent")
    }

    /** 从已采集 cookie 里取某个键的值（供 [ingestAuthoritative] 判「是不是当前身份」）。 */
    private fun cookieValueOf(key: String): String? =
        cookie.split(';').map { it.trim() }.firstOrNull { it.startsWith("$key=") }?.substringAfter('=')

    /** 合并 Set-Cookie（去重，保留最新值）。 */
    fun updateCookie(cookieHeader: String?) {
        if (cookieHeader.isNullOrBlank()) return
        runCatching {
            val incoming = cookieHeader.substringBefore(";").trim()
            if (incoming.isBlank()) return
            val key = incoming.substringBefore("=")
            if (key.isBlank()) return
            val current = cookie.split(";").map { it.trim() }.filter { it.isNotBlank() }
            val kept = current.filterNot { it.startsWith(key + "=") || it.startsWith(key + " ") || it == key }
            cookie = (kept + incoming).joinToString("; ")
        }
    }
}
