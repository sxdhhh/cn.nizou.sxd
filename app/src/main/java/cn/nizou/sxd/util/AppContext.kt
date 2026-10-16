package cn.nizou.sxd.util

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.File

/**
 * 现代 libxposed 不注入 AndroidAppHelper，因此在宿主进程用反射取当前 Application。
 * 仅用于获取宿主 Context 以读写宿主 SharedPreferences（模块设置注入在宿主进程）。
 */

/** 安全版：取不到返回 null，**不抛异常**。 */
fun currentApplicationOrNull(): Application? = runCatching {
    // ★★ 2026-10-16：**优先用显式捕获的宿主 Application**。
    //
    // 借壳进程里 `ActivityThread.currentApplication()` 返回 null（真机实证），
    // 但 `Application.attach` 的 hook 一定能拿到真身 —— 由 [setHostApplication] 存进来。
    // 这条路径**比任何反射都可靠**，所以排在最前。
    hostApplication
        ?: (Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication").invoke(null) as? Application)
}.getOrNull()

/**
 * 显式捕获的宿主 Application（由 `XposedInit` 在 `Application.attach` 的 hook 里注入）。
 *
 * ## 为什么必须有
 *
 * 真机日志（2026-10-16，2.0.7）暴露了**两个连锁缺陷**：
 *
 * 1. **日志丢失**：20:58 那次启动，`attempt#2 trigger=retry1` 之前**没有**
 *    `attempt#1 trigger=startHook` —— 因为 `WeLogger` 解析日志目录时反射
 *    `currentApplication()` 拿到 null → `resolveLogsDir()` 返回 null → **日志直接丢**。
 *    连带 `apkPath=` / `CL[]` 这些关键诊断行全都不见了。
 *
 * 2. **DexKit 拿不到 APK 路径**：同一条反射路径返回 null → 四级兜底全挂。
 *
 * 而 `Application.attach` 的 `chain.thisObject` **就是真正的宿主 Application**。
 * 之前代码拿到了却只用于 ActivityProxy，没有保存下来。
 */
@Volatile
private var hostApplication: Application? = null

/** 由 `Application.attach` hook 调用：保存宿主 Application（幂等）。 */
fun setHostApplication(app: Application) {
    hostApplication = app
}

/**
 * 兼容旧签名：**与修复前的实现逐字等价**（取不到时在 `as Application` 处抛，
 * 由各调用点自己的 `runCatching` 接住）。
 *
 * ## 为什么不改签名
 *
 * 本模块有大量调用点写的是 `currentApplication().externalCacheDir`、
 * `currentApplication().getSharedPreferences(...)`。若把返回类型改成可空 `Application?`，
 * 这些点全部编译不过；改成非空但内部 `error()` 又会把原本能**静默降级**的地方
 * 变成进程崩溃。所以这里保持原样，不动既有行为。
 *
 * 需要「安全取，不确定就 null」用 [currentApplicationOrNull]；
 * 需要「宿主 APK 路径，多路兜底」用 [hostApkPath]。
 */
fun currentApplication(): Application {
    val at = Class.forName("android.app.ActivityThread")
    return at.getMethod("currentApplication").invoke(null) as Application
}

/**
 * 取**宿主 APK 路径**（DexKit / 解压 so 都要它）。
 *
 * ## 为什么单独抽出来
 *
 * 真机证据（2026-10-16，`auto_oral-2026-10-16.log`）：
 *
 * ```
 * DexKit: bootstrap from QuickAnswerHook failed:
 *   Attempt to invoke virtual method 'java.lang.Class java.lang.Object.getClass()'
 *   on a null object reference
 * SimianV2 correct-answer: attempt#1..9 dexKitReady=false matchers=0
 * SimianV2 correct-answer: 放弃（DexKit 始终未就绪）
 * ```
 *
 * 原实现只有一条路：`currentApplication().applicationInfo.sourceDir`。
 * 在借壳（npatch）注入的进程里，`ActivityThread.currentApplication()` 可能**返回 null**，
 * 于是 `app.applicationInfo` 直接 NPE —— `runCatching` 拦住了异常，但
 * **`DexKitCoordinator.start()` 从未被调用**。
 *
 * ## ★★ 2026-10-16 二次修复：上一版的四级兜底**在这台机器上全部返回 null**
 *
 * 换新包后的真机日志：
 *
 * ```
 * DexKit: bootstrap from QuickAnswerHook, apkPath=null
 * DexKit: bootstrap 失败 —— hostApkPath() 返回 null（借壳进程取不到 Application）
 * ```
 *
 * 说明 `currentApplication()`、`ActivityThread.mInitialApplication` /
 * `mBoundApplication`、`getSystemContext()` 在本进程**都取不到** ——
 * 借壳进程的 `ActivityThread` 里确实没有绑定 Application。
 *
 * ### 决定性来源：**宿主 ClassLoader**
 *
 * 但有一条东西**一定存在且指向宿主 APK**：注入时框架交给模块的
 * `PackageReadyParam.classLoader`（宿主 ClassLoader）。它是
 * `PathClassLoader`/`DexClassLoader`/`BaseDexClassLoader`/`InMemoryDexClassLoader`
 * 之一，其 `path`/`dexPath` 字段就是「宿主 APK 路径（可能还有 split/oat）」。
 * 这条路绕开了整个 ActivityThread，**与进程状态、借壳实现都无关**。
 *
 * 调用方（[BaseHook] 子类）本身就持有这个 classLoader，所以能从内部传进来；
 * 传 null 时退化为下面的反射路径。
 *
 * ## 顺序（可靠性降序）
 *   0. **外部传入的宿主 ClassLoader**（最可靠）
 *   1. `ActivityThread.currentApplication()`
 *   2. `ActivityThread.currentActivityThread()` 的 `mInitialApplication` / `mBoundApplication.appInfo`
 *   3. `ActivityThread.getSystemContext()`
 *   4. **模块自身**的 ClassLoader 反查（兜底：至少能拿到模块 APK，供解压 so 用）
 *
 * @param hostClassLoader 宿主 ClassLoader（`PackageReadyParam.classLoader`），可空
 */
fun hostApkPath(hostClassLoader: ClassLoader? = null): String? {
    // 0) 先把 classLoader 的真实类型/父链打进日志 —— 三次修复都栽在「不知道它是什么」上。
    traceClassLoader(hostClassLoader)

    // 0.1) 强制触发 DEX 路径注册（破解 InMemoryDexClassLoader / 惰性 pathList）
    runCatching { forceRegisterDexPaths(hostClassLoader) }

    // 0.2) 宿主 ClassLoader 直接反查（最可靠，不受进程状态影响）
    fromClassLoader(hostClassLoader)?.let { return it }

    // 0.3) ART @hide getDexPaths()（不受 pathList 字段名/惰性初始化影响）
    fromDexPathsApi(hostClassLoader)?.let { return it }

    // 1) 最常见：currentApplication()
    currentApplicationOrNull()?.applicationInfo?.sourceDir
        ?.takeIf { it.isNotBlank() }?.let { return it }

    // 2) / 3) 直接问 ActivityThread 的字段（Application 还没建好时也能用）
    runCatching {
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getMethod("currentActivityThread").invoke(null) ?: return@runCatching

        for (field in listOf("mInitialApplication", "mApplication")) {
            runCatching {
                val f = at.getDeclaredField(field).apply { isAccessible = true }
                (f.get(thread) as? Context)?.applicationInfo?.sourceDir
                    ?.takeIf { it.isNotBlank() }?.let { return it }
            }
        }

        runCatching {
            val f = at.getDeclaredField("mBoundApplication").apply { isAccessible = true }
            val br = f.get(thread) ?: return@runCatching
            val appInfo = runCatching { br.javaClass.getField("appInfo").get(br) as? ApplicationInfo }.getOrNull()
            appInfo?.sourceDir?.takeIf { it.isNotBlank() }?.let { return it }
        }
    }

    // 4) 系统上下文兜底
    runCatching {
        val at = Class.forName("android.app.ActivityThread")
        val ctx = at.getMethod("getSystemContext").invoke(null) as? Context
        ctx?.applicationInfo?.sourceDir?.takeIf { it.isNotBlank() }?.let { return it }
    }

    // 5) 最后兜底：模块自己的 ClassLoader（拿到的会是模块 APK —— 对 DexKit 无用，
    //    但解压 .so 的场景仍需一个可用路径；调用方按需判断）。
    fromClassLoader(XposedInitOrNull())?.let { return it }

    return null
}

/** 取模块自身 ClassLoader（用于最后的兜底反查）；取不到返回 null。 */
private fun XposedInitOrNull(): ClassLoader? =
    runCatching { Class.forName("cn.nizou.sxd.XposedInit").classLoader }.getOrNull()

/**
 * 从 ClassLoader 反查 APK 路径。
 *
 * 覆盖这些实现（字段名按「先精确、再兜底」试）：
 *  - `dalvik.system.BaseDexClassLoader` 的 `pathList` → `DexPathList.dexElements` → `DexFile.path`
 *  - `DexPathList` 的 `path` 字段 / `BaseDexClassLoader.path`（部分 ROM）
 *  - `InMemoryDexClassLoader` 没有路径（返回 null，跳到下一策略）
 *
 * 返回值可能是「APK:oat:dex」拼接串，这里只取第一段（`:` 前），那就是 APK 路径。
 */
private fun fromClassLoader(cl: ClassLoader?): String? {
    var cur = cl
    var depth = 0
    while (cur != null && depth++ < 5) {
        // a) 直接读 path / dexPath 字段
        runCatching {
            for (name in listOf("path", "dexPath", "mDexPath")) {
                val f = runCatching { cur!!.javaClass.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
                val v = f?.get(cur) as? String
                if (!v.isNullOrBlank()) firstApk(v)?.let { return it }
            }
        }
        // b) BaseDexClassLoader.pathList → DexPathList.dexElements → DexFile.path
        runCatching {
            val pathListF = cur!!.javaClass.getDeclaredField("pathList").apply { isAccessible = true }
            val pathList = pathListF.get(cur) ?: return@runCatching
            val dexElementsF = pathList.javaClass.getDeclaredField("dexElements").apply { isAccessible = true }
            val elements = dexElementsF.get(pathList) as? Array<*> ?: return@runCatching
            for (el in elements) {
                if (el == null) continue
                val dfF = runCatching { el.javaClass.getDeclaredField("dexFile").apply { isAccessible = true } }.getOrNull()
                val df = dfF?.get(el)
                val pF = df?.javaClass?.let { runCatching { it.getDeclaredField("path").apply { isAccessible = true } }.getOrNull() }
                val p = pF?.get(df) as? String
                if (!p.isNullOrBlank()) firstApk(p)?.let { return it }
            }
        }
        // c) 向父 ClassLoader 找一层（宿主 ClassLoader 通常由 BootClassLoader 之父持有）
        cur = runCatching { cur!!.parent }.getOrNull()
    }
    return null
}

/**
 * **强制触发 DEX 路径注册**，让 `PathClassLoader` 内部真的持有路径。
 *
 * ## ★★ 2026-10-16 真因（第三次修复）：借壳走到 `InMemoryDexClassLoader`，「惰性建 pathList」
 *
 * 前两次修复都失败（日志 `apkPath=null`），因为把注意力放在
 * 「怎么从 ActivityThread 拿 Application」上。实际上问题在 **ClassLoader 本身**：
 *
 * ### (1) 借壳用 `InMemoryDexClassLoader`（DIRECT 模式）
 *
 * npatch / 借壳方案为了不留痕，常把宿主 dex **直接读进内存**再建
 * `dalvik.system.InMemoryDexClassLoader`。它**根本没有 `path` / `pathList`** ——
 * 上面的 [fromClassLoader] 对它必然返回 null。
 *
 * ### (2) 更隐蔽：`DexPathList` 是**惰性构造**的
 *
 * 3.140+ 的 ART 上，`PathClassLoader` 的 `pathList` 字段在**首次真正解析 dex 之前是 null**
 * （"lazy dex file" 优化）→ 反射读 `pathList` 得到 null，整条链直接断掉。
 *
 * 这两点叠加，就是「四级兜底 + classLoader 反查**全部**返回 null」的原因。
 *
 * ## 解法：用 `classLoader.getResource(...)` 触发路径注册
 *
 * `BaseDexClassLoader.getResource()` 内部会调 `getDexPaths()`（Android 原生方法，
 * 会把 DEX 路径注册进 `pathList`）—— 即**让惰性的 pathList 被迫建起来**。
 * 拿一个必定存在于宿主 APK 的资源去问，副作用就是「顺手把 pathList 填好」。
 *
 * 之后再走 [fromClassLoader] 就能读到路径。
 *
 * ## 兜底：`BaseDexClassLoader.getDexPaths()`
 *
 * ART 在 `BaseDexClassLoader` 上暴露了 `getDexPaths()`（@hide，返回 `List<String>`），
 * 它**内部就是读 pathList**、且会触发注册。直接反射调用比读字段更可靠。
 *
 * @return 是否成功触发（不保证之后一定能读到路径）
 */
private fun forceRegisterDexPaths(cl: ClassLoader?): Boolean {
    if (cl == null) return false
    var cur: ClassLoader? = cl
    var depth = 0
    while (cur != null && depth++ < 5) {
        // ① getDexPaths()（ART @hide，最直接）
        val viaApi = runCatching {
            val m = Class.forName("dalvik.system.BaseDexClassLoader")
                .getDeclaredMethod("getDexPaths").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val list = m.invoke(cur) as? List<String>
            list?.firstOrNull { it.endsWith(".apk", ignoreCase = true) && File(it).exists() }
        }.getOrNull()
        if (viaApi != null) return true

        // ② getResource() —— 副作用是触发 pathList 构造
        runCatching { cur!!.getResource("AndroidManifest.xml") }
        runCatching { cur!!.getResource("META-INF/MANIFEST.MF") }
        runCatching { cur!!.getResources("AndroidManifest.xml") }

        cur = runCatching { cur!!.parent }.getOrNull()
    }
    return false
}

/**
 * 把 ClassLoader 的真实类型与父链打进日志。
 *
 * ## 为什么必须有这个
 *
 * 前三次修复全是「猜」，结果三次都被真机日志打脸（`apkPath=null`）。
 * 根因是**从来没有真正看到过那个 ClassLoader 是什么类型**：
 *  - 是 `PathClassLoader`（有 path）？
 *  - 是 `InMemoryDexClassLoader`（无 path，只能另想办法）？
 *  - 是 npatch 自定义的某个子类？
 *  - `pathList` 是不是 null（惰性）？
 *
 * 这份 trace 一行就能定性，**下一轮不用再猜**。
 *
 * 输出（示例）：
 * ```
 * CL[0] class=dalvik.system.PathClassLoader pathList=present dexPaths=1
 * CL[1] class=java.lang.BootClassLoader pathList=absent  dexPaths=-
 * ```
 */
private fun traceClassLoader(cl: ClassLoader?) {
    var cur = cl
    var i = 0
    while (cur != null && i < 5) {
        val cls = cur.javaClass.name
        val hasPathList = runCatching {
            cur!!.javaClass.getDeclaredField("pathList").let { f ->
                f.isAccessible = true
                f.get(cur) != null
            }
        }.getOrElse { false }
        val dexPaths = runCatching {
            val m = Class.forName("dalvik.system.BaseDexClassLoader")
                .getDeclaredMethod("getDexPaths").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (m.invoke(cur) as? List<String>)?.size ?: -1
        }.getOrElse { -1 }
        logI("CL[$i] class=$cls pathList=${if (hasPathList) "present" else "absent"} dexPaths=$dexPaths")
        cur = runCatching { cur!!.parent }.getOrNull()
        i++
    }
    if (cl == null) logI("CL: hostClassLoader 为 null（调用方没传）")
}

/**
 * 从 `BaseDexClassLoader.getDexPaths()` 直接取 APK 路径（ART @hide）。
 *
 * 与 [fromClassLoader] 的分工：本函数走**公开 API 的内部实现**，
 * 不受 `pathList` 字段名/惰性初始化影响。
 */
private fun fromDexPathsApi(cl: ClassLoader?): String? {
    if (cl == null) return null
    var cur: ClassLoader? = cl
    var depth = 0
    while (cur != null && depth++ < 5) {
        runCatching {
            val m = Class.forName("dalvik.system.BaseDexClassLoader")
                .getDeclaredMethod("getDexPaths").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val list = m.invoke(cur) as? List<String>
            list?.forEach { p ->
                val apk = firstApk(p)
                if (apk != null) return apk
            }
        }
        // InMemoryDexClassLoader 也继承 BaseDexClassLoader，但 getDexPaths 会抛
        // （没有文件路径）—— 吞掉，继续找 parent。
        runCatching {
            val d = cur!!.javaClass.getDeclaredMethod("getDexPaths").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val list = d.invoke(cur) as? List<String>
            list?.forEach { p -> firstApk(p)?.let { return it } }
        }
        cur = runCatching { cur!!.parent }.getOrNull()
    }
    return null
}

/** 从 `a.apk:b.oat:...` 里取第一个 `.apk` 段；没有则返回 null。 */
private fun firstApk(raw: String): String? =
    raw.split(File.pathSeparator)
        .map { it.trim() }
        .firstOrNull { it.endsWith(".apk", ignoreCase = true) && File(it).exists() }