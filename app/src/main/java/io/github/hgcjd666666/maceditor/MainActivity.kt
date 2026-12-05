package io.github.hgcjd666666.maceditor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.text.InputFilter
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.snackbar.Snackbar
import io.github.hgcjd666666.maceditor.databinding.ActivityMainBinding
import io.github.hgcjd666666.maceditor.hookers.WifiServiceHooker
import io.github.hgcjd666666.maceditor.utils.MacTextWatcher
import io.github.hgcjd666666.maceditor.utils.MacUtils
import io.github.hgcjd666666.maceditor.utils.PrefManager
import io.github.hgcjd666666.maceditor.utils.Toggle
import io.github.hgcjd666666.maceditor.utils.XposedChecker

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private var updatingUI = false
    private var querySentAt = 0L
    private val statusRefresh = Runnable { _updateStatusCard() }
    private val toggles by lazy {
        mapOf(
            binding.useSeedSwitch to Toggle.USE_SEED,
            binding.forceStaSwitch to Toggle.FORCE_STA,
            binding.forceApSwitch to Toggle.FORCE_AP,
            binding.forceP2pSwitch to Toggle.FORCE_P2P
        )
    }

    private val macReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            _refreshDeviceMac()
            _updateStatusCard()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)

        _setupToggles()
        _setupSeedCard()
        binding.footerNote.text = getString(R.string.footer_note, getString(R.string.force_mac_randomization_label))

        PrefManager.loadPrefs { runOnUiThread { _refreshAll() } }
        _refreshAll()
    }

    override fun onResume() {
        super.onResume()
        ContextCompat.registerReceiver(
            this,
            macReceiver,
            IntentFilter(MacBroadcastReceiver.ACTION_MAC_DETECTED),
            // 必须 EXPORTED：广播来自 system_server，另一个 UID，NOT_EXPORTED 收不到
            ContextCompat.RECEIVER_EXPORTED
        )
        // 主动问一次 system_server：当前连的是哪个网、MAC 多少
        querySentAt = System.currentTimeMillis()
        sendBroadcast(Intent(WifiServiceHooker.ACTION_QUERY_STATE).setPackage("android"))
        _refreshAll()
        // 没人应答就说明 hook 没起来，稍后再判一次状态
        binding.root.postDelayed(statusRefresh, 1500)
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(macReceiver)
    }

    override fun onDestroy() {
        binding.root.removeCallbacks(statusRefresh)
        super.onDestroy()
    }

    private fun _refreshAll() {
        updatingUI = true
        _updateStatusCard()
        _refreshDeviceMac()
        toggles.forEach { (sw, t) -> sw.isChecked = PrefManager.get(t) }
        val savedSeed = PrefManager.getSeed()
        if (savedSeed.isNotEmpty() && binding.edittextSeed.text.isNullOrEmpty()) {
            binding.edittextSeed.setText(savedSeed)
        }
        updatingUI = false
    }

    /**
     * deviceMac 一旦写进去就永久留着，重启后 hook 没起来也还是旧值。
     * 所以再看一眼最近一次响应是否发生在这轮查询之后。
     */
    private fun _isSystemServerHooked(): Boolean {
        val prefs = getSharedPreferences(MacBroadcastReceiver.PREFS_NAME, MODE_PRIVATE)
        if (prefs.getString("deviceMac", null) == null) return false
        if (querySentAt == 0L) return true
        return prefs.getLong("lastSeen", 0L) >= querySentAt
    }

    private fun _updateStatusCard() {
        val enabled = XposedChecker.isEnabled()
        val hooked = enabled && _isSystemServerHooked()
        val hookOn = hooked && PrefManager.get(Toggle.USE_SEED)

        when {
            !enabled -> {
                binding.moduleStatusIcon.setImageResource(R.drawable.ic_disabled_24)
                binding.moduleStatus.text = getString(R.string.status_not_activated)
                binding.serviceStatus.text = getString(R.string.status_detail_not_activated)
            }
            !hooked -> {
                binding.moduleStatusIcon.setImageResource(R.drawable.ic_error_24)
                binding.moduleStatus.text = getString(R.string.status_inactive)
                binding.serviceStatus.text = getString(R.string.status_detail_inactive)
            }
            !hookOn -> {
                binding.moduleStatusIcon.setImageResource(R.drawable.ic_warning_24)
                binding.moduleStatus.text = getString(R.string.status_activated)
                binding.serviceStatus.text = getString(R.string.status_detail_hook_off)
            }
            else -> {
                binding.moduleStatusIcon.setImageResource(R.drawable.ic_baseline_router_24)
                binding.moduleStatus.text = getString(R.string.status_activated)
                binding.serviceStatus.text = getString(R.string.status_detail_hook_on)
            }
        }
    }

    private fun _setupToggles() {
        toggles.forEach { (sw, t) ->
            sw.setOnCheckedChangeListener { _, checked ->
                if (updatingUI) return@setOnCheckedChangeListener
                PrefManager.set(t, checked)
                _updateStatusCard()
            }
        }
    }

    private fun _refreshDeviceMac() {
        val prefs = getSharedPreferences(MacBroadcastReceiver.PREFS_NAME, MODE_PRIVATE)
        val ssid = prefs.getString("ssid", null)
        val mac = prefs.getString("deviceMac", null)
        binding.textviewCurrentSsid.text = ssid?.takeIf { it.isNotEmpty() } ?: getString(R.string.mac_not_set)
        // 优先用系统给该网络存的 macRandomizationSetting，读不到再退回本地管理位判断
        val setting = prefs.getInt("macRandomizationSetting", -1)
        val isRandom = when (setting) {
            0 -> false
            1, 2, 3 -> true
            else -> mac != null && MacUtils.isRandomMac(mac)
        }
        binding.textviewCurrentMac.text = if (mac.isNullOrEmpty()) {
            getString(R.string.mac_not_set)
        } else {
            getString(if (isRandom) R.string.mac_random else R.string.mac_device, mac)
        }
    }

    private fun _setupSeedCard() {
        val editText = binding.edittextSeed
        editText.filters = arrayOf(InputFilter.AllCaps(), InputFilter.LengthFilter(17))
        editText.addTextChangedListener(MacTextWatcher())

        // 随机新 MAC 就是本模块最有用的那个动作：生成、保存、立刻切过去
        binding.btnGenerateSeed.setOnClickListener {
            val mac = MacUtils.generateRandom()
            editText.setText(mac)
            PrefManager.setSeed(mac)
            sendBroadcast(Intent(WifiServiceHooker.ACTION_APPLY_MAC))
            Snackbar.make(binding.root, R.string.seed_applied, Snackbar.LENGTH_LONG).show()
        }

        binding.btnApplySeed.setOnClickListener {
            val seed = MacUtils.normalize(editText.text.toString())
            if (seed.isEmpty()) {
                Snackbar.make(binding.root, R.string.seed_empty, Snackbar.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (MacUtils.validate(seed) != MacUtils.ValidationResult.VALID) {
                Snackbar.make(binding.root, R.string.seed_invalid, Snackbar.LENGTH_LONG).show()
                return@setOnClickListener
            }

            editText.setText(seed)
            PrefManager.setSeed(seed)
            sendBroadcast(Intent(WifiServiceHooker.ACTION_APPLY_MAC))
            Snackbar.make(binding.root, R.string.seed_applied, Snackbar.LENGTH_LONG).show()
        }
    }

}
