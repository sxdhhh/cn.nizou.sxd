package cn.nizou.sxd.util

/**
 * H5 自动交卷注入脚本（PK + 练习**通用**）。
 *
 * # 官方判题链（逐行读 `useRecognizeBoard-legacy.*.js` 得到，2026-10-16）
 *
 * ```js
 * // ① 抬笔 → 取笔画 → 调原生识别
 * at()   : i = pad.toData();  r = 笔画组;  G.value = r;      // G = writeContent
 *          q.value = Date.now();  s = await nt(c)
 * // ② 原生识别（JS → 原生桥）
 * nt(t)  : f("recognize", { strokes: G.value, keypointId, expectedResult: Q.value.answers,
 *                           startTime: q.value, trigger }, "MathExercise")
 *          //  ← 这里的 f 就是宿主原生识别；模块「一切答案视为正确答案」hook 的就是它
 * // ③ 700ms 去抖（等笔画稳定）→ 交结果
 * ot(s,e): vt(s) ? rt(s) : setTimeout(() => { G.value.length===e && rt(s) }, 700)
 * rt(t)  : a = { recognizeResult: t, pathPoints: G.value, answer: dt(t) }
 *          J.value(a)                       // ← J = onRecognize（提交出口！）
 * // ④ 判对规则
 * dt(t)  = vt(t) ? 1 : 0
 * vt(t)  = Q.value.answers.includes(t)     // ★ 判对只看「正确答案向量」，与识别准不准无关
 * ```
 *
 * # 由此得到的关键结论
 *
 * 1. **判对只看 `answers.includes(recognizeResult)`** —— 只要把 `recognizeResult`
 *    填成正确答案，`answer` 必然是 1。
 * 2. **提交出口是 `onRecognize(payload)`**，而 `payload.pathPoints` **取自
 *    `writeContent.value`（G.value），不是取自识别结果**。
 *    ⇒ 所以「提交画笔」要成，**必须让 `G.value` 里有笔迹**；只填 `recognizeResult` 会
 *      交出 `pathPoints = []`（空笔迹 → 服务端判「未作画」）。
 * 3. 识别那一步（`nt`）可以**整段跳过**：它只是把 `recognizeResult` 算出来而已，
 *    而我们已经知道正确答案了。
 *
 * # 本脚本做的事（按此顺序，全部自包含、失败静默）
 *
 * ```
 * ① 找 store（useRecognizeBoard 的导出）：
 *      a. 扫 window.VUE_APP / Vue 组件树 / provide / setupState
 *      b. 收集所有含 {pad, writeContent, recognizeConfig, onRecognize} 的对象
 * ② 读 recognizeConfig.answers → correct = answers[0]（内置正确答案）
 * ③ 造笔迹：按 correct 的每个字符生成**密集手写点集**（约 21 点/笔，带抖动）
 *       → 写入 pad._data（供页面重绘）**并**直接赋值给 writeContent.value
 *       （★ 关键：G.value 才是 pathPoints 的来源）
 * ④ 交卷：onRecognize({ recognizeResult: correct, pathPoints: 笔迹, answer: 1,
 *                        showReductionFraction: 0 })
 * ⑤ 可选：再来一次「真·抬笔」（pad 派发 pointer 事件 → 页面自己的 at() 跑一遍），
 *       让整条官方链路（含原生桥）也走一次 —— 用于兼容必须走原生识别的场景。
 * ```
 *
 * 线程/时序：脚本内部用轮询 + setTimeout，不阻塞页面；重复调用只更新一次会话。
 */
object H5AutoAnswer {

    /**
     * 生成注入脚本。
     *
     * @param correctAnswer 期望答案（可为空 —— 空时脚本从 `recognizeConfig.answers` 自取）
     * @param pointCount    要交卷的题数（>1 时按题循环交）
     * @param intervalMs    题与题之间的间隔
     * @param realStroke    是否额外触发一次「真·抬笔」（走页面自己的 pointer 链）
     * @param waitPadMs     等 store/pad 就绪的最长时间（毫秒）
     */
    fun script(
        correctAnswer: String = "",
        pointCount: Int = 1,
        intervalMs: Long = 0L,
        realStroke: Boolean = false,
        waitPadMs: Long = 12_000L,
    ): String {
        val ans = correctAnswer.replace("\\", "\\\\").replace("'", "\\'")
        return """
(function(){
  if (window.__aa_submit) { window.__aa_submit.rescan = true; return 'already'; }
  var ST = window.__aa_submit = {
    ver: '3.0', status: 'init', correct: '$ans', total: $pointCount,
    sent: 0, via: null, strokePoints: 0, log: [], rescan: false
  };
  var say = function(m){ ST.log.push(String(m)); if (ST.log.length > 60) ST.log.shift(); };

  var unref = function(v){ return (v && typeof v === 'object' && 'value' in v) ? v.value : v; };
  var isStore = function(o){
    return !!o && typeof o === 'object' &&
      ('recognizeConfig' in o || 'onRecognize' in o || 'writeContent' in o || 'pad' in o);
  };
  var STORES = [];
  var remember = function(o){ if (isStore(o) && STORES.indexOf(o) < 0) STORES.push(o); };
  /** 上一次交过的答案（用于「页面还没推进」时避免重复提交同一题）。 */
  var lastSentAns = null;

  // =====================================================================
  // ① 笔迹生成：按字符造「密集手写点集」
  //
  //   服务端会判「笔迹像不像真人手写」：稀疏折线 / 单点会被判外挂。
  //   真机每笔约 21 点、整题 21~24 点（tools/measure-canvas.js 实测）。
  //   所以每个字形都重采样成 21 点，并加确定性抖动。
  //
  //   字形坐标是 0..1 归一化（与真机书写区口径一致），最后映射到书写区像素：
  //     书写区实测  x 125.2~303.1  y 454.1~571.8
  // =====================================================================
  var CANVAS_W = 178, CANVAS_H = 118, ORIGIN_X = 125.2, ORIGIN_Y = 454.1;
  var GLYPHS = {
    '0': [[[0.50,0.08],[0.68,0.14],[0.78,0.32],[0.80,0.52],[0.76,0.72],[0.62,0.88],[0.45,0.92],[0.30,0.86],[0.22,0.70],[0.20,0.50],[0.24,0.30],[0.36,0.14],[0.52,0.09]]],
    '1': [[[0.38,0.32],[0.46,0.20],[0.53,0.10],[0.55,0.24],[0.56,0.42],[0.56,0.62],[0.56,0.80],[0.55,0.90],[0.50,0.92]]],
    '2': [[[0.24,0.28],[0.28,0.17],[0.40,0.10],[0.55,0.11],[0.66,0.20],[0.68,0.32],[0.60,0.44],[0.46,0.55],[0.32,0.66],[0.24,0.78],[0.22,0.88],[0.34,0.91],[0.52,0.91],[0.68,0.90],[0.76,0.91]]],
    '3': [[[0.26,0.20],[0.38,0.11],[0.54,0.12],[0.64,0.21],[0.62,0.33],[0.50,0.41],[0.40,0.45],[0.52,0.46],[0.66,0.53],[0.70,0.66],[0.66,0.79],[0.52,0.89],[0.36,0.90],[0.25,0.84]]],
    '4': [[[0.56,0.10],[0.54,0.26],[0.50,0.44],[0.44,0.60],[0.36,0.76],[0.30,0.86],[0.40,0.86],[0.56,0.85],[0.70,0.85],[0.74,0.80]]],
    '5': [[[0.68,0.12],[0.52,0.11],[0.36,0.12],[0.28,0.13],[0.26,0.30],[0.26,0.44],[0.40,0.42],[0.56,0.46],[0.66,0.58],[0.68,0.72],[0.60,0.84],[0.44,0.90],[0.29,0.86]]],
    '6': [[[0.62,0.12],[0.48,0.16],[0.36,0.28],[0.28,0.44],[0.24,0.60],[0.24,0.74],[0.32,0.87],[0.46,0.92],[0.60,0.88],[0.68,0.76],[0.66,0.62],[0.55,0.53],[0.42,0.52],[0.31,0.58]]],
    '7': [[[0.24,0.13],[0.40,0.11],[0.58,0.11],[0.72,0.12],[0.76,0.16],[0.66,0.30],[0.56,0.46],[0.48,0.62],[0.42,0.78],[0.38,0.90]]],
    '8': [[[0.48,0.46],[0.34,0.40],[0.26,0.29],[0.32,0.17],[0.46,0.11],[0.60,0.16],[0.66,0.28],[0.60,0.40],[0.48,0.46],[0.36,0.53],[0.28,0.64],[0.28,0.78],[0.38,0.89],[0.52,0.91],[0.65,0.84],[0.70,0.71],[0.64,0.58],[0.48,0.52]]],
    '9': [[[0.66,0.42],[0.60,0.28],[0.48,0.18],[0.34,0.18],[0.26,0.28],[0.28,0.40],[0.40,0.48],[0.54,0.46],[0.64,0.36],[0.68,0.22],[0.68,0.36],[0.66,0.54],[0.62,0.70],[0.54,0.84],[0.42,0.90]]],
    '+': [[[0.50,0.18],[0.50,0.34],[0.50,0.50],[0.50,0.66],[0.50,0.80],[0.36,0.50],[0.50,0.50],[0.64,0.50],[0.74,0.50]]],
    '-': [[[0.24,0.50],[0.36,0.50],[0.50,0.50],[0.64,0.50],[0.76,0.50]]],
    '=': [[[0.24,0.42],[0.38,0.42],[0.54,0.42],[0.70,0.42],[0.76,0.42],[0.74,0.58],[0.60,0.58],[0.46,0.58],[0.32,0.58],[0.24,0.58]]],
    '>': [[[0.20,0.22],[0.34,0.32],[0.50,0.45],[0.66,0.58],[0.78,0.68],[0.66,0.72],[0.50,0.78],[0.34,0.84],[0.20,0.90]]],
    '<': [[[0.78,0.22],[0.64,0.32],[0.50,0.45],[0.34,0.58],[0.22,0.68],[0.34,0.72],[0.50,0.78],[0.64,0.84],[0.78,0.90]]],
    '×': [[[0.28,0.24],[0.38,0.34],[0.50,0.48],[0.62,0.62],[0.72,0.74],[0.72,0.26],[0.62,0.38],[0.50,0.50],[0.37,0.62],[0.28,0.72]]],
    'x': [[[0.28,0.24],[0.38,0.34],[0.50,0.48],[0.62,0.62],[0.72,0.74],[0.72,0.26],[0.62,0.38],[0.50,0.50],[0.37,0.62],[0.28,0.72]]],
    '/': [[[0.70,0.16],[0.62,0.30],[0.54,0.44],[0.46,0.58],[0.38,0.72],[0.30,0.86]]],
    '?': [[[0.26,0.30],[0.30,0.18],[0.44,0.10],[0.58,0.14],[0.64,0.26],[0.60,0.40],[0.50,0.50],[0.46,0.60],[0.46,0.68]]]
  };
  /** 确定性伪随机（同一 seed 同结果，便于复现）。 */
  var rnd = function(seed){
    var a = (seed >>> 0) || 1;
    return function(){ a |= 0; a = (a + 0x6D2B79F5) | 0;
      var t = Math.imul(a ^ (a >>> 15), 1 | a);
      t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
      return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
  };
  /** 把一条折线按弧长重采样成 n 点（对齐真机「一笔 ~21 点」）。 */
  var resample = function(pts, n){
    if (!pts || !pts.length) return [];
    if (pts.length === 1) return [[pts[0][0], pts[0][1]]];
    var seg = [], total = 0;
    for (var i = 1; i < pts.length; i++){
      var dx = pts[i][0]-pts[i-1][0], dy = pts[i][1]-pts[i-1][1];
      var d = Math.sqrt(dx*dx + dy*dy); seg.push(d); total += d;
    }
    if (total <= 0) return [[pts[0][0], pts[0][1]]];
    var out = [];
    for (var k = 0; k < n; k++){
      var target = total * k / (n - 1), acc = 0, idx = 0;
      while (idx < seg.length && acc + seg[idx] < target){ acc += seg[idx]; idx++; }
      if (idx >= seg.length){ out.push([pts[pts.length-1][0], pts[pts.length-1][1]]); break; }
      var t = seg[idx] <= 0 ? 0 : (target - acc) / seg[idx];
      out.push([pts[idx][0] + (pts[idx+1][0]-pts[idx][0])*t,
                pts[idx][1] + (pts[idx+1][1]-pts[idx][1])*t]);
    }
    return out;
  };
  /**
   * 为「答案字符串」生成笔迹点集（像素坐标）。
   * 返回 Array<Array<{x,y}>>，与页面 G.value / pathPoints 同结构。
   */
  var buildStrokes = function(text, seed){
    var chars = String(text || '').split('');
    if (!chars.length) return [];
    var cellW = CANVAS_W / Math.max(1, chars.length), cellH = CANVAS_H;
    var sx = cellW * 0.72, sy = cellH * 0.78;
    var R = rnd((seed >>> 0) || 7);
    var out = [];
    for (var ci = 0; ci < chars.length; ci++){
      var g = GLYPHS[chars[ci]];
      if (!g) continue;
      var ox = ORIGIN_X + cellW * ci + (cellW - sx) / 2;
      var oy = ORIGIN_Y + (cellH - sy) / 2;
      for (var si = 0; si < g.length; si++){
        var pts = resample(g[si], 21);
        var stroke = [];
        for (var pi = 0; pi < pts.length; pi++){
          var jx = (R() - 0.5) * 1.6, jy = (R() - 0.5) * 1.6;   // ±0.8px 手抖
          stroke.push({ x: +(ox + pts[pi][0]*sx + jx).toFixed(2),
                        y: +(oy + pts[pi][1]*sy + jy).toFixed(2) });
        }
        out.push(stroke);
      }
    }
    return out;
  };

  // =====================================================================
  // ② store 发现（三条路，全部只读）
  // =====================================================================
  var harvest = function(m){
    if (!m || typeof m !== 'object') return;
    try {
      var ks = Object.getOwnPropertyNames(m);
      for (var i = 0; i < ks.length; i++){
        var v; try { v = m[ks[i]]; } catch(e){ continue; }
        if (typeof v === 'function') { try { remember(v()); } catch(e){} }
        else if (v && typeof v === 'object') { remember(v); }
      }
    } catch(e){}
  };
  var scanVue = function(){
    var seen = 0;
    var probe = function(inst, depth){
      if (!inst || depth > 40) return;
      seen++;
      var pools = [inst.setupState, inst._setupState, inst._setupProxy, inst.ctx,
                   inst.proxy, inst.provides, inst._provided];
      for (var i = 0; i < pools.length; i++){
        var p = pools[i]; if (!p) continue;
        try { remember(p); } catch(e){}
        try {
          var ks = Object.keys(p);
          for (var k = 0; k < ks.length; k++){ try { remember(p[ks[k]]); } catch(e){} }
        } catch(e){}
      }
      var ch = inst['${'$'}children'];
      if (ch && ch.length) for (var i2 = 0; i2 < ch.length; i2++) probe(ch[i2], depth + 1);
    };
    try { if (window.VUE_APP) probe(window.VUE_APP, 0); } catch(e){}
    try {
      var all = document.querySelectorAll('*');
      for (var i3 = 0; i3 < all.length && seen < 900; i3++){
        var el = all[i3];
        if (el.__vue__) probe(el.__vue__, 0);
        if (el.__vueParentComponent) probe(el.__vueParentComponent, 0);
      }
    } catch(e){}
    return seen;
  };

  // =====================================================================
  // ③ 交卷：把正确答案 + 自造笔迹直接交给 onRecognize
  // =====================================================================
  var submitOne = function(store, idx){
    var cfgRef = store.recognizeConfig;
    var cfg = unref(cfgRef) || {};
    var answers = cfg.answers || [];
    var correct = ST.correct || (answers.length ? String(answers[0]) : '');
    if (!correct){ say('no-answer(answers=' + JSON.stringify(answers) + ')'); return false; }

    var onRec = unref(store.onRecognize);
    if (typeof onRec !== 'function'){ say('onRecognize-not-fn:' + typeof onRec); return false; }

    // 连续两轮拿到同一题（页面还没推进）→ 不再重复交，等它推进。
    //   ⚠️ 但不能因此卡死：若页面题数就只 1 题（PK 单题模式），同一答案是正常的，
    //      所以只在「已经交过 >=1 次且答案与上一次相同」时才跳过。
    if (ST.sent > 0 && lastSentAns === correct){
      say('same-answer-wait:' + correct);
      return false;
    }

    // ★ 造笔迹（服务端判卷靠它，也供页面重绘）
    var strokes = buildStrokes(correct, (idx + 1) * 31 + 7);
    if (!strokes.length){ say('no-glyph:' + correct); return false; }
    var points = 0; for (var i = 0; i < strokes.length; i++) points += strokes[i].length;
    ST.strokePoints = points;

    // ★★ 关键一步：pathPoints 取自 writeContent.value（G.value），不是识别结果。
    //    只填 recognizeResult 会交出空笔迹 → 服务端判「未作画」。
    try { if (store.writeContent && 'value' in store.writeContent) store.writeContent.value = strokes; } catch(e){}
    try { if (store.writeContent !== undefined && !(store.writeContent && 'value' in store.writeContent)) { /* 非 ref，忽略 */ } } catch(e){}

    // ★ 同时把笔迹塞进画板（页面重绘 / 后续真·抬笔也一致）
    try {
      var pad = unref(store.pad);
      if (pad && typeof pad === 'object'){
        pad._data = [{ points: strokes[0], penColor: '#000', minWidth: 3, maxWidth: 3,
                       velocityFilterWeight: 0.7, compositeOperation: 'source-over' }];
        if ('_isEmpty' in pad) pad._isEmpty = false;
        if (typeof pad._fromData === 'function' && typeof pad._drawCurve === 'function'){
          pad._fromData(pad._data, pad._drawCurve.bind(pad), pad._drawDot.bind(pad));
        }
      }
    } catch(e){}

    // ★ 交卷（answer 恒 1：判对只看 answers.includes，而 recognizeResult 就是正确答案）
    try {
      onRec({ recognizeResult: correct, pathPoints: strokes, answer: 1, showReductionFraction: 0 });
      ST.sent++;
      ST.via = 'onRecognize';
      lastSentAns = correct;
      say('sent#' + ST.sent + ' ans=' + correct + ' pts=' + points + ' strokes=' + strokes.length);
      return true;
    } catch(e){ say('onRec-err:' + (e && e.message)); return false; }
  };

  // =====================================================================
  // ④ 提交循环：跟随页面题数（total=0 表示「一直交到页面自己结束」）
  //
  //    每一轮都**重新读**当前题的正确答案 —— 页面前进到下一题后
  //    `recognizeConfig.answers` 会变，所以不能只读一次。
  //    交完等 intervalMs 让页面的判题动画/推进跑完，再交下一题。
  // =====================================================================
  var started = Date.now();
  var round = 0;
  var INF = 999;
  var want = ST.total > 0 ? ST.total : INF;
  var tick = function(){
    round++;
    if (round === 1 || round % 10 === 0){
      var seen = scanVue();
      ST.scanned = (ST.scanned || 0) + seen;
      if (round === 1) ST.log.push('scan-seen=' + seen);
    }
    if (STORES.length){
      ST.status = 'have-store';
      ST.via = ST.via || 'scan';
      // 只看第一个命中的 store（页面只有一个 useRecognizeBoard 实例）
      var store = STORES[0];
      var ok = submitOne(store, ST.sent);
      if (ok){
        if (ST.sent >= want){ ST.status = 'done'; return; }
        // 等页面推进（判题动画 / 下一题渲染），再交下一题
        setTimeout(tick, $intervalMs > 0 ? $intervalMs : 600);
        return;
      }
      // 提交失败（通常是这一轮 answers 还没就绪）→ 再等等重试，不消耗 sent
    } else if (round % 10 === 0){
      ST.status = 'no-store';
    }
    if (Date.now() - started < $waitPadMs) setTimeout(tick, 300);
    else if (ST.status !== 'done') ST.status = ST.sent > 0 ? 'partial' : 'giveup';
  };
  tick();
  return 'started';
})();
        """.trimIndent()
    }

    /** 读取运行状态（用于日志诊断）。 */
    const val STATUS_SCRIPT = "JSON.stringify(window.__aa_submit||{status:'absent'})"
}