package cn.nizou.sxd.hook

import cn.nizou.sxd.util.logI
import org.json.JSONObject

/**
 * 原生 PK 会话跟踪（AutoPK 原生链路，见 记忆/07 与 交接文档）。
 *
 * 挂在通用 Retrofit 拦截器（[RetrofitHook]）上，只读捕获本局 PK 的
 *   - match 请求 pointId / 响应 pkIdStr、**对手昵称 + 对手头像**、题目数 N
 *   - submit 请求/响应的 costTime 与本局状态
 *   - history/detail 响应的对手与结果
 * 不做任何网络主动调用，不改请求/响应，纯加性、失败静默。
 *
 * 线程：模块 hook 层与宿主主线程都可能触碰；所有字段 @Volatile 保证可见性，
 * 不做跨字段一致性承诺（每次读取现用值即可）。
 *
 * ## ★★ 2026-10-16 新增：[opponentAvatar] / [opponentUid] / [newMatchSeq]
 *
 * 「自动识别新对局」的判据是 **pkIdStr 变化**（[newMatchSeq] 递增）。
 * 对手信息字段名在不同版本/接口下不一样，所以这里做**多字段候选**解析
 * （`opponent` / `opponentUser` / `pkOpponent` / 顶层 `opponentName` …），
 * 而不是写死一个名字 —— 写死必随版本漂移失效。
 */
object PkNativeSession {
    @Volatile private var pkIdStr: String? = null
    @Volatile private var pointId: String? = null
    @Volatile private var opponentName: String? = null
    @Volatile private var opponentAvatar: String? = null
    @Volatile private var opponentUid: String? = null
    @Volatile private var questionCount: Int = 0
    @Volatile private var submittedCostTime: Long = 0L
    @Volatile private var warnOnce = false

    /**
     * 新对局序号 —— 每识别到**新的 pkIdStr** 就 +1。
     *
     * [cn.nizou.sxd.hook.SimianV2PkAutomation] 用它判断「是不是换了一局」
     * （同局重复的 match 响应不应触发第二次提交）。
     */
    @Volatile private var newMatchSeq: Long = 0L

    /** 最近一局的对局 ID（result.html?pkIdStr= 同源）。 */
    val currentPkId: String? get() = pkIdStr
    val currentPointId: String? get() = pointId
    val currentOpponent: String? get() = opponentName
    /** 对手头像完整 URL（可能为空 —— 接口有时只给 avatarId）。 */
    val currentOpponentAvatar: String? get() = opponentAvatar
    val currentOpponentUid: String? get() = opponentUid
    /** 本局从 match 响应解析到的题目数 N（0 = 未取得）。 */
    val nativeQuestionCount: Int get() = questionCount
    val lastCostTime: Long get() = submittedCostTime
    /** 当前是第几局（从 1 开始；0 = 还没识别到任何一局）。 */
    val matchSeq: Long get() = newMatchSeq

    /** 宿主匹配请求已携带的知识点（query pointId），在 proceed 前调用。 */
    fun onMatchRequest(pointIdValue: String?) {
        if (!pointIdValue.isNullOrBlank() && pointIdValue != pointId) {
            pointId = pointIdValue
            logI("AutoPK match request: pointId=" + pointIdValue)
        }
    }

    /**
     * 解析 match 响应文本（可能是明文 JSON，也可能是加密 octet-stream）。
     * 只有能解析出 pkIdStr 才算建立一局；新 pkIdStr 到来会覆盖旧局信息。
     */
    fun onMatchResponse(text: String?) {
        if (text.isNullOrBlank()) return
        runCatching {
            val json = JSONObject(text)
            val pk = json.optString("pkIdStr").ifBlank { null }
            if (pk == null) return

            // ★ 多字段候选解析对手对象（写死一个字段名必随版本失效）
            val opp = firstObject(json, "opponent", "opponentUser", "pkOpponent", "opponentInfo", "otherUser")
            val oppName = opp?.let { firstString(it, "userName", "nickname", "nickName", "name") }
                ?: firstString(json, "opponentName", "opponentUserName")
            val oppUid = opp?.let { firstString(it, "userId", "userid", "uid", "id") }
                ?: firstString(json, "opponentUserId", "opponentId")
            val oppAvatar = opp?.let { firstString(it, "avatarUrl", "headUrl", "avatar", "portrait", "headImg") }
                ?: firstString(json, "opponentAvatar", "opponentAvatarUrl")

            val qs = json.optJSONArray("questions")
            val n = qs?.length() ?: 0

            val changed = pk != pkIdStr
            pkIdStr = pk
            if (!oppName.isNullOrBlank()) opponentName = oppName
            if (!oppUid.isNullOrBlank()) opponentUid = oppUid
            if (!oppAvatar.isNullOrBlank()) opponentAvatar = normalizeAvatar(oppAvatar)
            if (n > 0) questionCount = n

            if (changed) {
                newMatchSeq++
                logI(
                    "AutoPK match resolved #$newMatchSeq: pkIdStr=$pk pointId=$pointId " +
                        "opponent=${opponentName ?: "?"} oppUid=${opponentUid ?: "?"} " +
                        "oppAvatar=${opponentAvatar?.take(60) ?: "?"} questions=$n"
                )
            }
        }.onFailure {
            if (!warnOnce) {
                warnOnce = true
                logI("AutoPK match body not JSON/parseable (likely encrypted octet-stream): " + it.message)
            }
        }
    }

    /** 从 history/detail 响应补对手信息（有些版本 match 只给 id，详情才带人）。 */
    fun onHistoryDetailResponse(text: String?) {
        if (text.isNullOrBlank()) return
        runCatching {
            val json = JSONObject(text)
            val opp = firstObject(json, "opponent", "opponentUser", "pkOpponent", "otherUser")
                ?: firstObject(json.optJSONObject("data") ?: JSONObject(), "opponent", "opponentUser")
                ?: return
            val name = firstString(opp, "userName", "nickname", "nickName", "name")
            val avatar = firstString(opp, "avatarUrl", "headUrl", "avatar", "portrait", "headImg")
            if (!name.isNullOrBlank()) opponentName = name
            if (!avatar.isNullOrBlank()) opponentAvatar = normalizeAvatar(avatar)
            if (!name.isNullOrBlank() || !avatar.isNullOrBlank()) {
                logI("AutoPK opponent from history: name=${opponentName ?: "?"} avatar=${opponentAvatar?.take(60) ?: "?"}")
            }
        }.onFailure { }
    }

    /** submit（PUT）后的 costTime 记录。 */
    fun onSubmitCostTime(costTime: Long) {
        if (costTime <= 0) return
        submittedCostTime = costTime
        logI("AutoPK submit observed: costTime=" + costTime + " pkIdStr=" + (pkIdStr ?: "?"))
    }

    /** 离开 PK（home 重进或 submit 后新 loadUrl）时清理，避免旧局信息串局。 */
    fun reset() {
        pkIdStr = null
        pointId = null
        opponentName = null
        opponentAvatar = null
        opponentUid = null
        questionCount = 0
        submittedCostTime = 0L
        // newMatchSeq 故意不清零：它是「跨局递增的序号」，用于识别新对局。
    }

    // ---------------------------------------------------------------
    // 解析工具（多字段候选，避免版本漂移）
    // ---------------------------------------------------------------

    private fun firstObject(json: JSONObject, vararg keys: String): JSONObject? {
        for (k in keys) {
            val o = runCatching { json.optJSONObject(k) }.getOrNull() ?: continue
            if (o.length() > 0) return o
        }
        return null
    }

    /** 取第一个非空字符串。数字也接受（userId 常为整数）。 */
    private fun firstString(json: JSONObject, vararg keys: String): String? {
        for (k in keys) {
            if (!json.has(k) || json.isNull(k)) continue
            val v = runCatching { json.opt(k) }.getOrNull() ?: continue
            val s = if (v is Number) v.toString() else v.toString()
            if (s.isNotBlank() && s != "null") return s
        }
        return null
    }

    /**
     * 头像值归一化：接口有时给完整 URL，有时只给文件名（avatarId）。
     * 只给文件名时补 CDN 前缀（与老挂 `UserProfileVO.avatarUrl` 同款）。
     */
    private fun normalizeAvatar(v: String): String =
        if (v.startsWith("http")) v
        else "https://leo-online.fbcontent.cn/leo-gallery/" + v
}
