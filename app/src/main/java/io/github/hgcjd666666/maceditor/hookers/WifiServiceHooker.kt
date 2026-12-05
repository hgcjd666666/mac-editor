package io.github.hgcjd666666.maceditor.hookers

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.MacAddress
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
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
        const val ACTION_QUERY_STATE = "${BuildConfig.APPLICATION_ID}.ACTION_QUERY_STATE"
        const val ACTION_MAC_DETECTED = "${BuildConfig.APPLICATION_ID}.ACTION_MAC_DETECTED"
        private const val CONTROL_PERMISSION = "${BuildConfig.APPLICATION_ID}.permission.CONTROL"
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

        @Volatile
        var queryReceiverRegistered: Boolean = false
            private set

        // 注册后由 system_server 的 Context 持有，必须自己留着引用才能注销
        private var applyReceiver: BroadcastReceiver? = null
        private var queryReceiver: BroadcastReceiver? = null
        private var networkWatcher: BroadcastReceiver? = null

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
            // 启动早期 ActivityManager 可能还没就绪，注册失败不能把这个 hook 带崩
            runCatching { _registerQueryReceiver() }
        }

        /**
         * UI 侧问一次「现在连的是哪个网、当前 MAC 是多少」。
         * 不能依赖 getRandomizedMacAndUpdateIfNeeded：系统对「使用设备 MAC」的网络
         * 不会调用它，SSID 就一直是空的。
         */
        private fun _registerQueryReceiver() {
            if (queryReceiverRegistered) return
            val ctx = _getSystemContext() ?: return
            val q = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    _broadcastCurrentState()
                }
            }
            try {
                ctx.registerReceiver(
                    q, IntentFilter(ACTION_QUERY_STATE), CONTROL_PERMISSION, null, Context.RECEIVER_EXPORTED
                )
                queryReceiver = q
            } catch (e: Throwable) {
                module?.log(Log.WARN, TAG, "Register query-state failed: $e")
                return
            }
            // 顺手盯住网络状态：切网 / 连上时主动推一次，UI 不用等下次进界面
            try {
                val w = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        @Suppress("DEPRECATION")
                        val extra = intent.getParcelableExtra<android.net.NetworkInfo>(WifiManager.EXTRA_NETWORK_INFO)
                        val connected = extra?.isConnected ?: false
                        if (!connected) return
                        // 连上之后 WifiInfo 还要一点时间才稳定
                        Handler(Looper.getMainLooper()).postDelayed({
                            _broadcastCurrentState()
                        }, 1000L)
                    }
                }
                ctx.registerReceiver(w, IntentFilter(WifiManager.NETWORK_STATE_CHANGED_ACTION), Context.RECEIVER_EXPORTED)
                networkWatcher = w
            } catch (e: Throwable) {
                module?.log(Log.WARN, TAG, "Could not watch network state: $e")
            }
            queryReceiverRegistered = true
            module?.log(Log.INFO, TAG, "Registered query-state receiver")
            // 立刻推一次，让界面知道 hook 真的活着
            Handler(Looper.getMainLooper()).postDelayed({ _broadcastCurrentState() }, 300L)
        }

        /** 热重载前把上一代注册的接收器全部摘掉，否则会越堆越多 */
        fun unregisterAll() {
            val ctx = _getSystemContext() ?: return
            var removed = 0
            for (r in listOf(applyReceiver, queryReceiver, networkWatcher)) {
                if (r == null) continue
                if (runCatching { ctx.unregisterReceiver(r) }.isSuccess) removed++
            }
            applyReceiver = null
            queryReceiver = null
            networkWatcher = null
            receiverRegistered = false
            queryReceiverRegistered = false
            module?.log(Log.INFO, TAG, "Unregistered $removed receivers before hot reload")
        }

        private fun _broadcastCurrentState() {
            val ctx = _getSystemContext() ?: return
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val info = try {
                wm.connectionInfo
            } catch (_: Throwable) {
                null
            }
            val rawSsid = info?.ssid?.trim('"').orEmpty()
            if (rawSsid.isNotEmpty() && !rawSsid.equals("<unknown ssid>", true)) {
                WifiState.ssid = rawSsid
            }
            var mac = info?.macAddress?.uppercase().orEmpty()
            // 未连接时系统给的是占位值，别当真
            if (mac == "02:00:00:00:00:00") mac = ""
            // 权威判断：系统为该网络存的 macRandomizationSetting
            // 0 = 设备 MAC，1 = 持久随机，2 = 每次随机
            val setting = try {
                @Suppress("DEPRECATION")
                wm.configuredNetworks?.firstOrNull { it.networkId == info?.networkId }
                    ?.macRandomizationSetting ?: -1
            } catch (_: Throwable) {
                -1
            }
            val intent = Intent(ACTION_MAC_DETECTED).apply {
                putExtra("mac", mac)
                putExtra("ssid", WifiState.ssid)
                putExtra("setting", setting)
                setClassName(BuildConfig.APPLICATION_ID, RECEIVER_CLASS)
            }
            try {
                ctx.sendBroadcast(intent)
                module?.log(Log.INFO, TAG, "Reported state: ssid=$rawSsid mac=$mac rand=$setting")
            } catch (e: Exception) {
                module?.log(Log.WARN, TAG, "Could not report state: $e")
            }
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
            queryReceiver: Boolean,
        ) {
            this.module = module
            nativeInstance = native
            lastIfaceName = iface
            receiverRegistered = receiver
            queryReceiverRegistered = queryReceiver
            _registerQueryReceiver()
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
            val r = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    _applyMacDirectly()
                }
            }
            try {
                ctx.registerReceiver(
                    r, IntentFilter(ACTION_APPLY_MAC), CONTROL_PERMISSION, null, Context.RECEIVER_EXPORTED
                )
                applyReceiver = r
            } catch (e: Throwable) {
                module?.log(Log.WARN, TAG, "Register apply-MAC failed: $e")
                return
            }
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
                // onSystemServerStarting 阶段还没有 Context，这里补一次
                _registerQueryReceiver()
                (chain.getArg(1) as? MacAddress)?.let { _broadcastDeviceMac(it) }
                return chain.proceed()
            }
        }
    }
}
