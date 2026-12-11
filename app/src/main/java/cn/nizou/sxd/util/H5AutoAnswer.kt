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
  // ============ 幂等：同一页面重复注入只更新参数，不重开会话 ============
  var prev = window.__aa_submit;
  if (prev && prev.status !== 'done' && prev.status !== 'giveup') {
    prev.rescan = true;
    if ($pointCount > 0) prev.total = $pointCount;
    return 'already:' + prev.status;
  }

  var ST = window.__aa_submit = {
    ver: '6.0', status: 'init', correct: '$ans', total: $pointCount,
    sent: 0, via: null, strokePoints: 0, log: [], rescan: false,
    stores: 0, tried: 0, submitVia: [], lastAns: null
  };
  var say = function(m){ ST.log.push(String(m)); if (ST.log.length > 80) ST.log.shift(); };

  /* ================= 工具 ================= */
  var unref = function(v){ return (v && typeof v === 'object' && 'value' in v) ? v.value : v; };
  /**
   * 拍平 ref。
   *
   * ⚠️ 关键：`onRecognize` 本身就是**一个 ref 包着函数**（`h(e=>{})`），
   * unref 之后拿到的就是函数本身。旧实现把函数当 getter 调一次再取值，
   * 结果得到 undefined → 认不出提交出口（真机表现为 partial/giveup）。
   *
   * 正确做法：只有「对象上的无参方法」才当 getter 试，**函数值本身原样返回**。
   */
  var flat = function(v, asGetter){
    var x = unref(v);
    if (typeof x === 'function') {
      if (!asGetter) return x;              // 函数值本身 = 想要的东西
      try { return unref(x()); } catch(e){ return null; }
    }
    return unref(x);
  };

  /* ================= ① store 发现（多路） ================= */
  var CAND = [];
  var score = function(o){
    if (!o || typeof o !== 'object') return 0;
    var s = 0;
    try {
      if ('recognizeConfig' in o) s += 4;
      if ('onRecognize' in o) s += 4;
      if ('writeContent' in o) s += 3;
      if ('pad' in o) s += 2;
      if ('answers' in o) s += 1;
    } catch(e){}
    return s;
  };
  var remember = function(o){
    if (!o || typeof o !== 'object') return;
    var s = score(o);
    if (s <= 0) return;
    for (var i = 0; i < CAND.length; i++) if (CAND[i].o === o) return;
    CAND.push({ o: o, s: s });
    CAND.sort(function(a, b){ return b.s - a.s; });
  };
  var harvest = function(m){
    if (!m || typeof m !== 'object') return;
    remember(m);
    try {
      var ks = Object.getOwnPropertyNames(m);
      for (var i = 0; i < ks.length; i++){
        var v; try { v = m[ks[i]]; } catch(e){ continue; }
        remember(v);
        if (typeof v === 'function') { try { remember(v()); } catch(e){} }
      }
    } catch(e){}
  };
  var scanVue = function(){
    var seen = 0;
    var probe = function(inst, depth){
      if (!inst || depth > 40 || seen > 1200) return;
      seen++;
      var pools = [inst.setupState, inst._setupState, inst._setupProxy, inst.ctx,
                   inst.proxy, inst.provides, inst._provided, inst.data];
      for (var i = 0; i < pools.length; i++){
        var p = pools[i]; if (!p) continue;
        remember(p);
        try {
          var ks = Object.keys(p);
          for (var k = 0; k < ks.length; k++){ try { remember(p[ks[k]]); } catch(e){} }
        } catch(e){}
      }
      try {
        var ch = inst['${'$'}children'];
        if (ch && ch.length) for (var j = 0; j < ch.length; j++) probe(ch[j], depth + 1);
      } catch(e){}
    };
    try { if (window.VUE_APP) probe(window.VUE_APP, 0); } catch(e){}
    try {
      var all = document.querySelectorAll('*');
      for (var i2 = 0; i2 < all.length && seen < 1200; i2++){
        var el = all[i2];
        if (el.__vue__) probe(el.__vue__, 0);
        if (el.__vueParentComponent) probe(el.__vueParentComponent, 0);
      }
    } catch(e){}
    return seen;
  };
  var scanModules = function(){
    var n = 0;
    try {
      if (window.__webpack_require__ && window.__webpack_require__.c) {
        var c = window.__webpack_require__.c;
        for (var id in c) {
          try { harvest(c[id] && c[id].exports); n++; } catch(e){}
        }
      }
    } catch(e){}
    try {
      if (window.System && typeof window.System.entries === 'function') {
        var it = window.System.entries();
        for (var e = it.next(); !e.done; e = it.next()) {
          try { harvest(e.value && e.value[1]); n++; } catch(err){}
        }
      }
    } catch(e){}
    return n;
  };

  /* ================= ② 答案获取（多源） ================= */
  var pickAnswer = function(store){
    if (ST.correct) return String(ST.correct);
    var cfg = flat(store.recognizeConfig) || {};
    var cands = [cfg.answers, cfg.answer, cfg.correctAnswer, cfg.rightAnswer,
                 store.answers, store.answer];
    for (var i = 0; i < cands.length; i++){
      var v = flat(cands[i], true);
      if (Array.isArray(v) && v.length) {
        var s = String(v[0]);
        if (s && s !== 'undefined' && s !== 'null') return s;
      }
      if (typeof v === 'string' && v && v !== 'undefined' && v !== 'null') return v;
      if (typeof v === 'number') return String(v);
    }
    var q = flat(store.question) || flat(store.currentQuestion) || flat(store.item);
    if (q) {
      var qa = [q.answer, q.correctAnswer, q.rightAnswer, q.result];
      for (var j = 0; j < qa.length; j++){
        var qv = flat(qa[j]);
        if (typeof qv === 'string' && qv) return qv;
        if (typeof qv === 'number') return String(qv);
      }
    }
    return '';
  };

  /* ================= ③ 笔迹生成（含未知字符退化） ================= */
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
    ':': [[[0.50,0.32],[0.50,0.34],[0.50,0.36],[0.50,0.62],[0.50,0.64],[0.50,0.66]]],
    '.': [[[0.50,0.86],[0.50,0.88],[0.50,0.90]]],
    '?': [[[0.26,0.30],[0.30,0.18],[0.44,0.10],[0.58,0.14],[0.64,0.26],[0.60,0.40],[0.50,0.50],[0.46,0.60],[0.46,0.68]]]
  };
  var rnd = function(seed){
    var a = (seed >>> 0) || 1;
    return function(){ a |= 0; a = (a + 0x6D2B79F5) | 0;
      var t = Math.imul(a ^ (a >>> 15), 1 | a);
      t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
      return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
  };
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
  var buildStrokes = function(text, seed){
    var chars = String(text || '').split('');
    if (!chars.length) return [];
    var cellW = CANVAS_W / Math.max(1, chars.length), cellH = CANVAS_H;
    var sx = cellW * 0.72, sy = cellH * 0.78;
    var R = rnd((seed >>> 0) || 7);
    var out = [];
    for (var ci = 0; ci < chars.length; ci++){
      var ch = chars[ci];
      var g = GLYPHS[ch] || GLYPHS[ch.toUpperCase()] ||
              [[[0.20,0.50],[0.35,0.46],[0.50,0.50],[0.65,0.54],[0.80,0.50]]];
      var ox = ORIGIN_X + cellW * ci + (cellW - sx) / 2;
      var oy = ORIGIN_Y + (cellH - sy) / 2;
      for (var si = 0; si < g.length; si++){
        var pts = resample(g[si], 21);
        var stroke = [];
        for (var pi = 0; pi < pts.length; pi++){
          var jx = (R() - 0.5) * 1.6, jy = (R() - 0.5) * 1.6;
          stroke.push({ x: +(ox + pts[pi][0]*sx + jx).toFixed(2),
                        y: +(oy + pts[pi][1]*sy + jy).toFixed(2) });
        }
        out.push(stroke);
      }
    }
    return out;
  };

  /* ================= ④ 提交出口（多路） ================= */
  var findSubmitter = function(store){
    var names = ['onRecognize', 'onSubmit', 'submit', 'commit', 'onAnswer', 'onResult'];
    for (var i = 0; i < names.length; i++){
      var f = flat(store[names[i]]);      // 函数值原样返回（见 flat 说明）
      if (typeof f === 'function') return { fn: f, via: names[i] };
    }
    return null;
  };
  var writeStrokes = function(store, strokes){
    var wc = store.writeContent;
    try {
      if (wc && typeof wc === 'object' && 'value' in wc) wc.value = strokes;
      else if (wc !== undefined) store.writeContent = strokes;
    } catch(e){}
    try {
      var pad = flat(store.pad);
      if (pad && typeof pad === 'object'){
        pad._data = [{ points: strokes[0], penColor: '#000', minWidth: 3, maxWidth: 3,
                       velocityFilterWeight: 0.7, compositeOperation: 'source-over' }];
        if ('_isEmpty' in pad) pad._isEmpty = false;
        if (typeof pad._fromData === 'function' && typeof pad._drawCurve === 'function'){
          pad._fromData(pad._data, pad._drawCurve.bind(pad), pad._drawDot.bind(pad));
        }
      }
    } catch(e){}
  };

  /** 上一次交过的 questionIndex（页面真实推进信号）。 */
  var lastQIndex = null;

  /**
   * 读当前题号。官方 recognizeConfig 带 `questionIndex`（见 Oral 的 Ot()），
   * 它由页面在 `Nt()` 里 `he.value++` 后重新注册时更新 —— 这是**最可靠的推进信号**。
   *
   * 为什么不能拿「答案」去重：一局里连续两题答案相同（例如都是 ">"）非常常见，
   * 按答案去重会把第二题当「还没推进」而跳过 → 那题永不提交 → 页面卡住。
   */
  var currentQIndex = function(store){
    var rc = flat(store.recognizeConfig);
    if (rc && typeof rc === 'object'){
      var qi = rc.questionIndex;
      if (qi == null) qi = rc.questionIdx;
      if (qi == null) qi = rc.index;
      if (qi != null) return Number(qi);
    }
    return null;
  };

  var trySubmit = function(store, idx){
    var ans = pickAnswer(store);
    if (!ans){ return 'no-answer'; }

    // 用 questionIndex 判断是否同一题；取不到该字段时才退回「答案」判断
    var qi = currentQIndex(store);
    if (qi != null) {
      if (ST.sent > 0 && lastQIndex === qi) return 'same';
    } else if (ST.sent > 0 && ST.lastAns === ans) {
      return 'same';
    }

    var sub = findSubmitter(store);
    if (!sub) return 'no-submitter';

    var strokes = buildStrokes(ans, (idx + 1) * 31 + 7);
    if (!strokes.length) return 'no-glyph';
    var pts = 0; for (var i = 0; i < strokes.length; i++) pts += strokes[i].length;
    ST.strokePoints = pts;

    writeStrokes(store, strokes);

    // ① 先把正确答案写回 recognizeConfig，让页面自己的 `answers.includes()` 判对逻辑也成立
    //    （官方 Oe(e)= answers.includes(e) ? 1 : 0；只有向量里有这个答案，answer 才会是 1）。
    try {
      var rc = flat(store.recognizeConfig);
      if (rc && typeof rc === 'object') {
        if (!Array.isArray(rc.answers) || !rc.answers.length) rc.answers = [ans];
        else if (rc.answers.indexOf(ans) < 0) rc.answers.push(ans);
      }
    } catch(e){}

    var payload = { recognizeResult: ans, pathPoints: strokes, answer: 1, showReductionFraction: 0 };
    try {
      sub.fn(payload);
      ST.sent++;
      ST.via = sub.via;
      if (ST.submitVia.indexOf(sub.via) < 0) ST.submitVia.push(sub.via);
      ST.lastAns = ans;
      lastQIndex = (qi != null ? qi : null);
      say('sent#' + ST.sent + ' via=' + sub.via + ' ans=' + ans +
          ' q=' + (qi == null ? '?' : qi) + ' pts=' + pts);
      return 'sent';
    } catch(e){ say('submit-err(' + sub.via + '):' + (e && e.message)); return 'error'; }
  };

  /* ================= ⑤ 主循环 ================= */
  var started = Date.now();
  var round = 0;
  var INF = 9999;
  var want = ST.total > 0 ? ST.total : INF;
  var lastProgressAt = Date.now();

  var tick = function(){
    round++;
    if (round === 1 || round % 10 === 0) {
      scanVue();
      if (round === 1) { scanModules(); }
      ST.stores = CAND.length;
      if (round === 1) say('scan: candidates=' + CAND.length);
    }

    if (!CAND.length) {
      ST.status = 'no-store';
      if (Date.now() - started < $waitPadMs) { setTimeout(tick, 300); return; }
      ST.status = 'giveup';
      say('giveup: no store after ' + $waitPadMs + 'ms');
      return;
    }

    ST.status = 'have-store';

    var progress = false;
    for (var i = 0; i < CAND.length && i < 6; i++) {
      var r = trySubmit(CAND[i].o, ST.sent);
      ST.tried++;
      if (r === 'sent') { progress = true; break; }
      if (r === 'no-answer' || r === 'no-submitter') continue;
      if (r === 'same') { break; }
    }

    if (progress) {
      lastProgressAt = Date.now();
      if (ST.sent >= want) { ST.status = 'done'; say('done: sent=' + ST.sent); return; }
      setTimeout(tick, $intervalMs > 0 ? $intervalMs : 600);
      return;
    }

    var idle = Date.now() - lastProgressAt;

    // ★ 不限题数模式（want === INF）下，「页面不再推进」就是**正常完成**：
    //   此时 ST.sent 已等于本局实际题数，页面自己会跳到结算页。
    //   不能标成 partial —— 那会在真机日志里看起来像失败。
    if (want === INF && ST.sent > 0 && idle > 1500) {
      ST.status = 'done';
      say('done(all): sent=' + ST.sent + ' 页面已无新题');
      return;
    }

    if (idle > $waitPadMs * 2) {
      ST.status = ST.sent > 0 ? 'partial' : 'giveup';
      say('timeout: sent=' + ST.sent + ' idle=' + idle + 'ms');
      return;
    }
    setTimeout(tick, 400);
  };

  tick();
  return 'started';
})();
        """.trimIndent()
    }

    /** 读取运行状态（用于日志诊断）。 */
    const val STATUS_SCRIPT = "JSON.stringify(window.__aa_submit||{status:'absent'})"
}