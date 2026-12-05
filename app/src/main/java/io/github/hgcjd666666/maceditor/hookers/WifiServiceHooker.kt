package io.github.hgcjd666666.maceditor.hookers

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.MacAddress
import android.util.Log
import io.github.hgcjd666666.maceditor.BuildConfig
import io.github.hgcjd666666.maceditor.TAG
import io.github.hgcjd666666.maceditor.utils.MacUtils
import io.github.hgcjd666666.maceditor.utils.seed
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method

class WifiServiceHooker {
    companion object {
        var module: XposedModule? = null
            private set

        const val ACTION_APPLY_MAC = "${BuildConfig.APPLICATION_ID}.ACTION_APPLY_MAC"
        const val ACTION_MAC_DETECTED = "${BuildConfig.APPLICATION_ID}.ACTION_MAC_DETECTED"
        private const val RECEIVER_CLASS = "${BuildConfig.APPLICATION_ID}.MacBroadcastReceiver"

        // 以下运行时状态会在热重载时被交接给下一代模块
        @Volatile
        var wifiClassLoader: ClassLoader? = null
            private set

        @Volatile
        var nativeInstance: Any? = null
            private set

        @Volatile
        var lastIfaceName: String? = null
            private set

        @Volatile
        var receiverRegistered: Boolean = false
            private set

        private var nativeSetStaMethod: Method? = null

        /**
         * 在 system_server 的 classloader 上 hook SystemServiceManager.loadClassFromLoader，
         * 等 WiFi 服务的 classloader 出现后再用它注册 WiFi 侧 hook。
         * WiFi 在 APEX(com.android.wifi) 里，system_server 的 classloader 看不到这些类。
         */
        @SuppressLint("PrivateApi")
        fun hook(cl: ClassLoader, module: XposedModule) {
            this.module = module
            WifiConfigHooker.hookResourceBooleans(module)
            val ssm = cl.loadClass("com.android.server.SystemServiceManager")
            module.hook(
                ssm.getDeclaredMethod("loadClassFromLoader", String::class.java, ClassLoader::class.java)
            ).intercept { chain ->
                val result = chain.proceed()
                val className = chain.getArg(0) as String
                if (className == "com.android.server.wifi.WifiService") {
                    val wifiCl = chain.getArg(1) as ClassLoader
                    module.log(Log.INFO, TAG, "WifiService classloader: " + wifiCl.javaClass.name)
                    hookWifiLayer(wifiCl, module)
                }
                result
            }
            module.log(Log.INFO, TAG, "Hooked SystemServiceManager.loadClassFromLoader")
        }

        /**
         * 热重载专用的恢复路径：WiFi 服务早已启动，不会再触发 loadClassFromLoader，
         * 因此直接用上一代模块留下的 WiFi classloader 重挂 hook。
         */
        fun rehookWifiLayer(
            module: XposedModule,
            wifiCl: ClassLoader,
            native: Any?,
            iface: String?,
            ssid: String,
            receiver: Boolean,
        ) {
            this.module = module
            nativeInstance = native
            lastIfaceName = iface
            receiverRegistered = receiver
            if (ssid.isNotEmpty()) WifiState.ssid = ssid
            try {
                hookWifiLayer(wifiCl, module)
                module.log(Log.INFO, TAG, "Rehooked wifi layer after hot reload")
            } catch (e: Throwable) {
                module.log(Log.ERROR, TAG, "Failed to rehook wifi layer: $e")
            }
        }

        /**
         * WiFi 服务只在 system_server 启动时经 loadClassFromLoader 出现一次，热重载会错过。
         * 这里从 ServiceManager 里已注册的 wifi binder 反推 APEX 的 classloader
         * （system_server 进程内拿到的是本地 WifiServiceImpl 对象）。
         */
        @SuppressLint("PrivateApi")
        fun findWifiClassLoader(): ClassLoader? {
            val names = arrayOf("wifi", "wifi_ap", "wifi_scan", "wifi_p2p", "wifinl80211")
            try {
                val smClass = Class.forName("android.os.ServiceManager")
                val getService = smClass.getMethod("getService", String::class.java)
                for (n in names) {
                    val binder = try {
                        getService.invoke(null, n)
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    val cl = binder.javaClass.classLoader ?: continue
                    try {
                        cl.loadClass("com.android.server.wifi.WifiConfigManager")
                        module?.log(Log.INFO, TAG, "Found wifi classloader via binder: " + binder.javaClass.name)
                        return cl
                    } catch (_: Throwable) {
                    }
                }
            } catch (e: Throwable) {
                module?.log(Log.WARN, TAG, "findWifiClassLoader failed: " + e)
            }
            return null
        }

        private fun hookWifiLayer(wifiCl: ClassLoader, module: XposedModule) {
            wifiClassLoader = wifiCl
            hookWifiNative(wifiCl, module)
            try {
                WifiConfigHooker.hook(wifiCl, module)
            } catch (e: Throwable) {
                module.log(Log.ERROR, TAG, "Failed to hook WifiConfigManager: $e")
            }
        }

        private fun hookWifiNative(wifiCl: ClassLoader, module: XposedModule) {
            try {
                val nativeClass = wifiCl.loadClass("com.android.server.wifi.WifiNative")
                val setStaMethod = nativeClass.getDeclaredMethod(
                    "setStaMacAddress", String::class.java, MacAddress::class.java
                )
                val setApMethod = nativeClass.getDeclaredMethod(
                    "setApMacAddress", String::class.java, MacAddress::class.java
                )
                nativeSetStaMethod = setStaMethod
                module.hook(setStaMethod).intercept(MacAddrHooker())
                module.hook(setApMethod).intercept(MacAddrHooker())
                module.log(Log.INFO, TAG, "Hooked WifiNative.setStaMacAddress and setApMacAddress")
            } catch (e: Throwable) {
                module.log(Log.ERROR, TAG, "Failed to hook WifiNative: $e")
            }
        }

        @SuppressLint("PrivateApi")
        private fun _getSystemContext(): Context? {
            return try {
                val at = Class.forName("android.app.ActivityThread")
                at.getMethod("currentApplication").invoke(null) as? Context
            } catch (_: Exception) {
                null
            }
        }

        private fun _registerApplyReceiver() {
            if (receiverRegistered) return
            val ctx = _getSystemContext() ?: return
            ctx.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    _applyMacDirectly()
                }
            }, IntentFilter(ACTION_APPLY_MAC), Context.RECEIVER_EXPORTED)
            receiverRegistered = true
            module?.log(Log.INFO, TAG, "Registered apply-MAC receiver in system_server")
        }

        private fun _applyMacDirectly() {
            val native = nativeInstance
            val method = nativeSetStaMethod
            val iface = lastIfaceName
            val ssid = WifiState.ssid
            if (native == null || method == null || iface == null || ssid.isEmpty()) {
                module?.log(Log.WARN, TAG, "Cannot apply MAC: native/iface/ssid missing")
                return
            }
            val prefs = module?.getRemotePreferences(BuildConfig.APPLICATION_ID)
            val seed = seed(prefs)
            if (seed.isEmpty()) {
                module?.log(Log.WARN, TAG, "Cannot apply MAC: empty seed")
                return
            }
            val mac = MacUtils.deriveMac(seed, ssid)
            try {
                method.invoke(native, iface, MacAddress.fromString(mac))
                module?.log(Log.INFO, TAG, "Directly applied MAC $mac on $iface (ssid=$ssid)")
            } catch (e: Exception) {
                module?.log(Log.ERROR, TAG, "Failed to apply MAC: $e")
            }
        }

        private fun _broadcastDeviceMac(mac: MacAddress) {
            try {
                val ctx = _getSystemContext() ?: return
                val intent = Intent(ACTION_MAC_DETECTED).apply {
                    putExtra("mac", mac.toString())
                    putExtra("ssid", WifiState.ssid)
                    setClassName(BuildConfig.APPLICATION_ID, RECEIVER_CLASS)
                }
                ctx.sendBroadcast(intent)
            } catch (e: Exception) {
                module?.log(Log.WARN, TAG, "Could not broadcast MAC: $e")
            }
        }

        class MacAddrHooker : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                nativeInstance = chain.thisObject
                lastIfaceName = chain.getArg(0) as? String
                _registerApplyReceiver()
                (chain.getArg(1) as? MacAddress)?.let { _broadcastDeviceMac(it) }
                return chain.proceed()
            }
        }
    }
}
