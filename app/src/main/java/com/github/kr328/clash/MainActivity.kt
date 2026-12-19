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
import com.github.kr328.clash.design.MainDesign
import com.github.kr328.clash.design.dialog.requestModelTextInput
import com.github.kr328.clash.design.model.XlDashboardState
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.myxl.MyXlAccountStore
import com.github.kr328.clash.myxl.MyXlClient
import com.github.kr328.clash.myxl.MyXlCrypto
import com.github.kr328.clash.update.AppUpdateUi
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import java.util.concurrent.TimeUnit
import com.github.kr328.clash.design.R as DesignR

class MainActivity : BaseActivity<MainDesign>() {
    private val xlStore by lazy { MyXlAccountStore(this) }
    private val xlClient by lazy { MyXlClient(xlStore) }
    private var xlRefreshJob: Job? = null
    private var xlLoginJob: Job? = null

    override suspend fun main() {
        val design = MainDesign(this)

        setContentDesign(design)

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
                        Event.ActivityStart,
                        Event.ServiceRecreated,
                        Event.ClashStop, Event.ClashStart,
                        Event.ProfileLoaded, Event.ProfileChanged -> design.fetch()
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        MainDesign.Request.ToggleStatus -> {
                            if (clashRunning)
                                stopClashService()
                            else
                                design.startClash()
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
            setProfileName(queryActive()?.name)
        }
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
