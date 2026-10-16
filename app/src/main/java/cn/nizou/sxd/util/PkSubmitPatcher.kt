package cn.nizou.sxd.util

import cn.nizou.sxd.XposedInit
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * PK 提交包（发包）改写器 —— **在 okhttp 层直接改提交体**。
 *
 * # 为什么走这条路（2026-10-16 定案）
 *
 * 「提交画笔」连续两版失效，根因是**方向错了**：
 * 之前一直试图在 H5 里「找画板 → 塞 `_data` → `dispatchEvent('endStroke')`」。
 * 逐行读官方 JS 后确认这条路**结构上不成立**：
 *
 * | 障碍 | 证据 |
 * |---|---|
 * | 画板实例在**闭包**里 | `useRecognizeBoard` 的 `pad` 是模块级 ref，组件不暴露 |
 * | 画板**懒创建** | 只有 `initWritingPad(canvas)` 之后 `ref.value` 才有值 |
 * | 练习页**没有 System.import** | Vue 2.7 传统打包（真机 `System.import unavailable`） |
 * | 2.0.8 那版脚本还**有语法错** | `padFrom` 缺闭合 `}` → 整段 SyntaxError，回调恒 `null` |
 *
 * 而 pk-node 走的是另一条**已被真机验证**的路：**不碰页面，直接造/改提交体**。
 *
 * # 提交体契约（pk-node 逐字节验证 + 官方 JS 逐行确认）
 *
 * 官方 `exercise-legacy.C5DFMay0.js` 的提交出口：
 *
 * ```js
 * static postPkExerciseResult(t) {
 *   return n(t).then(t => a.put("/leo-game-pk/{client}/math/pk/submit", t,
 *                               {headers: {"content-type": "application/octet-stream"}}))
 * }
 * ```
 *
 * 其中 `n(t)` 就是编码器：**`cipher = XOR_keystream( gzip( json ) )`**，等长、无 AES。
 * 密钥流是与位置有关的固定 131072 字节流（`assets/crypto/keystream.bin`，
 * sha256 `b58cd2…fe72`，与 pk-node 的 `bin/keystream.bin` 同一份）。
 *
 * 因此本模块可以**在 okhttp 层原地**：
 *
 * ```
 * 密文 → (按探测到的 gzip 偏移做 XOR) → gunzip → 明文 JSON
 *      → 每题 userAnswer=正确答案 / status=1 / script=真实手写笔迹 / curTrueAnswer
 *      → gzip(level 6, OS=0xff) → XOR → 密文
 * ```
 *
 * 这条路的三个好处：
 *  1. **页面无感** —— 不改 JS、不找画板、不依赖 Vue 版本，页面自己照常提交；
 *  2. **版本抗漂移** —— 只依赖「gzip+XOR」这个编码契约（宿主加密库未变则永远成立），
 *     字段名则做成多候选 + 原值保留；
 *  3. **诊断闭环** —— 真机日志一次就能看到改写前后字节数与每题笔迹点数。
 *
 * # 练习页同理但更简单
 *
 * 练习提交走**同一个** `/leo-math/android/exams/v2/{examId}`（`PUT`，同样 octet-stream 密文），
 * 所以本类对两条链路**通用**（[PATH_PK_SUBMIT] / [PATH_EXAM_SUBMIT]）。
 *
 * # 安全回落
 *
 * 任何一步失败（找不到 gzip、解压失败、JSON 不合法、长度不符、没有答案源）
 * 都**原样放行**原请求，绝不发出服务端解不开的包。
 */
object PkSubmitPatcher {

    /** PK 提交端点（官方 JS 原文）。 */
    const val PATH_PK_SUBMIT = "/leo-game-pk/android/math/pk/submit"

    /** 练习提交端点（真机日志：`PUT /leo-math/android/exams/v2/{id}`）。 */
    const val PATH_EXAM_SUBMIT = "/leo-math/android/exams/v2/"

    /** 密钥流长度（`keystream.bin` 固定 131072 字节）。 */
    private const val KEYSTREAM_LEN = 131072

    /** gzip 头最大探测偏移 —— 允许密文前有少量前缀（如长度/版本字节）。 */
    private const val MAX_GZIP_OFFSET = 64

    /** gzip 魔数 `1f 8b`。 */
    private const val GZ_MAGIC_0: Byte = 0x1f
    private const val GZ_MAGIC_1: Byte = 0x8b.toByte()

    /** gzip 第 10 字节（OS 字段）在真机产物里恒为 0xff。 */
    private const val GZIP_OS_INDEX = 9
    private const val GZIP_OS_VALUE = 0xff.toByte()

    /** 单题 costTime 下限（毫秒）——真机纪律：0ms 明显不自然。 */
    private const val MIN_COST_MS = 5L

    /** 练习/秒结算每题默认 costTime（毫秒）。 */
    private const val PER_QUESTION_MS = 900L

    // ---------------------------------------------------------------------
    // 密钥流
    // ---------------------------------------------------------------------

    @Volatile
    private var keystream: ByteArray? = null

    /** 惰性读取密钥流（模块 APK 的 `assets/crypto/keystream.bin`）。 */
    private fun key(): ByteArray? {
        keystream?.let { return it }
        synchronized(this) {
            keystream?.let { return it }
            return runCatching {
                val bytes = XposedInit.moduleRes.assets.open("crypto/keystream.bin")
                    .use { it.readBytes() }
                if (bytes.size < KEYSTREAM_LEN) {
                    logI("PkSubmitPatcher: keystream too short (${bytes.size} < $KEYSTREAM_LEN)")
                    null
                } else {
                    keystream = bytes
                    logI("PkSubmitPatcher: keystream loaded ${bytes.size}B")
                    bytes
                }
            }.onFailure { logI("PkSubmitPatcher: keystream load failed: ${it.message}") }.getOrNull()
        }
    }

    /** 密钥流是否就绪（关闭发包链路时用）。 */
    fun available(): Boolean = key() != null

    // ---------------------------------------------------------------------
    // 端点判定
    // ---------------------------------------------------------------------

    /** 是否是 PK / 练习的提交端点。 */
    fun isSubmitPath(path: String): Boolean =
        path.startsWith(PATH_PK_SUBMIT) || path.startsWith(PATH_EXAM_SUBMIT)

    /** 是否是 PK 提交（决定「全对 + 秒结算」语义）。 */
    fun isPkSubmitPath(path: String): Boolean = path.startsWith(PATH_PK_SUBMIT)

    /**
     * 头部魔数预判：**能解密**（XOR 后是 gzip）才值得动手。
     *
     * 只要 XOR 后前两字节是 `1f 8b` 就认为是我们认识的编码链路。
     * 这一步极便宜（最多 64×2 次异或），可以在每个响应/请求上无脑跑。
     */
    fun looksEncrypted(body: ByteArray?): Boolean {
        if (body == null || body.size < 20) return false
        val k = key() ?: return false
        val scan = minOf(MAX_GZIP_OFFSET, body.size - 2)
        for (off in 0 until scan) {
            if (off + 1 >= k.size) break
            if ((body[off].toInt() xor k[off].toInt()).toByte() == GZ_MAGIC_0 &&
                (body[off + 1].toInt() xor k[off + 1].toInt()).toByte() == GZ_MAGIC_1
            ) return true
        }
        return false
    }

    // ---------------------------------------------------------------------
    // 解码 / 重编码
    // ---------------------------------------------------------------------
    /**
     * 密文 → 明文 JSON 字节。失败返回 null（调用方原样放行）。
     *
     * @return `Pair(明文, gzip 前缀偏移)`；偏移用于重编码时保持同样的前缀长度。
     */
    fun decrypt(cipher: ByteArray): Pair<ByteArray, Int>? {
        val k = key() ?: return null
        val off = findGzipOffset(cipher, k) ?: return null
        val gz = ByteArray(cipher.size - off)
        for (i in gz.indices) gz[i] = (cipher[i + off].toInt() xor k[i + off].toInt()).toByte()
        val plain = runCatching { GZIPInputStream(gz.inputStream()).use { it.readBytes() } }.getOrNull() ?: return null
        if (plain.isEmpty()) return null
        return plain to off
    }

    /**
     * 明文 JSON 字节 → 密文（gzip level 6 / OS=0xff，再 XOR 密钥流）。
     *
     * ## 前缀偏移必须为 0 才重编码
     *
     * 真机产物 XOR 后**第一个字节就是 gzip 魔数**（偏移 0）。若探测到非零偏移，
     * 说明密文前面还有我们不认识的字节（长度头/版本头），此时**放弃改写**而不是
     * 猜着重建 —— 宁可原样放行，也不发一个服务端解不开的包。
     */
    fun encrypt(plain: ByteArray): ByteArray? {
        val k = key() ?: return null
        val gz = runCatching { gzipLikeDevice(plain) }.getOrNull() ?: return null
        if (gz.size > k.size) {
            logI("PkSubmitPatcher: 提交体过长（${gz.size}B > 密钥流 ${k.size}B），放弃改写")
            return null
        }
        val out = ByteArray(gz.size)
        for (i in gz.indices) out[i] = (gz[i].toInt() xor k[i].toInt()).toByte()
        return out
    }


    /** 在密文里找 gzip 起点（XOR 后 `1f 8b`）。 */
    private fun findGzipOffset(cipher: ByteArray, k: ByteArray): Int? {
        val scan = minOf(MAX_GZIP_OFFSET, cipher.size - 2, k.size - 2)
        for (off in 0 until scan) {
            if ((cipher[off].toInt() xor k[off].toInt()).toByte() == GZ_MAGIC_0 &&
                (cipher[off + 1].toInt() xor k[off + 1].toInt()).toByte() == GZ_MAGIC_1
            ) return off
        }
        return null
    }

    /**
     * 设备口径 gzip：**level 6、无 mtime、OS 字段 0xff**（与真机产物一致）。
     *
     * 服务端只要求 gunzip 得回同一份 JSON，OS 字段并不参与校验；
     * 这里对齐真机字节形态，减少被指纹识别的可能。
     */
    private fun gzipLikeDevice(plain: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(plain.size / 2 + 64)
        // GZIPOutputStream 内部持有 protected `def`（Deflater）；用匿名子类把压缩级别
        // 调成与真机一致的 level 6。构造失败则回落默认级别（服务端照样能 gunzip）。
        val gz: GZIPOutputStream = runCatching {
            object : GZIPOutputStream(out) {
                init { def.setLevel(6) }
            }
        }.getOrElse { GZIPOutputStream(out) }
        gz.use { it.write(plain) }
        val bytes = out.toByteArray()
        // 对齐真机 OS 字段（第 10 字节 = 0xff）
        if (bytes.size > GZIP_OS_INDEX) bytes[GZIP_OS_INDEX] = GZIP_OS_VALUE
        return bytes
    }

    // ---------------------------------------------------------------------
    // 提交体改写
    // ---------------------------------------------------------------------

    /**
     * 改写结果。
     *
     * @param changed 是否真的改了（false 时调用方原样放行）
     * @param questionCnt 题数
     * @param strokePoints 生成的笔迹总点数（用于日志核对「像不像真人手写」）
     */
    data class Result(val changed: Boolean, val questionCnt: Int, val strokePoints: Int, val reason: String)

    /**
     * 把提交体明文改成「全对 + 真实手写笔迹」。
     *
     * ## 与 pk-node `answerAll` / `buildSubmitBody` 的对齐
     *
     * | 字段 | 取值 | 来源 |
     * |---|---|---|
     * | `userAnswer` | 正确答案 | `answer` → `answers[0]` |
     * | `status` | 1 | 1 = 答对 |
     * | `script` | `JSON.stringify(pathPoints)` | [Strokes.kotlinStrokesAt]（同 pk-node `buildPathPoints`） |
     * | `curTrueAnswer` | `{recognizeResult, pathPoints, answer:1, showReductionFraction:0}` | pk-node `buildSubmitBody` |
     * | `correctCnt` | 按 `status==1` 统计 | 服务端以笔迹判卷，字段保持一致即可 |
     * | `costTime` | ≥ [MIN_COST_MS] | 防「0.00s」外挂特征 |
     *
     * ## 为什么每题笔迹必须不同
     *
     * pk-node `tools/test-dup-script.js` 实测：**服务端拒绝「一局内笔迹雷同」**
     * （10 题同笔迹 → 400；每题不同扰动 → 200 判对 10/10）。
     * 所以每题用不同 seed（`idx + 1`），与 pk-node `answerAll` 的 `idx + 1` 一致。
     *
     * @param json     提交体明文
     * @param instant  是否「秒结算」语义（PK 全对；练习也要全对）
     */
    fun rewrite(json: String, instant: Boolean): Pair<String, Result>? {
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val questions = obj.optJSONArray("questions") ?: return null
        if (questions.length() == 0) return null

        var totalPoints = 0
        var changed = 0
        for (i in 0 until questions.length()) {
            val q = runCatching { questions.getJSONObject(i) }.getOrNull() ?: continue
            val correct = correctAnswerOf(q) ?: continue

            // 每题不同 seed → 笔迹不雷同（服务端硬要求，见上方注释）
            val strokes = correct.kotlinStrokesAt(i + 1)
            val pathPoints = strokes.toJSONArray()
            totalPoints += strokes.sumOf { it.size }

            q.put("userAnswer", correct)
            q.put("status", 1)
            q.put("errorState", 0)
            q.put("script", pathPoints.toString())
            if (q.isNull("wrongScript") || !q.has("wrongScript")) q.put("wrongScript", JSONObject.NULL)
            // curTrueAnswer：真机 QuestionVO 里**没有**这个字段，但 H5 提交体里有
            // （官方 `vt()` 原文：`o.curTrueAnswer = d.value`）。写了无害，页面对照用得上。
            q.put(
                "curTrueAnswer",
                JSONObject()
                    .put("recognizeResult", correct)
                    .put("pathPoints", pathPoints)
                    .put("answer", 1)
                    .put("showReductionFraction", 0)
            )
            // costTime：每题声明一个自然耗时（下限 5ms，防 0.00s）
            val per = runCatching { q.optLong("costTime", 0L) }.getOrDefault(0L)
            if (per < MIN_COST_MS) q.put("costTime", PER_QUESTION_MS)
            changed++
        }
        if (changed == 0) return null

        obj.put("correctCnt", changed)
        // 顶层 costTime：不低于「每题下限 × 题数」，且不覆盖页面已算好的更大值
        val existed = runCatching { obj.optLong("costTime", 0L) }.getOrDefault(0L)
        val floor = (changed.toLong() * MIN_COST_MS).coerceAtLeast(MIN_COST_MS)
        if (existed < floor) obj.put("costTime", maxOf(floor, changed.toLong() * PER_QUESTION_MS))
        if (!obj.has("questionCnt")) obj.put("questionCnt", changed)

        val out = obj.toString()
        return out to Result(true, changed, totalPoints, if (instant) "instant" else "normal")
    }

    /**
     * 正确答案来源（多候选，不写死单一字段）。
     *
     * 优先级（与 pk-node `pickAnswer` 一致）：
     *  1. `answer`（出题时题目自带）
     *  2. `answers[0]`
     *  3. （兜底）`curTrueAnswer.recognizeResult`
     */
    private fun correctAnswerOf(q: JSONObject): String? {
        val direct = q.optString("answer", "")
        if (direct.isNotBlank() && direct != "null") return direct
        val arr = q.optJSONArray("answers")
        if (arr != null && arr.length() > 0) {
            val a = arr.optString(0, "")
            if (a.isNotBlank() && a != "null") return a
        }
        val cta = q.optJSONObject("curTrueAnswer")
        val r = cta?.optString("recognizeResult", "") ?: ""
        if (r.isNotBlank() && r != "null") return r
        return null
    }

    /** 练习链路：把 questions 的答案/笔迹改对（练习提交体同为密文，见 KDoc）。 */
    fun rewritePractice(json: String): Pair<String, Result>? = rewrite(json, instant = false)
}
