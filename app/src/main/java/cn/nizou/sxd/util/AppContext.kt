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
    val at = Class.forName("android.app.ActivityThread")
    // invoke 可能返回 null（借壳/早期进程），必须用 as? 而不是 as，
    // 否则 Kotlin 的非空断言会在 null 上抛 NPE。
    at.getMethod("currentApplication").invoke(null) as? Application
}.getOrNull()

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
    // 0) 宿主 ClassLoader 直接反查（最可靠，不受进程状态影响）
    fromClassLoader(hostClassLoader)?.let { return it }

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

/** 从 `a.apk:b.oat:...` 里取第一个 `.apk` 段；没有则返回 null。 */
private fun firstApk(raw: String): String? =
    raw.split(File.pathSeparator)
        .map { it.trim() }
        .firstOrNull { it.endsWith(".apk", ignoreCase = true) && File(it).exists() }