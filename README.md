# MAC Editor for Android

[![Stars](https://img.shields.io/github/stars/jqssun/android-mac-editor)](https://github.com/jqssun/android-mac-editor/stargazers)
[![LSPosed](https://img.shields.io/github/downloads/Xposed-Modules-Repo/io.github.jqssun.maceditor/total?label=LSPosed&logo=Android&style=flat&labelColor=F48FB1&logoColor=ffffff)](https://github.com/Xposed-Modules-Repo/io.github.jqssun.maceditor/releases)
[![GitHub](https://img.shields.io/github/downloads/jqssun/android-mac-editor/total?label=GitHub&logo=GitHub)](https://github.com/jqssun/android-mac-editor/releases)
[![release](https://img.shields.io/github/v/release/jqssun/android-mac-editor)](https://github.com/jqssun/android-mac-editor/releases)
[![build](https://img.shields.io/github/actions/workflow/status/jqssun/android-mac-editor/apk.yml)](https://github.com/jqssun/android-mac-editor/actions/workflows/apk.yml)
[![license](https://img.shields.io/github/license/jqssun/android-mac-editor?color=green)](https://github.com/jqssun/android-mac-editor/blob/master/LICENSE)
[![](https://img.shields.io/badge/powered_by_dsh-4D6BFE?style=flat-square&logo=deepseek&logoColor=white)](https://github.com/deepseek-ai/deepseek-harness)

一个开源的 LSPosed 模块，用「种子 + SSID」派生 Wi-Fi MAC 地址：同一个网络永远拿到同一个 MAC，不同网络各不相同。既不会暴露真实硬件地址，也不用每次重连都换一张新脸。

## 为什么用种子，而不是一个统一的假 MAC

之前的做法是给所有网络统一覆盖同一个假 MAC。问题是所有连过的网络都看到同一个地址，把这台设备在各个网络之间关联起来几乎零成本——反而比不换更暴露。

现在改成 MAC = SHA-256(种子 + SSID) 的前 6 字节：每个网络一个互不相关的地址，跨网络关联不起来，同一网络内又稳定。种子在你手里，换一次整体轮换，旧身份一起作废。

## 兼容性

- Android 12+（实测 Android 13 / API 33）
- 已安装 LSPosed，libxposed API 101 以上（实测 API 102）
- 作用域需要包含「系统框架」

## 功能

- **按网络固定 MAC**：MAC 取 SHA-256(种子 + SSID) 的前 6 字节，并把本地管理位置 1。同一个 SSID 每次算出来都一样。
- **随机新 MAC**：一键换掉种子，所有网络一起换成新的一套，当前连接的这条立刻切换（会短暂断开重连）。
- **尊重系统设置**：网络在系统里设成「使用设备 MAC」时不覆盖，原样放行。
- **读不到 SSID 时**：直接用种子本身当 MAC，功能不至于失效。
- **热重载**：装完新包自己恢复，不用重启。

## 实现

接管的位置是 Wi-Fi 服务里真正决定下发哪个 MAC 的地方：

- `WifiConfigManager.getRandomizedMacAndUpdateIfNeeded(WifiConfiguration)`：系统按网络算出的随机 MAC 在这里被替换成派生值。
- `WifiNative.setStaMacAddress(String, MacAddress)`：把最终 MAC 写进驱动。
- `WifiNative.setApMacAddress(String, MacAddress)`：热点同理。

从 Android 13 起 Wi-Fi 在 APEX `com.android.wifi` 里，system_server 默认的 classloader 根本看不到这些类。所以还要 hook `SystemServiceManager.loadClassFromLoader(String, ClassLoader)`，等 `WifiService` 的 classloader 出现后，再用它注册上面三个 hook。

### 强制随机化

有些设备的硬件和驱动其实支持 MAC 随机化，但厂商没在软件上打开，网络详情里根本没有「隐私」这一项。打开模块里的开关后，模块 hook `Resources.getBoolean(int)`，按资源名把下面三个布尔值强制成 `true`：

- `config_wifi_connected_mac_randomization_supported`：标准 Wi-Fi
- `config_wifi_p2p_mac_randomization_supported`：Wi-Fi Direct / P2P
- `config_wifi_ap_mac_randomization_supported`：移动热点

热重载时 Wi-Fi 服务不会重新走 `loadClassFromLoader`，模块会从 `ServiceManager` 里已注册的 wifi binder 反推出同一个 classloader，把 hook 重新挂回去。

## 致谢

- [jqssun/android-mac-editor](https://github.com/jqssun/android-mac-editor)：本项目的前身，种子派生和热重载都是在这个基础上加的
- [David Berdik](https://f-droid.org/repo/com.berdik.macsposed_6_src.tar.gz) 提供了最初的 system_server hook 开源实现
