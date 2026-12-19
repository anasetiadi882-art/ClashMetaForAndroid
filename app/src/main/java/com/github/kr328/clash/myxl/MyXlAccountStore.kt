package com.github.kr328.clash.myxl

import android.content.Context
import com.github.kr328.clash.design.model.XlAccountSummary
import com.github.kr328.clash.design.model.XlQuotaBenefit
import com.github.kr328.clash.design.model.XlQuotaPackage
import org.json.JSONArray
import org.json.JSONObject

data class XlAccountSession(
    val number: String,
    val subscriberId: String,
    val subscriptionType: String,
    val refreshToken: String,
    val accessToken: String,
    val idToken: String,
    val cachedBalance: Long? = null,
    val cachedExpiredAt: Long? = null,
    val cachedPackages: List<XlQuotaPackage> = emptyList(),
) {
    fun toSummary(): XlAccountSummary {
        return XlAccountSummary(
            number = number,
            subscriptionType = subscriptionType,
            balance = cachedBalance,
            expiredAtEpochSec = cachedExpiredAt,
        )
    }
}

class MyXlAccountStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun getOrCreateDeviceIdentity(): Pair<String, String> {
        var fp = prefs.getString(KEY_AX_FP, null)?.trim().orEmpty()
        var deviceId = prefs.getString(KEY_AX_DEVICE_ID, null)?.trim().orEmpty()
        if (fp.isEmpty() || deviceId.isEmpty()) {
            fp = MyXlCrypto.generateAxFingerprint()
            deviceId = MyXlCrypto.md5Hex(fp)
            prefs.edit()
                .putString(KEY_AX_FP, fp)
                .putString(KEY_AX_DEVICE_ID, deviceId)
                .apply()
        }
        return deviceId to fp
    }

    @Synchronized
    fun getAccounts(): List<XlAccountSession> {
        val raw = prefs.getString(KEY_ACCOUNTS, null) ?: return emptyList()
        val array = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return emptyList()
        }

        val result = mutableListOf<XlAccountSession>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val number = obj.optString("number", "").trim()
            val refreshToken = obj.optString("refreshToken", "").trim()
            if (number.isEmpty() || refreshToken.isEmpty()) continue

            val packages = parsePackages(obj.optJSONArray("cachedPackages"))
            result.add(
                XlAccountSession(
                    number = number,
                    subscriberId = obj.optString("subscriberId", ""),
                    subscriptionType = obj.optString("subscriptionType", "PREPAID").ifEmpty { "PREPAID" },
                    refreshToken = refreshToken,
                    accessToken = obj.optString("accessToken", ""),
                    idToken = obj.optString("idToken", ""),
                    cachedBalance = if (obj.has("cachedBalance") && !obj.isNull("cachedBalance")) {
                        obj.optLong("cachedBalance")
                    } else {
                        null
                    },
                    cachedExpiredAt = if (obj.has("cachedExpiredAt") && !obj.isNull("cachedExpiredAt")) {
                        obj.optLong("cachedExpiredAt")
                    } else {
                        null
                    },
                    cachedPackages = packages,
                )
            )
        }
        return result
    }

    @Synchronized
    fun getActiveNumber(): String? {
        val accounts = getAccounts()
        if (accounts.isEmpty()) return null
        val saved = prefs.getString(KEY_ACTIVE_NUMBER, null)?.trim()
        return accounts.firstOrNull { it.number == saved }?.number ?: accounts.first().number
    }

    @Synchronized
    fun getActiveAccount(): XlAccountSession? {
        val active = getActiveNumber() ?: return null
        return getAccounts().firstOrNull { it.number == active }
    }

    @Synchronized
    fun setActiveNumber(number: String) {
        prefs.edit().putString(KEY_ACTIVE_NUMBER, number).apply()
    }

    @Synchronized
    fun saveAccount(session: XlAccountSession, setAsActive: Boolean = true) {
        val list = getAccounts().toMutableList()
        val idx = list.indexOfFirst { it.number == session.number }
        if (idx >= 0) {
            list[idx] = session
        } else {
            list.add(session)
        }
        saveAccountsList(list)
        if (setAsActive) {
            prefs.edit().putString(KEY_ACTIVE_NUMBER, session.number).apply()
        }
    }

    @Synchronized
    fun removeAccount(number: String) {
        val list = getAccounts().filterNot { it.number == number }
        saveAccountsList(list)
        val currentActive = prefs.getString(KEY_ACTIVE_NUMBER, null)
        if (currentActive == number) {
            prefs.edit().putString(KEY_ACTIVE_NUMBER, list.firstOrNull()?.number).apply()
        }
    }

    private fun saveAccountsList(list: List<XlAccountSession>) {
        val array = JSONArray()
        for (acc in list) {
            val obj = JSONObject().apply {
                put("number", acc.number)
                put("subscriberId", acc.subscriberId)
                put("subscriptionType", acc.subscriptionType)
                put("refreshToken", acc.refreshToken)
                put("accessToken", acc.accessToken)
                put("idToken", acc.idToken)
                if (acc.cachedBalance != null) {
                    put("cachedBalance", acc.cachedBalance)
                } else {
                    put("cachedBalance", JSONObject.NULL)
                }
                if (acc.cachedExpiredAt != null) {
                    put("cachedExpiredAt", acc.cachedExpiredAt)
                } else {
                    put("cachedExpiredAt", JSONObject.NULL)
                }
                put("cachedPackages", serializePackages(acc.cachedPackages))
            }
            array.put(obj)
        }
        prefs.edit().putString(KEY_ACCOUNTS, array.toString()).apply()
    }

    private fun serializePackages(packages: List<XlQuotaPackage>): JSONArray {
        val arr = JSONArray()
        for (pkg in packages) {
            val benefitsArr = JSONArray()
            for (b in pkg.benefits) {
                benefitsArr.put(
                    JSONObject().apply {
                        put("name", b.name)
                        put("dataType", b.dataType)
                        put("remaining", b.remaining)
                        put("total", b.total)
                    }
                )
            }
            arr.put(
                JSONObject().apply {
                    put("name", pkg.name)
                    put("groupName", pkg.groupName)
                    put("quotaCode", pkg.quotaCode)
                    put("benefits", benefitsArr)
                }
            )
        }
        return arr
    }

    private fun parsePackages(array: JSONArray?): List<XlQuotaPackage> {
        if (array == null) return emptyList()
        val list = mutableListOf<XlQuotaPackage>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val benefitsArr = obj.optJSONArray("benefits")
            val benefits = mutableListOf<XlQuotaBenefit>()
            if (benefitsArr != null) {
                for (j in 0 until benefitsArr.length()) {
                    val bObj = benefitsArr.optJSONObject(j) ?: continue
                    benefits.add(
                        XlQuotaBenefit(
                            name = bObj.optString("name", ""),
                            dataType = bObj.optString("dataType", "DATA"),
                            remaining = bObj.optLong("remaining", 0L),
                            total = bObj.optLong("total", 0L),
                        )
                    )
                }
            }
            list.add(
                XlQuotaPackage(
                    name = obj.optString("name", ""),
                    groupName = obj.optString("groupName", ""),
                    quotaCode = obj.optString("quotaCode", ""),
                    benefits = benefits,
                )
            )
        }
        return list
    }

    companion object {
        private const val PREFS_NAME = "myxl_accounts"
        private const val KEY_ACCOUNTS = "accounts_json"
        private const val KEY_ACTIVE_NUMBER = "active_number"
        private const val KEY_AX_FP = "ax_fingerprint"
        private const val KEY_AX_DEVICE_ID = "ax_device_id"
    }
}
