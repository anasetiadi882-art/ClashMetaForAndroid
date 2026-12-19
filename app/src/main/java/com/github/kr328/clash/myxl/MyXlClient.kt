package com.github.kr328.clash.myxl

import android.util.Base64
import com.github.kr328.clash.design.model.XlQuotaBenefit
import com.github.kr328.clash.design.model.XlQuotaPackage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID

data class XlAuthTokens(
    val refreshToken: String,
    val accessToken: String,
    val idToken: String,
)

data class XlProfileInfo(
    val subscriberId: String,
    val subscriptionType: String,
)

data class XlBalanceInfo(
    val remaining: Long,
    val expiredAtEpochSec: Long?,
)

data class XlDashboardFetchResult(
    val session: XlAccountSession,
    val balance: XlBalanceInfo?,
    val packages: List<XlQuotaPackage>,
)

class MyXlClient(private val store: MyXlAccountStore) {
    suspend fun requestOtp(msisdn: String): String = withContext(Dispatchers.IO) {
        val normalized = MyXlCrypto.normalizeMsisdn(msisdn)
            ?: throw IllegalArgumentException("Format nomor harus 08xx atau 628xx")
        val (deviceId, fp) = store.getOrCreateDeviceIdentity()
        val url = "${MyXlConfig.BASE_CIAM_URL}/realms/xl-ciam/auth/otp" +
            "?contact=${urlEncode(normalized)}&contactType=SMS&alternateContact=false"

        val headers = mapOf(
            "Authorization" to "Basic ${MyXlConfig.BASIC_AUTH}",
            "Ax-Device-Id" to deviceId,
            "Ax-Fingerprint" to fp,
            "Ax-Request-At" to MyXlCrypto.javaLikeTimestamp(),
            "Ax-Request-Device" to "samsung",
            "Ax-Request-Device-Model" to "SM-N935F",
            "Ax-Request-Id" to UUID.randomUUID().toString(),
            "Ax-Substype" to "PREPAID",
            "Content-Type" to "application/json",
            "User-Agent" to MyXlConfig.UA,
        )

        val resp = httpRequest("GET", url, headers, null)
        val json = try {
            JSONObject(resp.body)
        } catch (_: Exception) {
            throw IOException("Respon OTP tidak valid (${resp.code})")
        }
        val subscriberId = json.optString("subscriber_id", "")
        if (subscriberId.isEmpty()) {
            val err = json.optString("error_description")
                .ifEmpty { json.optString("error") }
                .ifEmpty { "Gagal meminta OTP (${resp.code})" }
            throw IOException(err)
        }
        subscriberId
    }

    suspend fun loginWithOtp(msisdn: String, otpCode: String): XlAccountSession = withContext(Dispatchers.IO) {
        val normalized = MyXlCrypto.normalizeMsisdn(msisdn)
            ?: throw IllegalArgumentException("Format nomor harus 08xx atau 628xx")
        val cleanOtp = otpCode.trim()
        if (cleanOtp.length != 6 || !cleanOtp.all { it.isDigit() }) {
            throw IllegalArgumentException("Kode OTP harus 6 digit angka")
        }

        val tokens = submitOtp("SMS", normalized, cleanOtp)
        val profile = fetchProfile(tokens)

        val session = XlAccountSession(
            number = normalized,
            subscriberId = profile.subscriberId,
            subscriptionType = profile.subscriptionType,
            refreshToken = tokens.refreshToken,
            accessToken = tokens.accessToken,
            idToken = tokens.idToken,
        )
        store.saveAccount(session, setAsActive = true)
        session
    }

    suspend fun refreshDashboard(account: XlAccountSession): XlDashboardFetchResult = withContext(Dispatchers.IO) {
        var current = account
        if (current.idToken.isEmpty() || current.accessToken.isEmpty()) {
            current = refreshTokens(current)
        }

        var balance: XlBalanceInfo?
        var packages: List<XlQuotaPackage>
        try {
            balance = fetchBalance(current)
            packages = fetchMyPackages(current)
        } catch (_: Exception) {
            current = refreshTokens(current)
            balance = fetchBalance(current)
            packages = fetchMyPackages(current)
        }

        val updated = current.copy(
            cachedBalance = balance?.remaining ?: current.cachedBalance,
            cachedExpiredAt = balance?.expiredAtEpochSec ?: current.cachedExpiredAt,
            cachedPackages = packages,
        )
        store.saveAccount(updated, setAsActive = store.getActiveNumber() == updated.number)
        XlDashboardFetchResult(updated, balance, packages)
    }

    private fun refreshTokens(account: XlAccountSession): XlAccountSession {
        val (deviceId, fp) = store.getOrCreateDeviceIdentity()
        val url = "${MyXlConfig.BASE_CIAM_URL}/realms/xl-ciam/protocol/openid-connect/token"
        val headers = mapOf(
            "ax-request-at" to MyXlCrypto.tsGmt7WithoutColon(),
            "ax-device-id" to deviceId,
            "ax-request-id" to UUID.randomUUID().toString(),
            "ax-request-device" to "samsung",
            "ax-request-device-model" to "SM-N935F",
            "ax-fingerprint" to fp,
            "authorization" to "Basic ${MyXlConfig.BASIC_AUTH}",
            "user-agent" to MyXlConfig.UA,
            "ax-substype" to "PREPAID",
            "content-type" to "application/x-www-form-urlencoded",
        )
        val body = "grant_type=refresh_token&refresh_token=${urlEncode(account.refreshToken)}"
        val resp = httpRequest("POST", url, headers, body)

        val newTokens = if (resp.code == 400) {
            val json = runCatching { JSONObject(resp.body) }.getOrNull()
            if (json?.optString("error_description") == "Session not active" && account.subscriberId.isNotEmpty()) {
                val exchangeCode = extendSession(account.subscriberId)
                submitOtp("DEVICEID", account.subscriberId, exchangeCode)
            } else {
                val err = json?.optString("error_description")
                    ?.ifEmpty { json.optString("error") }
                    ?: "Sesi kedaluwarsa, silakan login OTP ulang"
                throw IOException(err)
            }
        } else if (resp.code in 200..299) {
            parseTokensResponse(resp.body)
        } else {
            throw IOException("Gagal refresh token (${resp.code})")
        }

        val profile = runCatching { fetchProfile(newTokens) }.getOrNull()
        val updated = account.copy(
            subscriberId = profile?.subscriberId?.ifEmpty { account.subscriberId } ?: account.subscriberId,
            subscriptionType = profile?.subscriptionType?.ifEmpty { account.subscriptionType } ?: account.subscriptionType,
            refreshToken = newTokens.refreshToken,
            accessToken = newTokens.accessToken,
            idToken = newTokens.idToken,
        )
        store.saveAccount(updated, setAsActive = store.getActiveNumber() == updated.number)
        return updated
    }

    private fun extendSession(subscriberId: String): String {
        val (deviceId, fp) = store.getOrCreateDeviceIdentity()
        val b64Sub = Base64.encodeToString(subscriberId.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
        val url = "${MyXlConfig.BASE_CIAM_URL}/realms/xl-ciam/auth/extend-session" +
            "?contact=${urlEncode(b64Sub)}&contactType=DEVICEID"

        val headers = mapOf(
            "Authorization" to "Basic ${MyXlConfig.BASIC_AUTH}",
            "Ax-Device-Id" to deviceId,
            "Ax-Fingerprint" to fp,
            "Ax-Request-At" to MyXlCrypto.javaLikeTimestamp(),
            "Ax-Request-Device" to "samsung",
            "Ax-Request-Device-Model" to "SM-N935F",
            "Ax-Request-Id" to UUID.randomUUID().toString(),
            "Ax-Substype" to "PREPAID",
            "Content-Type" to "application/json",
            "User-Agent" to MyXlConfig.UA,
        )

        val resp = httpRequest("GET", url, headers, null)
        if (resp.code !in 200..299) {
            throw IOException("Gagal extend session (${resp.code})")
        }
        val json = JSONObject(resp.body)
        val exchangeCode = json.optJSONObject("data")?.optString("exchange_code", "").orEmpty()
        if (exchangeCode.isEmpty()) {
            throw IOException("Sesi habis, silakan login ulang")
        }
        return exchangeCode
    }

    private fun submitOtp(contactType: String, contact: String, code: String): XlAuthTokens {
        val (deviceId, fp) = store.getOrCreateDeviceIdentity()
        val finalContact = if (contactType == "DEVICEID") {
            Base64.encodeToString(contact.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
        } else {
            contact
        }

        val nowMs = System.currentTimeMillis()
        val tsForSign = MyXlCrypto.tsGmt7WithoutColon(nowMs)
        val tsHeader = MyXlCrypto.tsGmt7WithoutColon(nowMs - 5 * 60 * 1000L)
        val signature = MyXlCrypto.makeAxApiSignature(tsForSign, finalContact, code, contactType)

        val url = "${MyXlConfig.BASE_CIAM_URL}/realms/xl-ciam/protocol/openid-connect/token"
        val headers = mapOf(
            "Authorization" to "Basic ${MyXlConfig.BASIC_AUTH}",
            "Ax-Api-Signature" to signature,
            "Ax-Device-Id" to deviceId,
            "Ax-Fingerprint" to fp,
            "Ax-Request-At" to tsHeader,
            "Ax-Request-Device" to "samsung",
            "Ax-Request-Device-Model" to "SM-N935F",
            "Ax-Request-Id" to UUID.randomUUID().toString(),
            "Ax-Substype" to "PREPAID",
            "Content-Type" to "application/x-www-form-urlencoded",
            "User-Agent" to MyXlConfig.UA,
        )
        val payload = "contactType=$contactType&code=${urlEncode(code)}&grant_type=password" +
            "&contact=${urlEncode(finalContact)}&scope=openid"

        val resp = httpRequest("POST", url, headers, payload)
        return parseTokensResponse(resp.body)
    }

    private fun parseTokensResponse(body: String): XlAuthTokens {
        val json = try {
            JSONObject(body)
        } catch (_: Exception) {
            throw IOException("Respon token tidak valid")
        }
        if (json.has("error")) {
            val msg = json.optString("error_description")
                .ifEmpty { json.optString("error") }
            throw IOException(msg)
        }
        val idToken = json.optString("id_token", "")
        val accessToken = json.optString("access_token", "")
        val refreshToken = json.optString("refresh_token", "")
        if (idToken.isEmpty() || refreshToken.isEmpty()) {
            throw IOException("Token login tidak lengkap")
        }
        return XlAuthTokens(
            refreshToken = refreshToken,
            accessToken = accessToken,
            idToken = idToken,
        )
    }

    private fun fetchProfile(tokens: XlAuthTokens): XlProfileInfo {
        val payload = JSONObject().apply {
            put("access_token", tokens.accessToken)
            put("app_version", MyXlConfig.APP_VERSION)
            put("is_enterprise", false)
            put("lang", "en")
        }
        val res = sendApiRequest("api/v8/profile", payload, tokens.idToken)
        val profile = res.optJSONObject("data")?.optJSONObject("profile")
            ?: throw IOException("Gagal memuat profil akun XL")
        return XlProfileInfo(
            subscriberId = profile.optString("subscriber_id", ""),
            subscriptionType = profile.optString("subscription_type", "PREPAID").ifEmpty { "PREPAID" },
        )
    }

    private fun fetchBalance(account: XlAccountSession): XlBalanceInfo? {
        val payload = JSONObject().apply {
            put("is_enterprise", false)
            put("lang", "en")
        }
        val res = sendApiRequest("api/v8/packages/balance-and-credit", payload, account.idToken)
        val balanceObj = res.optJSONObject("data")?.optJSONObject("balance") ?: return null
        val remaining = balanceObj.optLong("remaining", 0L)
        val expiredAt = if (balanceObj.has("expired_at") && !balanceObj.isNull("expired_at")) {
            balanceObj.optLong("expired_at").takeIf { it > 0L }
        } else {
            null
        }
        return XlBalanceInfo(remaining, expiredAt)
    }

    private fun fetchMyPackages(account: XlAccountSession): List<XlQuotaPackage> {
        val payload = JSONObject().apply {
            put("is_enterprise", false)
            put("lang", "en")
            put("family_member_id", "")
        }
        val res = sendApiRequest("api/v8/packages/quota-details", payload, account.idToken)
        val status = res.optString("status", "")
        if (!status.equals("SUCCESS", ignoreCase = true)) {
            val msg = res.optString("message")
                .ifEmpty { res.optString("error") }
                .ifEmpty { "Gagal memuat rincian kuota ($status)" }
            throw IOException(msg)
        }

        val quotas = res.optJSONObject("data")?.optJSONArray("quotas") ?: return emptyList()
        val packages = mutableListOf<XlQuotaPackage>()
        for (i in 0 until quotas.length()) {
            val q = quotas.optJSONObject(i) ?: continue
            val benefitsJson = q.optJSONArray("benefits")
            val benefits = mutableListOf<XlQuotaBenefit>()
            if (benefitsJson != null) {
                for (j in 0 until benefitsJson.length()) {
                    val b = benefitsJson.optJSONObject(j) ?: continue
                    benefits.add(
                        XlQuotaBenefit(
                            name = b.optString("name", ""),
                            dataType = b.optString("data_type", "DATA"),
                            remaining = b.optLong("remaining", 0L),
                            total = b.optLong("total", 0L),
                        )
                    )
                }
            }
            packages.add(
                XlQuotaPackage(
                    name = q.optString("name", "Paket"),
                    groupName = q.optString("group_name", ""),
                    quotaCode = q.optString("quota_code", ""),
                    benefits = benefits,
                )
            )
        }
        return packages
    }

    private fun sendApiRequest(path: String, payload: JSONObject, idToken: String): JSONObject {
        val xtimeMs = System.currentTimeMillis()
        val sigTimeSec = xtimeMs / 1000L
        val xdata = MyXlCrypto.encryptXdata(payload.toString(), xtimeMs)
        val xSig = MyXlCrypto.makeXSignature(idToken, "POST", path, sigTimeSec)

        val bodyJson = JSONObject().apply {
            put("xdata", xdata)
            put("xtime", xtimeMs)
        }

        val headers = mapOf(
            "content-type" to "application/json; charset=utf-8",
            "user-agent" to MyXlConfig.UA,
            "x-api-key" to MyXlConfig.API_KEY,
            "authorization" to "Bearer $idToken",
            "x-hv" to "v3",
            "x-signature-time" to sigTimeSec.toString(),
            "x-signature" to xSig,
            "x-request-id" to UUID.randomUUID().toString(),
            "x-request-at" to MyXlCrypto.javaLikeTimestamp(xtimeMs),
            "x-version-app" to MyXlConfig.APP_VERSION,
        )

        val url = "${MyXlConfig.BASE_API_URL}/$path"
        val resp = httpRequest("POST", url, headers, bodyJson.toString())
        val outer = try {
            JSONObject(resp.body)
        } catch (_: Exception) {
            throw IOException("Respon MyXL tidak valid (${resp.code})")
        }

        if (outer.has("xdata") && outer.has("xtime")) {
            val decrypted = MyXlCrypto.decryptXdata(
                outer.getString("xdata"),
                outer.getLong("xtime"),
            )
            return JSONObject(decrypted)
        }

        if (resp.code !in 200..299) {
            val err = outer.optString("message")
                .ifEmpty { outer.optString("error") }
                .ifEmpty { "HTTP ${resp.code}" }
            throw IOException(err)
        }
        return outer
    }

    private data class HttpResponse(val code: Int, val body: String)

    private fun httpRequest(
        method: String,
        urlString: String,
        headers: Map<String, String>,
        body: String?,
    ): HttpResponse {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 12_000
            readTimeout = 20_000
            doInput = true
            for ((k, v) in headers) {
                setRequestProperty(k, v)
            }
            if (body != null) {
                doOutput = true
                outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            }
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            HttpResponse(code, text)
        } finally {
            conn.disconnect()
        }
    }

    private fun urlEncode(value: String): String {
        return URLEncoder.encode(value, "UTF-8")
    }
}
