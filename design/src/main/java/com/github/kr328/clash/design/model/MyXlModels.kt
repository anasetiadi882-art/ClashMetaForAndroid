package com.github.kr328.clash.design.model

data class XlAccountSummary(
    val number: String,
    val subscriptionType: String,
    val balance: Long?,
    val expiredAtEpochSec: Long?,
)

data class XlQuotaBenefit(
    val name: String,
    val dataType: String,
    val remaining: Long,
    val total: Long,
)

data class XlQuotaPackage(
    val name: String,
    val groupName: String,
    val quotaCode: String,
    val benefits: List<XlQuotaBenefit>,
)

data class XlDashboardState(
    val accounts: List<XlAccountSummary> = emptyList(),
    val activeAccount: XlAccountSummary? = null,
    val packages: List<XlQuotaPackage> = emptyList(),
    val loading: Boolean = false,
    val errorMessage: String? = null,
)
