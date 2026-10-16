package cn.nizou.sxd.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import cn.nizou.sxd.HOST_PACKAGE_NAME
import cn.nizou.sxd.KEY_START_SETTINGS

fun Context.openSettingsInHostApp() {
    packageManager.getLaunchIntentForPackage(HOST_PACKAGE_NAME)?.run {
        addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        putExtra(KEY_START_SETTINGS, true)
        startActivity(this)
    } ?: Toast.makeText(this, "请先安装小猿口算App", Toast.LENGTH_SHORT).show()
}

/**
 * 打开模块仓库主页。
 *
 * ★★ 2026-10-16：**已从 GitHub 迁到自建 LocalHub**（用户要求「所有的都要改」）。
 *
 * | | 地址 |
 * |---|---|
 * | 仓库 | `https://sxd91.kdns.fr/sxd/cn.nizou.sxd` |
 * | 域名入口 | `sxd91.kdns.fr`（A 机，LocalHub 集群入口 + Caddy TLS） |
 *
 * 注意：LocalHub 是自建的多机分片集群，**推送必须直推持有分片的节点**
 * （本仓库分片在 B 机 `18.118.4.253`），推域名入口只会更新它的本地 cache。
 */
fun Context.openGithub() {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://sxd91.kdns.fr/sxd/cn.nizou.sxd"))
    startActivity(intent)
}