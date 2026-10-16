package cn.nizou.sxd.util

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo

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
 * **`DexKitCoordinator.start()` 从未被调用**，DexKit 永不就绪，
 * 「任何答案为正确答案」「自定义分数」等依赖 DexKit 的功能整条静默失效。
 *
 * 这里按**可靠性降序**试多条路，任一成功即返回：
 *   1. `ActivityThread.currentApplication()`
 *   2. `ActivityThread.currentActivityThread().mInitialApplication` / `mApplication`
 *   3. `ActivityThread.currentActivityThread().mBoundApplication.appInfo`
 *   4. `ActivityThread.getSystemContext()`（最后兜底）
 */
fun hostApkPath(): String? {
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
            val appInfo = br.javaClass.getField("appInfo").get(br) as? ApplicationInfo
            appInfo?.sourceDir?.takeIf { it.isNotBlank() }?.let { return it }
        }
    }

    // 4) 系统上下文兜底
    runCatching {
        val at = Class.forName("android.app.ActivityThread")
        val ctx = at.getMethod("getSystemContext").invoke(null) as? Context
        ctx?.applicationInfo?.sourceDir?.takeIf { it.isNotBlank() }?.let { return it }
    }

    return null
}