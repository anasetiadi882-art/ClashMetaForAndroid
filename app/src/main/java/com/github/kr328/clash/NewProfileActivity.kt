package com.github.kr328.clash

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.setUUID
import com.github.kr328.clash.design.NewProfileDesign
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.dialog.requestModelTextInput
import com.github.kr328.clash.design.model.ProfileProvider
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.service.model.Profile
import com.github.kr328.clash.util.ProxyProfileImporter
import com.github.kr328.clash.util.ProxyUriConverter
import com.github.kr328.clash.util.QrImageDecoder
import com.github.kr328.clash.util.SshProfileUi
import com.github.kr328.clash.util.withProfile
import io.github.g00fy2.quickie.QRResult
import io.github.g00fy2.quickie.QRResult.QRError
import io.github.g00fy2.quickie.QRResult.QRMissingPermission
import io.github.g00fy2.quickie.QRResult.QRSuccess
import io.github.g00fy2.quickie.QRResult.QRUserCanceled
import io.github.g00fy2.quickie.ScanQRCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.util.*

class NewProfileActivity : BaseActivity<NewProfileDesign>() {
    private val self: NewProfileActivity
        get() = this

    private val scanLauncher = registerForActivityResult(ScanQRCode(), ::scanResultHandler)
    private val qrImageLauncher = registerForActivityResult(ActivityResultContracts.GetContent(), ::qrImageResultHandler)

    override suspend fun main() {
        val design = NewProfileDesign(this)

        design.patchProviders(queryProfileProviders())

        setContentDesign(design)

        while (isActive) {
            select<Unit> {
                events.onReceive {

                }
                design.requests.onReceive {
                    when (it) {
                        is NewProfileDesign.Request.Create -> {
                            withProfile {
                                val name = getString(R.string.new_profile)

                                val uuid: UUID? = when (val p = it.provider) {
                                    is ProfileProvider.File ->
                                        create(Profile.Type.File, name)

                                    is ProfileProvider.Url ->
                                        create(Profile.Type.Url, name)

                                    is ProfileProvider.QR,
                                    is ProfileProvider.QRImage,
                                    is ProfileProvider.UriLink,
                                    is ProfileProvider.SshTunnel -> {
                                        null
                                    }

                                    is ProfileProvider.External -> {
                                        val data = p.get()

                                        if (data != null) {
                                            val (uri, initialName) = data

                                            create(
                                                Profile.Type.External,
                                                initialName ?: name,
                                                uri.toString()
                                            )
                                        } else {
                                            null
                                        }
                                    }
                                }

                                if (uuid != null)
                                    launchProperties(uuid)
                            }
                        }

                        is NewProfileDesign.Request.OpenDetail -> {
                            launchAppDetailed(it.provider)
                        }

                        is NewProfileDesign.Request.LaunchScanner -> {
                            scanLauncher.launch(null)
                        }

                        is NewProfileDesign.Request.LaunchQrImagePicker -> {
                            qrImageLauncher.launch("image/*")
                        }

                        is NewProfileDesign.Request.LaunchUriInput -> {
                            val input = requestModelTextInput(
                                initial = "",
                                title = getString(R.string.uri_link),
                                hint = getString(R.string.paste_proxy_uri_hint),
                                error = getString(R.string.unsupported_proxy_uri),
                                validator = {
                                    it.isBlank() ||
                                        ProxyUriConverter.isProxyUri(it) ||
                                        it.trim().startsWith("https://", ignoreCase = true) ||
                                        it.trim().startsWith("http://", ignoreCase = true) ||
                                        it.trim().startsWith("clash://", ignoreCase = true) ||
                                        it.trim().startsWith("clashmeta://", ignoreCase = true)
                                },
                            )

                            if (input.isNotBlank()) {
                                createProfileFromText(input)
                            }
                        }

                        is NewProfileDesign.Request.LaunchSshCreator -> {
                            val config = SshProfileUi.requestSshProfileConfig(self)
                            if (config != null) {
                                try {
                                    ProxyProfileImporter.importProxyConfig(self, config)
                                    Toast.makeText(
                                        self,
                                        getString(R.string.format_profile_imported, config.name),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                    setResult(Activity.RESULT_OK)
                                    finish()
                                } catch (e: Exception) {
                                    design?.showExceptionToast(e)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun launchAppDetailed(provider: ProfileProvider.External) {
        val data = Uri.fromParts(
            "package",
            provider.intent.component?.packageName ?: return,
            null
        )

        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(data))
    }

    private suspend fun launchProperties(uuid: UUID) {
        val r = startActivityForResult(
            ActivityResultContracts.StartActivityForResult(),
            PropertiesActivity::class.intent.setUUID(uuid)
        )

        if (r.resultCode == Activity.RESULT_OK)
            finish()
    }

    private suspend fun ProfileProvider.External.get(): Pair<Uri, String?>? {
        val result = startActivityForResult(
            ActivityResultContracts.StartActivityForResult(),
            intent
        )

        if (result.resultCode != RESULT_OK)
            return null

        val uri = result.data?.data
        val name = result.data?.getStringExtra(Intents.EXTRA_NAME)

        if (uri != null) {
            return uri to name
        }

        return null
    }

    private suspend fun queryProfileProviders(): List<ProfileProvider> {
        return withContext(Dispatchers.IO) {
            val providers = packageManager.queryIntentActivities(
                Intent(Intents.ACTION_PROVIDE_URL),
                0
            ).map {
                val activity = it.activityInfo

                val name = activity.applicationInfo.loadLabel(packageManager)
                val summary = activity.loadLabel(packageManager)
                val icon = activity.loadIcon(packageManager)
                val intent = Intent(Intents.ACTION_PROVIDE_URL)
                    .setComponent(
                        ComponentName(
                            activity.packageName,
                            activity.name
                        )
                    )

                ProfileProvider.External(name.toString(), summary.toString(), icon, intent)
            }

            listOf(
                ProfileProvider.File(self),
                ProfileProvider.Url(self),
                ProfileProvider.QR(self),
                ProfileProvider.QRImage(self),
                ProfileProvider.UriLink(self),
                ProfileProvider.SshTunnel(self),
            ) + providers
        }
    }

    private fun scanResultHandler(result: QRResult) {
        lifecycleScope.launch {
            when (result) {
                is QRSuccess -> {
                    val content = result.content.rawValue
                        ?: result.content.rawBytes?.let { String(it) }.orEmpty()

                    createProfileFromText(content)
                }

                QRUserCanceled -> {}
                QRMissingPermission -> design?.showExceptionToast(getString(R.string.import_from_qr_no_permission))
                is QRError -> design?.showExceptionToast(getString(R.string.import_from_qr_exception))
            }
        }
    }

    private fun qrImageResultHandler(uri: Uri?) {
        if (uri == null) return

        lifecycleScope.launch {
            try {
                val decoded = QrImageDecoder.decodeFromUri(self, uri)
                if (decoded.isNullOrBlank()) {
                    design?.showExceptionToast(getString(R.string.qr_code_not_found))
                } else {
                    createProfileFromText(decoded)
                }
            } catch (e: Exception) {
                design?.showExceptionToast(e)
            }
        }
    }

    private suspend fun createProfileFromText(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            design?.showExceptionToast(getString(R.string.unsupported_proxy_uri))
            return
        }

        if (ProxyUriConverter.isProxyUri(trimmed)) {
            val converted = ProxyUriConverter.convertToClashConfig(trimmed, getString(R.string.new_profile))
            if (converted == null) {
                design?.showExceptionToast(getString(R.string.unsupported_proxy_uri))
                return
            }

            try {
                ProxyProfileImporter.importProxyConfig(self, converted)
                Toast.makeText(
                    self,
                    getString(R.string.format_profile_imported, converted.name),
                    Toast.LENGTH_LONG
                ).show()
                setResult(Activity.RESULT_OK)
                finish()
            } catch (e: Exception) {
                design?.showExceptionToast(e)
            }
            return
        }

        if (trimmed.startsWith("clash://", ignoreCase = true) ||
            trimmed.startsWith("clashmeta://", ignoreCase = true)
        ) {
            val parsed = Uri.parse(trimmed)
            val innerUrl = parsed.getQueryParameter("url")
            if (!innerUrl.isNullOrBlank()) {
                if (ProxyUriConverter.isProxyUri(innerUrl)) {
                    createProfileFromText(innerUrl)
                } else {
                    val explicitName = parsed.getQueryParameter("name")?.trim().takeUnless { it.isNullOrEmpty() }
                    withProfile {
                        launchProperties(
                            create(
                                type = Profile.Type.Url,
                                name = explicitName ?: getString(R.string.new_profile),
                                innerUrl,
                            )
                        )
                    }
                }
                return
            }
        }

        if (trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
            withProfile {
                launchProperties(
                    create(
                        type = Profile.Type.Url,
                        name = getString(R.string.new_profile),
                        trimmed,
                    )
                )
            }
            return
        }

        design?.showExceptionToast(getString(R.string.unsupported_proxy_uri))
    }

}
