package com.github.kr328.clash

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.lifecycleScope
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.design.MainDesign
import com.github.kr328.clash.design.dialog.requestModelTextInput
import com.github.kr328.clash.design.model.SshFormState
import com.github.kr328.clash.design.model.XlDashboardState
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.myxl.MyXlAccountStore
import com.github.kr328.clash.myxl.MyXlClient
import com.github.kr328.clash.myxl.MyXlCrypto
import com.github.kr328.clash.service.clash.ssh.SshTunnelLog
import com.github.kr328.clash.service.clash.ssh.SshTunnelRelay
import com.github.kr328.clash.update.AppUpdateUi
import com.github.kr328.clash.util.ProxyProfileImporter
import com.github.kr328.clash.util.SshProfileConverter
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.TimeUnit
import com.github.kr328.clash.design.R as DesignR

class MainActivity : BaseActivity<MainDesign>() {
    private val xlStore by lazy { MyXlAccountStore(this) }
    private val xlClient by lazy { MyXlClient(xlStore) }
    private val modePrefs by lazy { getSharedPreferences(MODE_PREFS_NAME, MODE_PRIVATE) }
    private var xlRefreshJob: Job? = null
    private var xlLoginJob: Job? = null
    private var sshProbeJob: Job? = null

    override suspend fun main() {
        val design = MainDesign(this)

        setContentDesign(design)

        design.setSshMode(isSshMode())
        design.setSshForm(loadSshForm())
        refreshSshLogs(design)
        design.fetch()
        design.setXlState(buildXlState(loading = false, error = null))
        if (xlStore.getActiveAccount() != null) {
            launchXlRefresh(design, showToastOnError = false)
        }
        lifecycleScope.launch {
            AppUpdateUi.checkAndPromptUpdate(this@MainActivity, manual = false)
        }

        val ticker = ticker(TimeUnit.SECONDS.toMillis(1))

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart -> {
                            design.fetch()
                            refreshSshLogs(design)
                        }
                        Event.ServiceRecreated,
                        Event.ProfileChanged -> design.fetch()
                        Event.ProfileLoaded,
                        Event.ClashStart -> {
                            design.fetch()
                            if (clashRunning && isSshMode()) {
                                refreshSshLogs(design)
                                launchSshConnectionProbe(design)
                            }
                        }
                        Event.ClashStop -> {
                            sshProbeJob?.cancel()
                            design.fetch()
                            refreshSshLogs(design)
                        }
                        Event.SshLogUpdated -> {
                            refreshSshLogs(design)
                        }
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        MainDesign.Request.ToggleStatus -> {
                            if (clashRunning) {
                                stopClashService()
                            } else if (isSshMode()) {
                                val applied = applyAndActivateSshForm(
                                    design = design,
                                    form = design.getSshForm(),
                                    showSuccessToast = false,
                                )
                                if (applied) {
                                    design.startClash()
                                }
                            } else {
                                design.startClash()
                            }
                        }
                        MainDesign.Request.OpenProxy ->
                            startActivity(ProxyActivity::class.intent)
                        MainDesign.Request.OpenProfiles ->
                            startActivity(ProfilesActivity::class.intent)
                        MainDesign.Request.OpenProviders ->
                            startActivity(ProvidersActivity::class.intent)
                        MainDesign.Request.OpenSettings ->
                            startActivity(SettingsActivity::class.intent)
                        MainDesign.Request.RefreshXlQuota -> {
                            if (xlStore.getActiveAccount() == null) {
                                launchXlLogin(design)
                            } else {
                                launchXlRefresh(design, showToastOnError = true)
                            }
                        }
                        MainDesign.Request.RequestXlLogin ->
                            launchXlLogin(design)
                        is MainDesign.Request.SwitchXlAccount -> {
                            xlStore.setActiveNumber(it.number)
                            design.setXlState(buildXlState(loading = false, error = null))
                            launchXlRefresh(design, showToastOnError = true)
                        }
                        is MainDesign.Request.RemoveXlAccount -> {
                            xlRefreshJob?.cancel()
                            xlStore.removeAccount(it.number)
                            design.showToast(
                                getString(DesignR.string.xl_account_removed, it.number),
                                ToastDuration.Short,
                            )
                            design.setXlState(buildXlState(loading = false, error = null))
                            if (xlStore.getActiveAccount() != null) {
                                launchXlRefresh(design, showToastOnError = false)
                            }
                        }
                        is MainDesign.Request.SwitchMainMode -> {
                            switchMainMode(design, it.sshMode)
                        }
                        is MainDesign.Request.ApplySshConfig -> {
                            applyAndActivateSshForm(design, it.form, showSuccessToast = true)
                        }
                        MainDesign.Request.ClearSshLog -> {
                            withContext(Dispatchers.IO) {
                                SshTunnelLog.clear(this@MainActivity, notify = false)
                            }
                            design.setSshLogs(emptyList())
                        }
                    }
                }
                if (clashRunning) {
                    ticker.onReceive {
                        design.fetchTraffic()
                    }
                }
            }
        }
    }

    private suspend fun MainDesign.fetch() {
        setClashRunning(clashRunning)

        val state = withClash {
            queryTunnelState()
        }
        val providers = withClash {
            queryProviders()
        }

        setMode(state.mode)
        setHasProviders(providers.isNotEmpty())

        withProfile {
            val active = queryActive()
            setProfileName(active?.name)
            if (!isSshMode() && active != null && active.uuid != getManagedSshProfileUuid()) {
                setLastNormalProfileUuid(active.uuid)
            }
        }
    }

    private suspend fun refreshSshLogs(design: MainDesign) {
        val lines = withContext(Dispatchers.IO) {
            SshTunnelLog.readAll(this@MainActivity)
        }
        design.setSshLogs(lines)
    }

    private fun launchSshConnectionProbe(design: MainDesign) {
        sshProbeJob?.cancel()
        sshProbeJob = lifecycleScope.launch {
            delay(250)
            if (!clashRunning || !isSshMode()) return@launch
            try {
                withClash {
                    healthCheck("PROXY")
                }
                if (!clashRunning || !isSshMode()) return@launch
                val group = withClash {
                    queryProxyGroup("PROXY", ProxySort.Default)
                }
                val sshProxy = group.proxies.firstOrNull {
                    !it.isGroup && it.name != "DIRECT" && it.name != "REJECT"
                }
                val pingDelay = sshProxy?.delay ?: 0
                if (pingDelay in 1..Short.MAX_VALUE.toInt()) {
                    SshTunnelLog.append(this@MainActivity, "Auth complete")
                    SshTunnelLog.append(this@MainActivity, "Connected")
                    SshTunnelLog.append(this@MainActivity, "HTTP Ping 200 OK (${pingDelay}ms)")
                } else {
                    SshTunnelLog.append(
                        this@MainActivity,
                        "Auth / koneksi ke server SSH gagal (timeout atau ditolak)",
                    )
                }
            } catch (e: Exception) {
                if (clashRunning && isSshMode()) {
                    SshTunnelLog.append(
                        this@MainActivity,
                        "Koneksi SSH gagal: ${e.message ?: e.javaClass.simpleName}",
                    )
                }
            } finally {
                refreshSshLogs(design)
            }
        }
    }

    private fun isSshMode(): Boolean {
        return modePrefs.getBoolean(KEY_IS_SSH_MODE, false)
    }

    private fun setSshMode(enabled: Boolean) {
        modePrefs.edit().putBoolean(KEY_IS_SSH_MODE, enabled).apply()
    }

    private fun parseUuidOrNull(raw: String?): UUID? {
        return raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { UUID.fromString(it) }.getOrNull()
        }
    }

    private fun getLastNormalProfileUuid(): UUID? {
        return parseUuidOrNull(modePrefs.getString(KEY_LAST_NORMAL_UUID, null))
    }

    private fun setLastNormalProfileUuid(uuid: UUID) {
        modePrefs.edit().putString(KEY_LAST_NORMAL_UUID, uuid.toString()).apply()
    }

    private fun getManagedSshProfileUuid(): UUID? {
        return parseUuidOrNull(modePrefs.getString(KEY_MANAGED_SSH_UUID, null))
    }

    private fun setManagedSshProfileUuid(uuid: UUID) {
        modePrefs.edit().putString(KEY_MANAGED_SSH_UUID, uuid.toString()).apply()
    }

    private fun loadSshForm(): SshFormState {
        return SshFormState(
            target = modePrefs.getString(KEY_SSH_TARGET, "").orEmpty(),
            proxy = modePrefs.getString(KEY_SSH_PROXY, "").orEmpty(),
            sni = modePrefs.getString(KEY_SSH_SNI, "").orEmpty(),
            payload = modePrefs.getString(KEY_SSH_PAYLOAD, "").orEmpty(),
            modeIndex = modePrefs.getInt(KEY_SSH_MODE_INDEX, 0).coerceIn(0, 3),
            enhanced = modePrefs.getBoolean(KEY_SSH_ENHANCED, true),
        )
    }

    private fun saveSshForm(form: SshFormState) {
        modePrefs.edit()
            .putString(KEY_SSH_TARGET, form.target)
            .putString(KEY_SSH_PROXY, form.proxy)
            .putString(KEY_SSH_SNI, form.sni)
            .putString(KEY_SSH_PAYLOAD, form.payload)
            .putInt(KEY_SSH_MODE_INDEX, form.modeIndex.coerceIn(0, 3))
            .putBoolean(KEY_SSH_ENHANCED, form.enhanced)
            .apply()
    }

    private suspend fun switchMainMode(design: MainDesign, targetSshMode: Boolean) {
        if (targetSshMode == isSshMode()) {
            design.setSshMode(targetSshMode)
            return
        }

        if (clashRunning) {
            stopClashService()
        }

        val managedSshUuid = getManagedSshProfileUuid()
        withProfile {
            val currentActive = queryActive()
            if (targetSshMode) {
                if (currentActive != null && currentActive.uuid != managedSshUuid) {
                    setLastNormalProfileUuid(currentActive.uuid)
                }
                if (managedSshUuid != null) {
                    val sshProfile = queryByUUID(managedSshUuid)
                    if (sshProfile != null) {
                        setActive(sshProfile)
                    }
                }
            } else {
                val lastNormalUuid = getLastNormalProfileUuid()
                val restored = lastNormalUuid?.let { queryByUUID(it) }
                    ?: queryAll().firstOrNull { it.uuid != managedSshUuid && it.imported }
                if (restored != null) {
                    setActive(restored)
                }
            }
        }

        setSshMode(targetSshMode)
        design.setSshMode(targetSshMode)
        design.fetch()
    }

    private suspend fun applyAndActivateSshForm(
        design: MainDesign,
        form: SshFormState,
        showSuccessToast: Boolean,
    ): Boolean {
        saveSshForm(form)
        design.showSshFormError(null, null)

        val parsedTarget = SshProfileConverter.parseDarkTunnelTarget(form.target)
        if (parsedTarget == null) {
            design.showSshFormError(getString(DesignR.string.ssh_invalid_target), null)
            return false
        }

        val mode = when (form.modeIndex) {
            1 -> SshTunnelRelay.MODE_DIRECT
            2 -> SshTunnelRelay.MODE_SSL_SNI
            3 -> SshTunnelRelay.MODE_SSL_PAYLOAD
            else -> SshTunnelRelay.MODE_PROXY_PAYLOAD
        }

        val proxyRaw = if (mode == SshTunnelRelay.MODE_DIRECT) "" else form.proxy.trim()
        val parsedProxy = if (proxyRaw.isNotEmpty()) {
            val parsed = SshProfileConverter.parseHostPort(proxyRaw, 80)
            if (parsed == null) {
                design.showSshFormError(null, getString(DesignR.string.ssh_invalid_proxy))
                return false
            }
            parsed
        } else {
            null
        }

        val sni = if (mode == SshTunnelRelay.MODE_SSL_SNI || mode == SshTunnelRelay.MODE_SSL_PAYLOAD) {
            form.sni
        } else {
            ""
        }
        val payload = if (mode == SshTunnelRelay.MODE_SSL_SNI) "" else form.payload

        val converted = SshProfileConverter.buildConfig(
            profileName = MANAGED_SSH_PROFILE_NAME,
            target = parsedTarget,
            proxy = parsedProxy,
            mode = mode,
            enhanced = form.enhanced,
            sni = sni,
            payload = payload,
        )

        return try {
            val oldSshUuid = getManagedSshProfileUuid()
            val newUuid = ProxyProfileImporter.importProxyConfig(
                context = this,
                converted = converted,
                nameOverride = MANAGED_SSH_PROFILE_NAME,
            )

            withProfile {
                val newProfile = queryByUUID(newUuid)
                if (newProfile != null) {
                    setActive(newProfile)
                }
                if (oldSshUuid != null && oldSshUuid != newUuid) {
                    runCatching { delete(oldSshUuid) }
                }
            }

            setManagedSshProfileUuid(newUuid)
            design.setSshForm(form)
            design.fetch()

            if (showSuccessToast) {
                design.showToast(DesignR.string.ssh_saved_toast, ToastDuration.Short)
            }
            true
        } catch (e: Exception) {
            design.showToast(
                e.message ?: getString(DesignR.string.unable_to_start_vpn),
                ToastDuration.Long,
            )
            false
        }
    }

    companion object {
        private const val MODE_PREFS_NAME = "rzk_main_mode"
        private const val KEY_IS_SSH_MODE = "is_ssh_mode"
        private const val KEY_LAST_NORMAL_UUID = "last_normal_profile_uuid"
        private const val KEY_MANAGED_SSH_UUID = "managed_ssh_profile_uuid"
        private const val KEY_SSH_TARGET = "ssh_target"
        private const val KEY_SSH_PROXY = "ssh_proxy"
        private const val KEY_SSH_SNI = "ssh_sni"
        private const val KEY_SSH_PAYLOAD = "ssh_payload"
        private const val KEY_SSH_MODE_INDEX = "ssh_mode_index"
        private const val KEY_SSH_ENHANCED = "ssh_enhanced"
        private const val MANAGED_SSH_PROFILE_NAME = "SSH Dark Tunnel"
    }

    private suspend fun MainDesign.fetchTraffic() {
        withClash {
            setForwarded(queryTrafficTotal())
        }
    }

    private suspend fun MainDesign.startClash() {
        val active = withProfile { queryActive() }

        if (active == null || !active.imported) {
            showToast(DesignR.string.no_profile_selected, ToastDuration.Long) {
                setAction(DesignR.string.profiles) {
                    startActivity(ProfilesActivity::class.intent)
                }
            }

            return
        }

        val vpnRequest = startClashService()

        try {
            if (vpnRequest != null) {
                val result = startActivityForResult(
                    ActivityResultContracts.StartActivityForResult(),
                    vpnRequest
                )

                if (result.resultCode == RESULT_OK)
                    startClashService()
            }
        } catch (e: Exception) {
            design?.showToast(DesignR.string.unable_to_start_vpn, ToastDuration.Long)
        }
    }

    private fun buildXlState(loading: Boolean, error: String?): XlDashboardState {
        val accounts = xlStore.getAccounts()
        val active = xlStore.getActiveAccount()
        return XlDashboardState(
            accounts = accounts.map { it.toSummary() },
            activeAccount = active?.toSummary(),
            packages = active?.cachedPackages.orEmpty(),
            loading = loading,
            errorMessage = error,
        )
    }

    private fun launchXlRefresh(design: MainDesign, showToastOnError: Boolean) {
        xlRefreshJob?.cancel()
        xlRefreshJob = lifecycleScope.launch {
            val active = xlStore.getActiveAccount()
            if (active == null) {
                design.setXlState(buildXlState(loading = false, error = null))
                return@launch
            }

            design.setXlState(buildXlState(loading = true, error = null))
            try {
                xlClient.refreshDashboard(active)
                design.setXlState(buildXlState(loading = false, error = null))
            } catch (e: Exception) {
                val msg = e.message ?: "Gagal memuat kuota XL"
                design.setXlState(buildXlState(loading = false, error = msg))
                if (showToastOnError) {
                    design.showToast(msg, ToastDuration.Long)
                }
            }
        }
    }

    private fun launchXlLogin(design: MainDesign) {
        if (xlLoginJob?.isActive == true) return
        xlLoginJob = lifecycleScope.launch {
            val phoneInput = requestModelTextInput(
                initial = "",
                title = getString(DesignR.string.xl_login_phone_title),
                hint = getString(DesignR.string.xl_login_phone_hint),
                error = getString(DesignR.string.xl_login_phone_error),
                validator = { it.isBlank() || MyXlCrypto.normalizeMsisdn(it) != null },
            )
            val normalized = MyXlCrypto.normalizeMsisdn(phoneInput) ?: return@launch

            design.setXlState(buildXlState(loading = true, error = null))
            Toast.makeText(
                this@MainActivity,
                getString(DesignR.string.xl_sending_otp, normalized),
                Toast.LENGTH_SHORT,
            ).show()

            try {
                xlClient.requestOtp(normalized)
            } catch (e: Exception) {
                val msg = e.message ?: "Gagal mengirim OTP"
                design.setXlState(buildXlState(loading = false, error = null))
                design.showToast(msg, ToastDuration.Long)
                return@launch
            }

            design.setXlState(buildXlState(loading = false, error = null))

            val otpInput = requestModelTextInput(
                initial = "",
                title = getString(DesignR.string.xl_login_otp_title),
                hint = getString(DesignR.string.xl_login_otp_hint),
                error = getString(DesignR.string.xl_login_otp_error),
                validator = {
                    val trimmed = it.trim()
                    trimmed.isEmpty() || (trimmed.length == 6 && trimmed.all(Char::isDigit))
                },
            ).trim()

            if (otpInput.length != 6 || !otpInput.all(Char::isDigit)) {
                return@launch
            }

            design.setXlState(buildXlState(loading = true, error = null))
            Toast.makeText(
                this@MainActivity,
                getString(DesignR.string.xl_verifying_otp),
                Toast.LENGTH_SHORT,
            ).show()

            try {
                val session = xlClient.loginWithOtp(normalized, otpInput)
                Toast.makeText(
                    this@MainActivity,
                    getString(DesignR.string.xl_login_success, session.number),
                    Toast.LENGTH_SHORT,
                ).show()
                launchXlRefresh(design, showToastOnError = true)
            } catch (e: Exception) {
                val msg = e.message ?: "Login OTP gagal"
                design.setXlState(buildXlState(loading = false, error = null))
                design.showToast(msg, ToastDuration.Long)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val requestPermissionLauncher =
                registerForActivityResult(RequestPermission()
                ) { isGranted: Boolean ->
                }
            if (ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED) {
                requestPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        setupShortcuts()
    }

    private fun setupShortcuts() {
        // Skip dynamic shortcut setup when the app icon is hidden.
        if (uiStore.hideAppIcon) return

        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
            Intent.FLAG_ACTIVITY_NO_ANIMATION

        val toggle = ShortcutInfoCompat.Builder(this, "toggle_clash")
            .setShortLabel(getString(DesignR.string.shortcut_toggle_short))
            .setLongLabel(getString(DesignR.string.shortcut_toggle_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_all))
            .setIntent(
                Intent(Intents.ACTION_TOGGLE_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(0)
            .build()

        val start = ShortcutInfoCompat.Builder(this, "start_clash")
            .setShortLabel(getString(DesignR.string.shortcut_start_short))
            .setLongLabel(getString(DesignR.string.shortcut_start_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_on))
            .setIntent(
                Intent(Intents.ACTION_START_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(1)
            .build()

        val stop = ShortcutInfoCompat.Builder(this, "stop_clash")
            .setShortLabel(getString(DesignR.string.shortcut_stop_short))
            .setLongLabel(getString(DesignR.string.shortcut_stop_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_off))
            .setIntent(
                Intent(Intents.ACTION_STOP_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(2)
            .build()

        ShortcutManagerCompat.setDynamicShortcuts(this, listOf(toggle, start, stop))
    }
}
