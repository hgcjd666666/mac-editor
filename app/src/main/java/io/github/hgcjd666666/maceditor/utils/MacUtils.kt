package io.github.hgcjd666666.maceditor.utils

import java.security.MessageDigest
import kotlin.random.Random

object MacUtils {

    enum class ValidationResult {
        VALID, BAD_LENGTH, ALL_ZEROS, ODD_FIRST_OCTET
    }

    fun validate(mac: String): ValidationResult {
        if (mac.length != 17) return ValidationResult.BAD_LENGTH
        if (!mac.matches(Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$"))) return ValidationResult.BAD_LENGTH
        if (mac == "00:00:00:00:00:00") return ValidationResult.ALL_ZEROS
        val firstOctet = mac.substring(0, 2).toInt(16)
        if (firstOctet % 2 != 0) return ValidationResult.ODD_FIRST_OCTET
        return ValidationResult.VALID
    }

    fun normalize(mac: String): String = mac.trim().uppercase()

    /**
     * 本地管理地址（第一个字节 bit1 置位）就是随机 MAC；
     * 厂商烧进网卡的设备 MAC 是全局唯一地址，该位为 0。
     */
    fun isRandomMac(mac: String): Boolean {
        val first = normalize(mac).split(":").firstOrNull() ?: return false
        val value = first.toIntOrNull(16) ?: return false
        return value and 0x02 != 0
    }

    fun generateRandom(): String {
        val octets = ByteArray(6).also { Random.nextBytes(it) }
        var first = octets[0].toInt() and 0xFE
        if (first == 0) first = 2
        octets[0] = first.toByte()
        if (octets[5].toInt() and 0xFF == 0) octets[5] = 1
        return octets.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
    }

    /**
     * 由种子 + SSID 派生 MAC。
     *
     * SSID 拿不到（空 / <unknown ssid> / none）时，直接使用种子本身作为 MAC，
     * 这样即使 hook 拿不到网络名，功能仍然可控。
     */
    fun deriveMac(seed: String, ssid: String): String {
        val s = ssid.trim()
        if (s.isEmpty() || s.equals("<unknown ssid>", true) || s.equals("unknown", true) || s.equals("none", true)) {
            val normalized = normalize(seed)
            if (validate(normalized) == ValidationResult.VALID) return normalized
            return generateRandom()
        }

        val md = MessageDigest.getInstance("SHA-256")
        md.update(seed.toByteArray(Charsets.UTF_8))
        md.update(s.toByteArray(Charsets.UTF_8))
        val digest = md.digest()
        val octets = ByteArray(6) { digest[it] }
        octets[0] = ((octets[0].toInt() and 0xFE) or 0x02).toByte()
        return octets.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
    }
}
