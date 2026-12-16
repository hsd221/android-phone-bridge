package io.github.hsd221.phonebridge

import android.content.Context
import android.os.Binder
import android.os.Process
import org.json.JSONObject

/** 通过绑定应用的用户上下文查询，仅供本机权限页使用。 */
class ShizukuCatalogService(private val context: Context) : IAppCatalog.Stub() {
    override fun uid() = Process.myUid()
    override fun destroy() { kotlin.system.exitProcess(0) }

    override fun installedApps(): String? {
        if (uid() != 2000 || Binder.getCallingUid() != context.applicationInfo.uid) return null
        val identity = Binder.clearCallingIdentity()
        return try {
            val apps = context.localApps().mapValues { (_, label) -> label.take(128) }
            // 限制 Binder 响应大小，超长时仅返回包名。
            val result = JSONObject(apps).toString()
            if (result.length <= 200_000) result
            else JSONObject(apps.mapValues { "" }).toString().takeIf { it.length <= 200_000 }
        } finally { Binder.restoreCallingIdentity(identity) }
    }
}
