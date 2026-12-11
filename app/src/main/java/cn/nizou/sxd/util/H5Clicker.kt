package cn.nizou.sxd.util

import org.json.JSONObject

/**
 * 版本无关的「按钮点击」注入脚本（自动下一局的核心）。
 *
 * # 为什么重写（2026-12-11）
 *
 * 旧实现只有一句话：
 *
 * ```js
 * textOf(e) === t      // 文本必须**逐字全等**
 * ```
 *
 * 于是任何一个字变了就静默失效 —— 而「继续PK」这类按钮文案是**运营可改**的
 * （"继续PK" → "再来一局" → "继续挑战" → "下一局"），甚至可能带空格、
 * 带数字角标、被拆进两个 span。
 *
 * # 现在的四层匹配（从严到宽，逐层回退）
 *
 * | 层 | 策略 | 命中示例 |
 * |---|---|---|
 * | L1 | 文本**全等**（去空白） | "继续PK" |
 * | L2 | 文本**包含**关键字 | "继续PK (3)" |
 * | L3 | 关键字**词元**全在文本里 | "继续 PK 吧" / "PK 继续" |
 * | L4 | **语义兜底**：可见、可点、主按钮样式、文案像「继续」 | "再来一局" |
 *
 * L4 靠的是「位置 + 样式 + 词表」而不是精确文案：
 *  - 词表覆盖 继续/再来/下一/再战/挑战/确定/开心收下…（可扩展）
 *  - 只看**可见**且**可点**的元素，且要求它够大（排除小图标/隐藏节点）
 *  - 优先取**最靠下**的（这类按钮几乎总在页面底部主操作区）
 *
 * # 为什么不用 querySelector 精确类名
 *
 * 页面是打包产物，类名带 hash（`.btn-confirm-wrap-a1b2c3`）。
 * 精确类名必然随版本失效；这里改用「role/语义 + 可见性 + 尺寸」这类
 * **结构性特征**，它们不会因为重新打包而改变。
 */
object H5Clicker {

    /** 语义词表：命中任意一个即视为「主操作按钮」。 */
    private val CONTINUE_WORDS = listOf(
        "继续", "再来", "下一", "再战", "再一局", "重新", "挑战",
        "确定", "好的", "开始", "确认"
    )

    private val HAPPY_WORDS = listOf("开心收下", "收下", "领取", "知道了")

    /**
     * 生成点击脚本。
     *
     * @param labels    精确/包含匹配的候选文案（L1/L2 用），按优先级
     * @param semantic  语义兜底词表（L4 用）；空表示不做 L4
     * @param requireBottom 是否要求按钮在屏幕下半部分（默认 true，避开顶部导航）
     * @param maxAttempts   轮询次数（页面可能还没渲染完）
     * @param intervalMs    轮询间隔
     */
    fun script(
        labels: List<String>,
        semantic: List<String> = emptyList(),
        requireBottom: Boolean = true,
        maxAttempts: Int = 12,
        intervalMs: Long = 500L,
    ): String {
        val labelsJson = labels.joinToString(",") { JSONObject.quote(it) }
        val semJson = semantic.joinToString(",") { JSONObject.quote(it) }
        return """
(function(){
  var LABELS = [$labelsJson];
  var SEM = [$semJson];
  var REQ_BOTTOM = $requireBottom;
  var MAX = $maxAttempts;
  var GAP = $intervalMs;

  // 幂等：同一页面不重复点（避免连点导致连开多局）
  var g = window.__aa_click;
  if (g && g.clickedAt && Date.now() - g.clickedAt < 2500) return 'recent:' + g.last;
  window.__aa_click = { tries: 0, last: null, clickedAt: 0, via: null };

  var ST = window.__aa_click;

  var norm = function(s){ return String(s || '').replace(/\s+/g, '').toLowerCase(); };

  var visible = function(e){
    if (!e) return false;
    try {
      var s = getComputedStyle(e), r = e.getBoundingClientRect();
      if (s.display === 'none' || s.visibility === 'hidden' || s.opacity === '0') return false;
      if (r.width < 24 || r.height < 16) return false;
      return true;
    } catch(err){ return false; }
  };

  /** 可点：自己或祖先挂了 click 监听 / 是 button 类语义。 */
  var clickable = function(e){
    try {
      if (e.tagName === 'BUTTON' || e.tagName === 'A') return true;
      var role = e.getAttribute && e.getAttribute('role');
      if (role === 'button') return true;
      if (e.onclick) return true;
      if (e.getAttribute && e.getAttribute('tabindex') !== null) return true;
      // 有 cursor:pointer 也算（打包产物常用 div 当按钮）
      var c = getComputedStyle(e).cursor;
      return c === 'pointer';
    } catch(err){ return false; }
  };

  /** 收集所有可见可点的候选（含常见容器）。 */
  var collect = function(){
    var sel = 'button,[role=button],a,div,span';
    var all;
    try { all = document.querySelectorAll(sel); } catch(e){ return []; }
    var out = [];
    for (var i = 0; i < all.length; i++){
      var e = all[i];
      if (!visible(e)) continue;
      var txt = norm(e.textContent);
      if (!txt || txt.length > 24) continue;       // 太长的是容器，不是按钮
      if (!clickable(e) && txt.length > 12) continue;
      var r = e.getBoundingClientRect();
      out.push({ e: e, t: txt, top: r.top, h: r.height, w: r.width, cy: r.top + r.height / 2 });
    }
    return out;
  };

  var pick = function(list){
    // L1：全等
    for (var i = 0; i < LABELS.length; i++){
      var want = norm(LABELS[i]);
      for (var j = 0; j < list.length; j++){
        if (list[j].t === want) return { hit: list[j], via: 'exact:' + LABELS[i] };
      }
    }
    // L2：包含
    for (var i2 = 0; i2 < LABELS.length; i2++){
      var w2 = norm(LABELS[i2]);
      for (var j2 = 0; j2 < list.length; j2++){
        if (list[j2].t.indexOf(w2) >= 0) return { hit: list[j2], via: 'contains:' + LABELS[i2] };
      }
    }
    // L3：关键字全部出现（顺序无关）
    for (var i3 = 0; i3 < LABELS.length; i3++){
      var parts = norm(LABELS[i3]).split(/[+·\s]/).filter(function(x){ return x; });
      if (!parts.length) continue;
      for (var j3 = 0; j3 < list.length; j3++){
        var all = true;
        for (var p = 0; p < parts.length; p++){
          if (list[j3].t.indexOf(parts[p]) < 0) { all = false; break; }
        }
        if (all) return { hit: list[j3], via: 'tokens:' + LABELS[i3] };
      }
    }
    // L4：语义兜底（最靠下 + 词表）
    if (SEM.length){
      var cands = list.filter(function(x){
        if (REQ_BOTTOM) {
          var vh = window.innerHeight || document.documentElement.clientHeight;
          if (x.cy < vh * 0.5) return false;
        }
        for (var k = 0; k < SEM.length; k++){
          if (x.t.indexOf(norm(SEM[k])) >= 0) return true;
        }
        return false;
      });
      if (cands.length){
        cands.sort(function(a, b){ return b.cy - a.cy; });   // 最靠下的优先
        return { hit: cands[0], via: 'semantic' };
      }
    }
    return null;
  };

  // 轮询点击。每次尝试都排到下一轮事件循环，让页面有机会渲染。
  var tick = function(){
    ST.tries++;
    var list = collect();
    var r = pick(list);
    if (r){
      try {
        r.hit.e.click();
        ST.last = r.via;
        ST.via = r.via;
        ST.clickedAt = Date.now();
        ST.candidates = list.length;
        ST.status = 'clicked';
        return;
      } catch(e){
        ST.last = 'err:' + (e && e.message);
      }
    }
    ST.candidates = list.length;
    if (ST.tries >= MAX){
      ST.status = 'giveup';
      ST.last = 'giveup:candidates=' + list.length;
      return;
    }
    ST.status = 'waiting';
    setTimeout(tick, GAP);
  };

  ST.status = 'init';
  tick();
  return ST.status;
})();
        """.trimIndent()
    }

    /** 「继续PK / 下一局」的默认点击脚本（自动下一局用）。 */
    fun continuePk(): String = script(
        labels = listOf("继续PK", "继续 PK", "再来一局", "下一局", "继续挑战", "再战一局"),
        semantic = CONTINUE_WORDS,
        requireBottom = true,
    )

    /** 「开心收下 / 领取奖励」。 */
    fun happyAccept(): String = script(
        labels = listOf("开心收下", "收下", "领取奖励", "知道了"),
        semantic = HAPPY_WORDS,
        requireBottom = false,
    )

    /** 荣誉榜「继续」。 */
    fun continueRank(): String = script(
        labels = listOf("继续", "返回", "再练一次"),
        semantic = CONTINUE_WORDS,
        requireBottom = true,
    )

    /** 读取点击状态（诊断用）。 */
    const val STATUS_SCRIPT = "JSON.stringify(window.__aa_click||{status:'absent'})"
}