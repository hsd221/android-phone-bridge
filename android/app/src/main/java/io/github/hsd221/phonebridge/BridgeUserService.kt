package io.github.hsd221.phonebridge

import android.content.Context
import android.os.Binder
import android.os.Process
import kotlin.system.exitProcess

/** 仅向绑定本 APK 的用户提供固定接口，子接口的每次调用也必须核对身份。 */
class BridgeUserService(context: Context) : IBridgeUserService.Stub() {
    private val access = ShellAccess(context.applicationInfo.uid)
    private val input = ShizukuAdbService(access)
    private val launcher = ShizukuLauncherService(access)
    private val clipboard = ShizukuClipboardService(access)
    private val catalog = ShizukuCatalogService(context, access)

    override fun input(): IAdbTools = input.also { access.requireOwner() }
    override fun launcher(): IAppLauncher = launcher.also { access.requireOwner() }
    override fun clipboard(): IClipboardReader = clipboard.also { access.requireOwner() }
    override fun catalog(): IAppCatalog = catalog.also { access.requireOwner() }
    override fun destroy() = access.destroy()
}

internal class ShellAccess(private val ownerUid: Int) {
    val userId = ownerUid / 100000

    fun requireOwner(): Int {
        val uid = Process.myUid()
        if (uid != 2000 || Binder.getCallingUid() != ownerUid) throw SecurityException()
        return uid
    }

    fun destroy() {
        // 正常由 Shizuku 发出销毁事务。服务端断线时允许所属应用直接收尾。
        if (Binder.getCallingUid() != 2000) requireOwner()
        exitProcess(0)
    }
}
