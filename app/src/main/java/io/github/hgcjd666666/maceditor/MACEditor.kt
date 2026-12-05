package io.github.hgcjd666666.maceditor

import android.util.Log
import io.github.hgcjd666666.maceditor.hookers.WifiServiceHooker
import io.github.hgcjd666666.maceditor.hookers.WifiState
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam

const val TAG = "MACEditor"

class MACEditor : XposedModule() {

    private var systemClassLoader: ClassLoader? = null

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        super.onSystemServerStarting(param)
        systemClassLoader = param.classLoader
        try {
            WifiServiceHooker.hook(param.classLoader, this)
        } catch (e: Throwable) {
            log(Log.ERROR, TAG, "Failed to hook wifi service manager: $e")
        }
    }

    private fun pickFrameworkClassLoader(): ClassLoader? {
        val candidates = ArrayList<ClassLoader?>(3)
        candidates.add(systemClassLoader)
        candidates.add(Thread.currentThread().contextClassLoader)
        for (cl in candidates) {
            if (cl == null) continue
            try {
                cl.loadClass("com.android.server.SystemServiceManager")
                return cl
            } catch (_: Throwable) {
            }
        }
        return null
    }

    /**
     * 热重载交接的状态：${系统 classloader, WiFi classloader, WifiNative 实例, 接口名, SSID, receiver 已注册}
     * WiFi 服务不会再次走 loadClassFromLoader，只能靠这里把 classloader 带过去。
     */
    override fun onHotReloading(param: HotReloadingParam): Boolean {
        val state = arrayOf<Any?>(
            pickFrameworkClassLoader(),
            WifiServiceHooker.wifiClassLoader,
            WifiServiceHooker.nativeInstance,
            WifiServiceHooker.lastIfaceName,
            WifiState.ssid,
            WifiServiceHooker.receiverRegistered,
            WifiServiceHooker.queryReceiverRegistered,
        )
        // 快照之后再注销：注销会清掉标志位，先注销的话传给下一代的就全是 false
        runCatching { WifiServiceHooker.unregisterAll() }
        param.setSavedInstanceState(state)
        log(
            Log.INFO, TAG,
            "onHotReloading: sys=" + (state[0] != null) + " wifi=" + (state[1] != null) +
                    " native=" + (state[2] != null) + " ssid=" + (state[4] as? String).orEmpty()
        )
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        super.onHotReloaded(param)
        param.oldHookHandles.forEach { runCatching { it.unhook() } }
        val saved = param.savedInstanceState
        val state = saved as? Array<*>
        val sysCl = (state?.getOrNull(0) as? ClassLoader) ?: (saved as? ClassLoader)
        val wifiCl = state?.getOrNull(1) as? ClassLoader
        val native = state?.getOrNull(2)
        val iface = state?.getOrNull(3) as? String
        val ssid = state?.getOrNull(4) as? String ?: ""
        val receiver = state?.getOrNull(5) as? Boolean ?: false
        val queryReceiver = state?.getOrNull(6) as? Boolean ?: false
        log(
            Log.INFO, TAG,
            "onHotReloaded: removed=" + param.oldHookHandles.size + " sys=" + (sysCl != null) +
                    " wifi=" + (wifiCl != null) + " native=" + (native != null)
        )
        if (!param.isSystemServer) return

        val frameworkCl = sysCl ?: pickFrameworkClassLoader()
        if (frameworkCl != null) {
            // 关键：存回字段，否则下一代热重载又没得传，链路断裂
            systemClassLoader = frameworkCl
            try {
                WifiServiceHooker.hook(frameworkCl, this)
            } catch (e: Throwable) {
                log(Log.ERROR, TAG, "Failed to hook wifi service manager: $e")
            }
        }
        // 上一代没交接过来时（比如断链后第一次热重载），主动把 WiFi 的 classloader 找回来
        val effectiveWifiCl = wifiCl ?: WifiServiceHooker.findWifiClassLoader()
        if (effectiveWifiCl != null) {
            WifiServiceHooker.rehookWifiLayer(this, effectiveWifiCl, native, iface, ssid, receiver, queryReceiver)
        } else {
            log(Log.WARN, TAG, "onHotReloaded: no wifi classloader, wifi hooks stay dead")
        }
    }
}
