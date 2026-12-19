package com.github.kr328.clash.myxl

import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

object MyXlConfig {
    const val BASE_API_URL = "https://api.myxl.xlaxiata.co.id"
    const val BASE_CIAM_URL = "https://gede.ciam.xlaxiata.co.id"
    const val BASIC_AUTH =
        "OWZjOTdlZDEtNmEzMC00OGQ1LTk1MTYtNjBjNTNjZTNhMTM1OllEV21GNExKajlYSUt3UW56eTJlMmxiMHRKUWIyOW8z"
    const val AX_FP_KEY = "18b4d589826af50241177961590e6693"
    const val UA = "myXL / 8.9.0(1202); com.android.vending; (google; Pixel 7; SDK 36; Android 16)"
    const val API_KEY = "vT8tINqHaOxXbGE7eOWAhA=="
    const val XDATA_KEY = "5dccbf08920a5527b99e222789c34bb7"
    const val AX_API_SIG_KEY = "18b4d589826af50241177961590e6693"
    const val X_API_BASE_SECRET =
        "mU1Y4n1vBjf3M7tMnRkFU08mVyUJHed8B5En3EAniu1mXLixeuASmBmKnkyzVziOye7rG5nIekMdthensbQMcOJ6SLnrkGyfXALD7mrBC6vuWv6G01pmD3XlU5rT7Tzx"
    const val APP_VERSION = "8.9.0"
}

object MyXlCrypto {
    private val gmt7TimeZone: TimeZone = TimeZone.getTimeZone("GMT+07:00")

    fun normalizeMsisdn(input: String): String? {
        val digits = input.trim().filter { it.isDigit() }
        val normalized = when {
            digits.startsWith("628") -> digits
            digits.startsWith("08") -> "62" + digits.substring(1)
            digits.startsWith("8") -> "62$digits"
            else -> return null
        }
        return normalized.takeIf { it.startsWith("628") && it.length in 10..15 }
    }

    fun generateAxFingerprint(): String {
        val rnd1 = Random.nextInt(1000, 9999)
        val rnd2 = Random.nextInt(1000, 9999)
        val plain = "samsung$rnd1|SM-N93$rnd2|en|720x1540|GMT07:00|192.168.1.1|1.0|Android 13|6281398370564"
        val keySpec = SecretKeySpec(MyXlConfig.AX_FP_KEY.toByteArray(StandardCharsets.US_ASCII), "AES")
        val ivSpec = IvParameterSpec(ByteArray(16))
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, ivSpec)
        val encrypted = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
        return Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(StandardCharsets.UTF_8))
        return digest.toHexString()
    }

    private fun deriveIv(xtimeMs: Long): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(xtimeMs.toString().toByteArray(StandardCharsets.UTF_8))
        val hex = digest.toHexString()
        return hex.substring(0, 16).toByteArray(StandardCharsets.US_ASCII)
    }

    fun encryptXdata(plaintext: String, xtimeMs: Long): String {
        val keySpec = SecretKeySpec(MyXlConfig.XDATA_KEY.toByteArray(StandardCharsets.US_ASCII), "AES")
        val ivSpec = IvParameterSpec(deriveIv(xtimeMs))
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, ivSpec)
        val encrypted = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        return Base64.encodeToString(encrypted, Base64.URL_SAFE or Base64.NO_WRAP)
    }

    fun decryptXdata(xdata: String, xtimeMs: Long): String {
        val keySpec = SecretKeySpec(MyXlConfig.XDATA_KEY.toByteArray(StandardCharsets.US_ASCII), "AES")
        val ivSpec = IvParameterSpec(deriveIv(xtimeMs))
        val encrypted = Base64.decode(xdata.trim(), Base64.URL_SAFE)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec)
        val decrypted = cipher.doFinal(encrypted)
        return String(decrypted, StandardCharsets.UTF_8)
    }

    fun makeXSignature(idToken: String, method: String, path: String, sigTimeSec: Long): String {
        val keyStr = "${MyXlConfig.X_API_BASE_SECRET};$idToken;$method;$path;$sigTimeSec"
        val msg = "$idToken;$sigTimeSec;"
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(keyStr.toByteArray(StandardCharsets.UTF_8), "HmacSHA512"))
        return mac.doFinal(msg.toByteArray(StandardCharsets.UTF_8)).toHexString()
    }

    fun makeAxApiSignature(
        tsForSign: String,
        contact: String,
        code: String,
        contactType: String,
    ): String {
        val preimage = "${tsForSign}password${contactType}${contact}${code}openid"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(MyXlConfig.AX_API_SIG_KEY.toByteArray(StandardCharsets.US_ASCII), "HmacSHA256"))
        val digest = mac.doFinal(preimage.toByteArray(StandardCharsets.UTF_8))
        return Base64.encodeToString(digest, Base64.NO_WRAP)
    }

    fun javaLikeTimestamp(epochMs: Long = System.currentTimeMillis()): String {
        val date = Date(epochMs)
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
            timeZone = gmt7TimeZone
        }
        val centis = ((epochMs % 1000L) / 10L).toInt().coerceIn(0, 99)
        return String.format(Locale.US, "%s.%02d+07:00", fmt.format(date), centis)
    }

    fun tsGmt7WithoutColon(epochMs: Long = System.currentTimeMillis()): String {
        val date = Date(epochMs)
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US).apply {
            timeZone = gmt7TimeZone
        }
        return fmt.format(date) + "+0700"
    }

    private fun ByteArray.toHexString(): String {
        val chars = CharArray(size * 2)
        val hexChars = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = hexChars[v ushr 4]
            chars[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(chars)
    }
}
