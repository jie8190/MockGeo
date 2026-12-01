package com.mockgeo.core.engine

import android.app.AppOpsManager
import android.content.Context
import android.os.Build

/**
 * 「开发者选项 → 选择模拟位置信息应用」对应的 AppOps 检查。
 *
 * ProviderEngine 与启动自检共用同一实现，避免两处判断不一致。
 * 字符串版 OPSTR_MOCK_LOCATION 自 API 23 起公开（int 常量 OP_MOCK_LOCATION 是 @hide）。
 */
object MockLocationAppOps {
    fun isAllowed(context: Context): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return false
        val pkg = context.packageName ?: return false
        val uid = context.applicationInfo?.uid ?: return false
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_MOCK_LOCATION, uid, pkg)
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(AppOpsManager.OPSTR_MOCK_LOCATION, uid, pkg)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }
}
