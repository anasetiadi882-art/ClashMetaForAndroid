package com.github.kr328.clash.design

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import androidx.appcompat.widget.PopupMenu
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.core.util.trafficTotal
import com.github.kr328.clash.design.databinding.DesignMainBinding
import com.github.kr328.clash.design.databinding.ItemXlQuotaBenefitBinding
import com.github.kr328.clash.design.databinding.ItemXlQuotaPackageBinding
import com.github.kr328.clash.design.model.SshFormState
import com.github.kr328.clash.design.model.XlDashboardState
import com.github.kr328.clash.design.model.XlQuotaBenefit
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.resolveThemedColor
import com.github.kr328.clash.design.util.root
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainDesign(context: Context) : Design<MainDesign.Request>(context) {
    sealed class Request {
        object ToggleStatus : Request()
        object OpenProxy : Request()
        object OpenProfiles : Request()
        object OpenProviders : Request()
        object OpenSettings : Request()
        object RefreshXlQuota : Request()
        object RequestXlLogin : Request()
        data class SwitchXlAccount(val number: String) : Request()
        data class RemoveXlAccount(val number: String) : Request()
        data class SwitchMainMode(val sshMode: Boolean) : Request()
        data class ApplySshConfig(val form: SshFormState) : Request()
        object ClearSshLog : Request()
    }

    private val binding = DesignMainBinding
        .inflate(context.layoutInflater, context.root, false)

    private var currentXlState: XlDashboardState = XlDashboardState()
    private var sshModeEnabled: Boolean = false
    private var updatingModeToggle: Boolean = false

    override val root: View
        get() = binding.root

    suspend fun setProfileName(name: String?) {
        withContext(Dispatchers.Main) {
            binding.profileName = name
        }
    }

    suspend fun setClashRunning(running: Boolean) {
        withContext(Dispatchers.Main) {
            binding.clashRunning = running
        }
    }

    suspend fun setForwarded(value: Long) {
        withContext(Dispatchers.Main) {
            binding.forwarded = value.trafficTotal()
        }
    }

    suspend fun setMode(mode: TunnelState.Mode) {
        withContext(Dispatchers.Main) {
            binding.mode = when (mode) {
                TunnelState.Mode.Direct -> context.getString(R.string.direct_mode)
                TunnelState.Mode.Global -> context.getString(R.string.global_mode)
                TunnelState.Mode.Rule -> context.getString(R.string.rule_mode)
                else -> context.getString(R.string.rule_mode)
            }
        }
    }

    suspend fun setHasProviders(has: Boolean) {
        withContext(Dispatchers.Main) {
            binding.hasProviders = has
        }
    }

    suspend fun setSshMode(enabled: Boolean) {
        withContext(Dispatchers.Main) {
            sshModeEnabled = enabled
            binding.sshMode = enabled
            updatingModeToggle = true
            try {
                binding.mainModeToggle.check(
                    if (enabled) R.id.btn_mode_ssh else R.id.btn_mode_normal
                )
            } finally {
                updatingModeToggle = false
            }
        }
    }

    suspend fun setSshForm(form: SshFormState) {
        withContext(Dispatchers.Main) {
            val safeModeIndex = form.modeIndex.coerceIn(0, 3)
            binding.sshTargetInput.setText(form.target)
            binding.sshProxyInput.setText(form.proxy)
            binding.sshSniInput.setText(form.sni)
            binding.sshPayloadInput.setText(form.payload)
            binding.sshEnhancedSwitch.isChecked = form.enhanced
            binding.sshModeSpinner.setSelection(safeModeIndex)
            updateSshFieldVisibility(safeModeIndex)
            binding.sshTargetLayout.error = null
            binding.sshProxyLayout.error = null
        }
    }

    suspend fun getSshForm(): SshFormState {
        return withContext(Dispatchers.Main) {
            readCurrentSshForm()
        }
    }

    suspend fun showSshFormError(targetError: String?, proxyError: String?) {
        withContext(Dispatchers.Main) {
            binding.sshTargetLayout.error = targetError
            binding.sshProxyLayout.error = proxyError
        }
    }

    private fun readCurrentSshForm(): SshFormState {
        return SshFormState(
            target = binding.sshTargetInput.text?.toString().orEmpty(),
            proxy = binding.sshProxyInput.text?.toString().orEmpty(),
            sni = binding.sshSniInput.text?.toString().orEmpty(),
            payload = binding.sshPayloadInput.text?.toString().orEmpty(),
            modeIndex = binding.sshModeSpinner.selectedItemPosition.coerceIn(0, 3),
            enhanced = binding.sshEnhancedSwitch.isChecked,
        )
    }

    private fun updateSshFieldVisibility(position: Int) {
        // 0: Proxy -> Target, 1: Direct, 2: SSL/SNI, 3: SSL + Payload/WS
        binding.sshProxyLayout.visibility = if (position == 1) View.GONE else View.VISIBLE
        binding.sshSniLayout.visibility = if (position == 2 || position == 3) View.VISIBLE else View.GONE
        binding.sshPayloadLayout.visibility = if (position == 2) View.GONE else View.VISIBLE
        binding.sshEnhancedSwitch.visibility = if (position == 2) View.GONE else View.VISIBLE
    }

    suspend fun setSshLogs(lines: List<String>) {
        withContext(Dispatchers.Main) {
            if (lines.isEmpty()) {
                binding.sshLogText.text = context.getString(R.string.ssh_log_empty)
                return@withContext
            }

            val colorTimestamp = Color.parseColor("#8E8E93")
            val colorNormal = Color.parseColor("#E5E7EB")
            val colorConnected = Color.parseColor("#4ADE80")
            val colorError = Color.parseColor("#F87171")

            val ssb = SpannableStringBuilder()
            lines.forEachIndexed { idx, raw ->
                if (idx > 0) ssb.append('\n')
                val start = ssb.length
                ssb.append(raw)
                val end = ssb.length

                val bodyStart = if (raw.startsWith("[") && raw.indexOf(']') in 2..12) {
                    val bracketEnd = raw.indexOf(']') + 1
                    ssb.setSpan(
                        ForegroundColorSpan(colorTimestamp),
                        start,
                        start + bracketEnd,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                    (start + bracketEnd + 1).coerceAtMost(end)
                } else {
                    start
                }

                if (bodyStart < end) {
                    val bodyText = raw.substring((bodyStart - start).coerceAtLeast(0))
                    val lower = bodyText.lowercase(Locale.ROOT)
                    when {
                        bodyText.startsWith("Connected", ignoreCase = true) ||
                            bodyText.startsWith("Auth complete", ignoreCase = true) ||
                            bodyText.contains("101 Switching Protocols") -> {
                            ssb.setSpan(
                                ForegroundColorSpan(colorConnected),
                                bodyStart,
                                end,
                                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                            if (bodyText.startsWith("Connected", ignoreCase = true)) {
                                ssb.setSpan(
                                    StyleSpan(Typeface.BOLD),
                                    bodyStart,
                                    end,
                                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                                )
                            }
                        }
                        bodyText.startsWith("HTTP Ping", ignoreCase = true) -> {
                            ssb.setSpan(
                                ForegroundColorSpan(colorNormal),
                                bodyStart,
                                end,
                                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                            val parenStart = bodyText.lastIndexOf('(')
                            val parenEnd = bodyText.lastIndexOf(')')
                            if (parenStart >= 0 && parenEnd > parenStart) {
                                ssb.setSpan(
                                    ForegroundColorSpan(colorError),
                                    bodyStart + parenStart,
                                    bodyStart + parenEnd + 1,
                                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                                )
                            }
                        }
                        lower.contains("disconnected") ||
                            lower.contains("failed") ||
                            lower.contains("error") ||
                            lower.contains("gagal") -> {
                            ssb.setSpan(
                                ForegroundColorSpan(colorError),
                                bodyStart,
                                end,
                                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                            if (lower.startsWith("disconnected")) {
                                ssb.setSpan(
                                    StyleSpan(Typeface.BOLD),
                                    bodyStart,
                                    end,
                                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                                )
                            }
                        }
                        else -> {
                            ssb.setSpan(
                                ForegroundColorSpan(colorNormal),
                                bodyStart,
                                end,
                                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                        }
                    }
                }
            }

            binding.sshLogText.text = ssb
            binding.sshLogScroll.post {
                binding.sshLogScroll.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    suspend fun setXlState(state: XlDashboardState) {
        withContext(Dispatchers.Main) {
            currentXlState = state
            binding.xlLoading = state.loading

            val active = state.activeAccount
            if (active == null) {
                binding.xlAccountNumber.text = context.getString(R.string.xl_not_logged_in)
                binding.xlAccountType.visibility = View.GONE
                binding.xlTotalQuotaText.text = context.getString(R.string.xl_empty_value)
                binding.xlBalanceText.text = context.getString(R.string.xl_empty_value)
                binding.xlExpiredText.visibility = View.GONE
                binding.xlPackagesContainer.removeAllViews()
                binding.xlStatusCard.visibility = View.VISIBLE
                binding.xlStatusText.text = state.errorMessage
                    ?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.xl_tap_to_login)
                return@withContext
            }

            binding.xlAccountNumber.text = active.number
            binding.xlAccountType.text = active.subscriptionType
            binding.xlAccountType.visibility = if (active.subscriptionType.isNotBlank()) View.VISIBLE else View.GONE

            val totalDataRemaining = state.packages
                .flatMap { it.benefits }
                .filter { it.dataType.equals("DATA", ignoreCase = true) && it.remaining > 0L }
                .sumOf { it.remaining }

            binding.xlTotalQuotaText.text = if (state.packages.isEmpty() && active.balance == null) {
                context.getString(R.string.xl_empty_value)
            } else {
                formatQuotaBytes(totalDataRemaining)
            }

            binding.xlBalanceText.text = active.balance?.let { formatRupiah(it) }
                ?: context.getString(R.string.xl_empty_value)

            val expiredSec = active.expiredAtEpochSec
            if (expiredSec != null && expiredSec > 0L) {
                val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
                binding.xlExpiredText.text = context.getString(
                    R.string.xl_active_until,
                    dateFmt.format(Date(expiredSec * 1000L)),
                )
                binding.xlExpiredText.visibility = View.VISIBLE
            } else {
                binding.xlExpiredText.visibility = View.GONE
            }

            renderPackages(state)
        }
    }

    private fun renderPackages(state: XlDashboardState) {
        val container = binding.xlPackagesContainer
        container.removeAllViews()

        if (!state.errorMessage.isNullOrBlank()) {
            binding.xlStatusCard.visibility = View.VISIBLE
            binding.xlStatusText.text = state.errorMessage
        } else if (state.packages.isEmpty()) {
            binding.xlStatusCard.visibility = View.VISIBLE
            binding.xlStatusText.text = if (state.loading) {
                context.getString(R.string.loading)
            } else {
                context.getString(R.string.xl_no_active_packages)
            }
        } else {
            binding.xlStatusCard.visibility = View.GONE
        }

        val inflater = context.layoutInflater
        for (pkg in state.packages) {
            val cardBinding = ItemXlQuotaPackageBinding.inflate(inflater, container, false)
            cardBinding.packageName.text = pkg.name
            if (pkg.groupName.isNotBlank() && !pkg.groupName.equals(pkg.name, ignoreCase = true)) {
                cardBinding.packageGroup.text = pkg.groupName
                cardBinding.packageGroup.visibility = View.VISIBLE
            } else {
                cardBinding.packageGroup.visibility = View.GONE
            }

            for (benefit in pkg.benefits) {
                val benefitBinding = ItemXlQuotaBenefitBinding.inflate(inflater, cardBinding.benefitsContainer, false)
                benefitBinding.benefitName.text = benefit.name.ifBlank { benefit.dataType }
                benefitBinding.benefitQuota.text = formatBenefitQuota(benefit)
                val progress = if (benefit.total > 0L) {
                    ((benefit.remaining.toDouble() / benefit.total.toDouble()) * 1000.0)
                        .toInt()
                        .coerceIn(0, 1000)
                } else {
                    0
                }
                benefitBinding.benefitProgress.progress = progress
                cardBinding.benefitsContainer.addView(benefitBinding.root)
            }

            container.addView(cardBinding.root)
        }
    }

    init {
        binding.self = this

        binding.colorClashStarted = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
        binding.colorClashStopped = context.resolveThemedColor(R.attr.colorClashStopped)

        val sshModes = listOf(
            context.getString(R.string.ssh_mode_proxy_target),
            context.getString(R.string.ssh_mode_direct),
            context.getString(R.string.ssh_mode_ssl_sni),
            context.getString(R.string.ssh_mode_ssl_payload),
        )
        binding.sshModeSpinner.adapter = ArrayAdapter(
            context,
            android.R.layout.simple_spinner_dropdown_item,
            sshModes,
        )
        binding.sshModeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                updateSshFieldVisibility(position)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        updateSshFieldVisibility(0)

        binding.mainModeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || updatingModeToggle) return@addOnButtonCheckedListener
            val targetSsh = checkedId == R.id.btn_mode_ssh
            if (targetSsh != sshModeEnabled) {
                requests.trySend(Request.SwitchMainMode(targetSsh))
            }
        }

        configureSshLogScrollTouch()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun configureSshLogScrollTouch() {
        binding.sshLogScroll.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
    }

    fun toggleStatus() {
        requests.trySend(Request.ToggleStatus)
    }

    fun openProxy() {
        requests.trySend(Request.OpenProxy)
    }

    fun openProfiles() {
        requests.trySend(Request.OpenProfiles)
    }

    fun openProviders() {
        requests.trySend(Request.OpenProviders)
    }

    fun openSettings() {
        requests.trySend(Request.OpenSettings)
    }

    fun applySshConfig() {
        binding.sshTargetLayout.error = null
        binding.sshProxyLayout.error = null
        requests.trySend(Request.ApplySshConfig(readCurrentSshForm()))
    }

    fun clearSshLog() {
        requests.trySend(Request.ClearSshLog)
    }

    fun refreshXlQuota() {
        requests.trySend(Request.RefreshXlQuota)
    }

    fun clickXlStatusCard() {
        if (currentXlState.activeAccount == null) {
            requests.trySend(Request.RequestXlLogin)
        } else {
            requests.trySend(Request.RefreshXlQuota)
        }
    }

    fun openXlAccountMenu() {
        val accounts = currentXlState.accounts
        if (accounts.isEmpty()) {
            requests.trySend(Request.RequestXlLogin)
            return
        }

        val popup = PopupMenu(context, binding.xlAccountSelector)
        val menu = popup.menu
        val activeNumber = currentXlState.activeAccount?.number

        accounts.forEachIndexed { index, acc ->
            val prefix = if (acc.number == activeNumber) "✓ " else ""
            val label = "$prefix${acc.number} (${acc.subscriptionType})"
            menu.add(Menu.NONE, index, index, label)
        }

        val addOrder = accounts.size
        menu.add(Menu.NONE, MENU_ADD_ACCOUNT, addOrder, context.getString(R.string.xl_add_account))

        if (activeNumber != null) {
            menu.add(Menu.NONE, MENU_REMOVE_ACTIVE, addOrder + 1, context.getString(R.string.xl_remove_account))
        }

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_ADD_ACCOUNT -> {
                    requests.trySend(Request.RequestXlLogin)
                    true
                }
                MENU_REMOVE_ACTIVE -> {
                    if (activeNumber != null) {
                        requests.trySend(Request.RemoveXlAccount(activeNumber))
                    }
                    true
                }
                else -> {
                    val selected = accounts.getOrNull(item.itemId)
                    if (selected != null) {
                        requests.trySend(Request.SwitchXlAccount(selected.number))
                    }
                    true
                }
            }
        }
        popup.show()
    }

    private fun formatBenefitQuota(benefit: XlQuotaBenefit): String {
        return when (benefit.dataType.uppercase(Locale.ROOT)) {
            "DATA" -> "${formatQuotaBytes(benefit.remaining)} / ${formatQuotaBytes(benefit.total)}"
            "VOICE" -> String.format(
                Locale.US,
                "%.0f / %.0f mnt",
                benefit.remaining / 60.0,
                benefit.total / 60.0,
            )
            "TEXT" -> "${benefit.remaining} / ${benefit.total} SMS"
            else -> "${benefit.remaining} / ${benefit.total}"
        }
    }

    private fun formatQuotaBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", safe / 1_073_741_824.0)
            safe >= 1_048_576L -> String.format(Locale.US, "%.2f MB", safe / 1_048_576.0)
            safe >= 1_024L -> String.format(Locale.US, "%.2f KB", safe / 1_024.0)
            else -> "$safe B"
        }
    }

    private fun formatRupiah(amount: Long): String {
        val formatter = NumberFormat.getIntegerInstance(Locale("in", "ID"))
        return "Rp ${formatter.format(amount)}"
    }

    companion object {
        private const val MENU_ADD_ACCOUNT = 10_001
        private const val MENU_REMOVE_ACTIVE = 10_002
    }
}
