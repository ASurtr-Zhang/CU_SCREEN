package com.asurtr.cuso4ext

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * 宿主拉起扩展的入口（E1b-2）。
 *
 * 宿主在「启用扩展」时以显式 action + `setPackage` 拉起本 Activity（ext 的 Service
 * `exported=false`，外部只能经 Gateway 启动），本 Activity 只做一件事：
 * `startForegroundService(ExtService)` 后立即 `finish()`（无 UI、无权限副作用）。
 */
class ExtGatewayActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { startForegroundService(Intent(this, ExtService::class.java)) }
        finish()
    }
}
