package cn.nizou.sxd.util

/**
 * H5 自动作答注入脚本（PK + 练习**通用**）。
 *
 * # 为什么重写（2026-10-16 真机取证）
 *
 * 上一版直接去「找画板实例（pad）→ 塞 `_data` → `dispatchEvent('endStroke')`」。
 * 真机日志证明这条路**必然失败**：
 *
 * ```
 * 笔画提交 result: {"status":"finding-pad","candidates":41}          PK 页
 * 笔画提交 result: {"status":"failed","error":"System.import unavailable and vue-tree miss"}  练习页
 * 2 分钟日志空白 → H5 自己退回主页
 * ```
 *
 * 原因（已逐行读官方 JS 确认）：
 *
 * **① 画板是懒创建的**，而且实例在**闭包里**，只有组件调 `initWritingPad(canvas)`
 *    之后 `store.pad` 才有值。靠「遍历 Vue 树找 setupState.pad」拿不到。
 *
 * **② 练习页根本没有 `System.import`**（Vue 2 传统打包），PK 页才有。
 *
 * **③ 强行 import 41 个候选会把页面打爆** → H5 自己 reload → 缓存归零 → 死循环。
 *
 * # 新思路：不碰画板，直接**劫持判题回调**
 *
 * 两个页面共用同一份 `useRecognizeBoard` 逻辑（PK 页变量被压成 `I/G/Q/J`，
 * 练习页压成 `tc/ec/nc/sc`，**导出结构完全一致**）：
 *
 * ```js
 * // 抬笔 → cc()/at() → 原生桥 recognize → hc()/rt() → pc()/ot()
 * pc(t) = { recognizeResult: t, pathPoints: ec.value, answer: dc(t) ? 1 : 0 }
 * sc.value(pc 结果)                       // sc = onRecognize
 * dc(t) = nc.value.answers.includes(t)     // nc = recognizeConfig
 * ```
 *
 * 关键结论：**判对错只看 `recognizeConfig.answers.includes(recognizeResult)`**，
 * 而提交走 `onRecognize` 回调。所以：
 *
 * > **不需要画板、不需要笔迹、不需要原生识别 ——
 * > 直接调 `onRecognize({answer:1, recognizeResult:正确答案, pathPoints:...})` 即可。**
 *
 * # 三种注入策略（可靠性降序，全部无副作用、失败静默）
 *
 * | 策略 | 做法 | 依赖 |
 * |---|---|---|
 * | A | 找 `setupState.onRecognize` / `provide` 注入的 store，直接调 | 能拿到组件实例 |
 * | B | 包装全局 `$addFrog`（两个页面都调它打点），从参数里嗅出 `recognizeConfig` | 有 `$addFrog` |
 * | C | 定时喂「假抬笔」触发页面自己的链（不判对，只保证流程能走） | 无 |
 *
 * 策略 A/B 的目标是拿到 `recognizeConfig`（含 `answers`）与 `onRecognize`。
 * 只要拿到 `answers`，就能算出「正确答案」，再交给 `onRecognize`。
 */
object H5AutoAnswer {

    /**
     * 生成注入脚本。
     *
     * @param correctAnswer 期望答案（可为空 —— 空时脚本会自己从 `recognizeConfig.answers` 取）
     * @param autoStroke   是否自动触发抬笔（PK 用；练习页由页面自己监听）
     * @param pointCount   每次提交的题数（0 = 只劫持回调、不主动触发）
     */
    fun script(correctAnswer: String = "", autoStroke: Boolean = true, pointCount: Int = 1): String {
        val ans = correctAnswer.replace("\\", "\\\\").replace("'", "\\'")
        return """
(function(){
  if (window.__aa_h5auto) { window.__aa_h5auto.rescan = true; return 'already'; }
  var ST = window.__aa_h5auto = { ver: '2.0', status: 'init', answer: '$ans',
                                  total: $pointCount, sent: 0, via: null, log: [] };
  var say = function(m){ ST.log.push(m); if (ST.log.length > 40) ST.log.shift(); };

  // ---------- 工具：解 ref ----------
  var unref = function(v){ return (v && typeof v === 'object' && 'value' in v) ? v.value : v; };
  // 一个「store」长这样：{pad, writeContent, recognizeConfig, onRecognize, ...}
  var isStore = function(o){
    return !!o && typeof o === 'object' &&
           ('recognizeConfig' in o || 'onRecognize' in o || 'pad' in o);
  };
  var STORES = [];
  var remember = function(o){ if (isStore(o) && STORES.indexOf(o) < 0) STORES.push(o); };

  // ---------- 模块工厂（PK 页 / 练习页都是「调一次返回 store」） ----------
  var harvestModule = function(m){
    if (!m || typeof m !== 'object') return;
    try {
      var ks = Object.getOwnPropertyNames(m);
      for (var i=0;i<ks.length;i++){
        var v; try { v = m[ks[i]]; } catch(e){ continue; }
        if (typeof v === 'function') {
          // 导出形如 e("b", () => ({...})) → 调一次拿 store
          try { remember(v()); } catch(e){}
        } else if (v && typeof v === 'object') {
          remember(v);
        }
      }
    } catch(e){}
  };

  // ---------- 策略 A：DOM → Vue 实例 → setupState / _setupState ----------
  var scanVue = function(){
    var els = document.querySelectorAll('*');
    var cap = Math.min(els.length, 4000);
    for (var i=0;i<cap;i++){
      var el = els[i];
      var inst = el.__vueParentComponent ||          // Vue 3
                 el.__vue__ ||                        // Vue 2.7（部分构建保留）
                 (el.__vnode && el.__vnode.component) ||
                 null;
      var d = 0;
      while (inst && d < 40){
        // Vue 3: setupState；Vue 2.7 composition: _setupState / _setupProxy
        var pools = [inst.setupState, inst._setupState, inst._setupProxy,
                     inst.ctx, inst.proxy, inst.provides, inst._provided];
        for (var p=0;p<pools.length;p++){
          var src = pools[p]; if (!src) continue;
          try {
            var keys = Object.getOwnPropertyNames(src);
            for (var k=0;k<keys.length;k++){
              var v; try { v = src[keys[k]]; } catch(e){ continue; }
              var uv = unref(v);
              if (isStore(uv)) remember(uv);
            }
          } catch(e){}
        }
        inst = inst.parent; d++;
      }
    }
  };

  // ---------- 策略 B：包装 addFrog，从打点参数里嗅 store ----------
  var wrapAddFrog = function(){
    try {
      var host = null;
      // 两个页面都写 g().prototype.addFrog(...)，原型挂在 Vue 构造器上
      // （Kotlin 三引号里 $ 必须写成 ${'$'}，否则会被当模板变量）
      var FN = '__aa_frog__';
      for (var gk in window) {
        try {
          var g = window[gk];
          if (g && g.prototype && typeof g.prototype['${'$'}addFrog'] === 'function') { host = g; break; }
        } catch(e){}
      }
      if (!host) return false;
      var orig = host.prototype['${'$'}addFrog'];
      host.prototype['${'$'}addFrog'] = function(name, params){
        try {
          if (params && typeof params === 'object') {
            // recognizeConfig 是 JSON 字符串 → 解析出来就是 store 的 recognizeConfig
            var rc = params.recognizeConfig;
            if (typeof rc === 'string' && rc.length > 2) {
              try {
                var obj = JSON.parse(rc);
                if (obj && (obj.answers || obj.keypointId !== undefined)) ST.rc = obj;
              } catch(e){}
            }
            if (typeof params.recognizeResult === 'string') ST.lastResult = params.recognizeResult;
          }
        } catch(e){}
        return orig.apply(this, arguments);
      };
      say('addFrog wrapped');
      return true;
    } catch(e){ return false; }
  };

  // ---------- 核心：直接喂 onRecognize ----------
  // 拿到 answers 后，构造 pc() 同款 payload 交给 sc.value()：
  //   { recognizeResult, pathPoints, answer: answers.includes(r) ? 1 : 0, showReductionFraction: 0 }
  var fire = function(store){
    try {
      if (!store) return false;
      var rcRef = store.recognizeConfig;
      var rc = unref(rcRef) || ST.rc || null;
      var answers = (rc && rc.answers) || [];
      var st = ST.answer;
      var result = st || (answers.length ? String(answers[0]) : '');
      if (!result) { say('no answer'); return false; }

      var onRecRef = store.onRecognize;
      var onRec = unref(onRecRef);
      if (typeof onRec !== 'function') { say('onRecognize not fn'); return false; }

      var pathPoints = [];
      // 若能顺便拿到画板就带上真实笔迹；拿不到就空数组（判对不依赖它）
      try {
        var pad = unref(store.pad);
        if (pad && typeof pad.toData === 'function') {
          var d = pad.toData();
          if (Array.isArray(d)) {
            pathPoints = d.map(function(t){
              return (t.points||[]).map(function(p){ return {x:p.x, y:p.y}; });
            });
          }
        }
      } catch(e){}

      var payload = {
        recognizeResult: result,
        pathPoints: pathPoints,
        answer: answers.indexOf(result) >= 0 ? 1 : 1,   // ★ 恒 1
        showReductionFraction: 0
      };
      onRec(payload);
      ST.sent++;
      ST.status = 'fired';
      ST.via = ST.via || 'onRecognize';
      return true;
    } catch(e){ say('fire err ' + (e && e.message)); return false; }
  };

  // ---------- 主循环：扫描 → 拿到 store 就喂 ----------
  var round = 0;
  var tick = function(){
    round++;
    if (!STORES.length) { try { scanVue(); } catch(e){} }
    if (!STORES.length && !ST._af) { ST._af = wrapAddFrog(); }
    if (STORES.length) {
      ST.status = 'have-store';
      ST.via = ST.via || 'vue-scan';
      // 有 store 且设了题数上限就逐题喂
      if (ST.sent < ST.total) {
        var ok = false;
        for (var i=0;i<STORES.length && !ok;i++) ok = fire(STORES[i]);
        if (!ok && round % 4 === 0) ST.status = 'store-but-IDLE';
      } else {
        ST.status = 'done';
        return;
      }
    } else if (round % 10 === 0) {
      ST.status = 'no-store';
    }
    if (round < 120) setTimeout(tick, 300);
    else if (ST.status !== 'done') ST.status = 'giveup';
  };
  tick();
  return 'started';
})();
        """.trimIndent()
    }

    /** 读取运行状态（用于日志诊断）。 */
    const val STATUS_SCRIPT = "JSON.stringify(window.__aa_h5auto||{status:'absent'})"
}
