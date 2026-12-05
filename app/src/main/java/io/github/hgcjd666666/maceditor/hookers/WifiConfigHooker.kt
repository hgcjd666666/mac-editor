package io.github.hgcjd666666.maceditor.hookers

import android.content.res.Resources
import android.net.MacAddress
import android.util.Log
import io.github.hgcjd666666.maceditor.BuildConfig
import io.github.hgcjd666666.maceditor.TAG
import io.github.hgcjd666666.maceditor.utils.MacUtils
import io.github.hgcjd666666.maceditor.utils.Toggle
import io.github.hgcjd666666.maceditor.utils.seed
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.concurrent.ConcurrentHashMap

/** 保存最近一次连接决策用到的网络信息，供「应用」按钮使用 */
object WifiState {
    @Volatile
    var ssid: String = ""
}

/**
 * hook WifiConfigManager.getRandomizedMacAndUpdateIfNeeded(WifiConfiguration)。
 *
 * 返回值就是系统准备下发的 MAC。参数里的 WifiConfiguration 带 SSID 与
 * macRandomizationSetting：0 = 设备 MAC，1 = 随机 MAC。
 */
class WifiConfigHooker {
    companion object {
        private var module: XposedModule? = null

        /** 资源布尔值 -> 对应的开关 */
        private val FORCE_KEYS = mapOf(
            "config_wifi_connected_mac_randomization_supported" to Toggle.FORCE_STA,
            "config_wifi_ap_mac_randomization_supported" to Toggle.FORCE_AP,
            "config_wifi_p2p_mac_randomization_supported" to Toggle.FORCE_P2P,
        )
        private val forceLogged = ConcurrentHashMap.newKeySet<String>()
        // 资源 id -> 名字。getResourceEntryName 开销不小，而 getBoolean 调用很频繁
        private val resourceNames = ConcurrentHashMap<Int, String>()

        /**
         * 强制随机化：让系统以为硬件支持 MAC 随机化。
         * hook Resources.getBoolean，按资源名把上面三个布尔值强制成 true，
         * 于是一直灰着的「隐私 / 使用随机 MAC」选项就会出现。
         */
        fun hookResourceBooleans(module: XposedModule) {
            this.module = module
            try {
                val getBoolean = Resources::class.java.getDeclaredMethod("getBoolean", Int::class.javaPrimitiveType)
                module.hook(getBoolean).intercept(ResourceBoolHooker())
                module.log(Log.INFO, TAG, "Hooked Resources.getBoolean for force randomization")
            } catch (e: Throwable) {
                module.log(Log.ERROR, TAG, "Failed to hook Resources.getBoolean: $e")
            }
        }

        class ResourceBoolHooker : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                val res = chain.thisObject as? Resources ?: return result
                val id = chain.getArg(0) as Int
                return try {
                    val name = resourceNames[id] ?: run {
                        val n = try {
                            res.getResourceEntryName(id)
                        } catch (_: Resources.NotFoundException) {
                            ""
                        }
                        if (n.isEmpty()) return result
                        resourceNames[id] = n
                        n
                    }
                    val toggle = FORCE_KEYS[name] ?: return result
                    if (!toggle.get(module?.getRemotePreferences(BuildConfig.APPLICATION_ID))) return result
                    if (forceLogged.add(name)) module?.log(Log.INFO, TAG, "Forced $name to true")
                    true
                } catch (_: Resources.NotFoundException) {
                    result
                }
            }
        }

        fun hook(cl: ClassLoader, module: XposedModule) {
            this.module = module
            val cfgClass = cl.loadClass("android.net.wifi.WifiConfiguration")
            val mgrClass = cl.loadClass("com.android.server.wifi.WifiConfigManager")
            val method = mgrClass.getDeclaredMethod("getRandomizedMacAndUpdateIfNeeded", cfgClass)
            module.hook(method).intercept(MacDeriveHooker())
            module.log(Log.INFO, TAG, "Hooked WifiConfigManager.getRandomizedMacAndUpdateIfNeeded")
        }

        /** 多种方式读 SSID：public 字段、getSsid()、以及退化处理 */
        private fun readSsid(cfg: Any?): String {
            if (cfg == null) return ""
            val candidates = ArrayList<String?>(4)
            try {
                candidates.add(cfg.javaClass.getField("SSID").get(cfg) as? String)
            } catch (_: Throwable) {
            }
            try {
                candidates.add(cfg.javaClass.getMethod("getSsid").invoke(cfg) as? String)
            } catch (_: Throwable) {
            }
            try {
                candidates.add(cfg.javaClass.getDeclaredField("mSSID").let { f ->
                    f.isAccessible = true
                    f.get(cfg) as? String
                })
            } catch (_: Throwable) {
            }
            for (c in candidates) {
                val s = c?.trim('"')?.trim()
                if (!s.isNullOrEmpty()) return s
            }
            return ""
        }

        private fun readRandomization(cfg: Any?): Int {
            if (cfg == null) return -1
            return try {
                cfg.javaClass.getField("macRandomizationSetting").getInt(cfg)
            } catch (e: Throwable) {
                -1
            }
        }

        class MacDeriveHooker : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val original = chain.proceed()
                val prefs = module?.getRemotePreferences(BuildConfig.APPLICATION_ID)

                val cfg = chain.getArg(0)
                val ssid = readSsid(cfg)
                val randomization = readRandomization(cfg)

                WifiState.ssid = ssid
                val originalMac = (original as? MacAddress)?.toString() ?: ""

                if (!Toggle.USE_SEED.get(prefs)) return original
                if (randomization == 0) {
                    // 系统设置为「使用设备 MAC」，尊重系统
                    return original
                }

                val seed = seed(prefs)
                if (seed.isEmpty()) return original

                val mac = MacUtils.deriveMac(seed, ssid)
                module?.log(
                    Log.INFO,
                    TAG,
                    "derive: ssid=\"$ssid\" rand=$randomization seed=$seed -> $mac (original=$originalMac)"
                )
                return MacAddress.fromString(mac)
            }
        }
    }
}
