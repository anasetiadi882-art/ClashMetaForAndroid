package com.github.kr328.clash

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.setUUID
import com.github.kr328.clash.remote.StatusClient
import com.github.kr328.clash.service.model.Profile
import com.github.kr328.clash.util.ProxyProfileImporter
import com.github.kr328.clash.util.ProxyUriConverter
import com.github.kr328.clash.util.QrImageDecoder
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.*
import com.github.kr328.clash.design.R

class ExternalControlActivity : Activity(), CoroutineScope by MainScope() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)

        when(intent.action) {
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return finish()
                val scheme = uri.scheme?.lowercase(Locale.getDefault())

                if (scheme != null && scheme in setOf("vmess", "vless", "trojan", "ss", "hy2", "hysteria2", "ssh")) {
                    val raw = uri.toString()
                    importProxyUriAndFinish(raw)
                    return
                }

                val url = uri.getQueryParameter("url") ?: return finish()
                val explicitName = uri.getQueryParameter("name")

                if (ProxyUriConverter.isProxyUri(url)) {
                    importProxyUriAndFinish(url, explicitName)
                    return
                }

                launchUrlProfileAndFinish(uri, url, explicitName)
                return
            }

            Intent.ACTION_SEND -> {
                val type = intent.type.orEmpty()
                if (type.startsWith("image/")) {
                    @Suppress("DEPRECATION")
                    val imageUri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                    if (imageUri == null) {
                        Toast.makeText(this, R.string.qr_code_not_found, Toast.LENGTH_LONG).show()
                        return finish()
                    }
                    importQrImageAndFinish(imageUri)
                    return
                }

                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
                if (sharedText.isEmpty()) {
                    Toast.makeText(this, R.string.unsupported_proxy_uri, Toast.LENGTH_LONG).show()
                    return finish()
                }
                handleImportedTextAndFinish(sharedText)
                return
            }

            Intents.ACTION_TOGGLE_CLASH -> {
                if (isClashRunning()) {
                    stopClash()
                } else {
                    startClash()
                }
            }
            
            Intents.ACTION_START_CLASH -> {
                if (isClashRunning()) {
                    Toast.makeText(this, R.string.external_control_started, Toast.LENGTH_LONG).show()
                } else {
                    startClash()
                }
            }
            
            Intents.ACTION_STOP_CLASH -> {
                stopClash()
            }
        }
        return finish()
    }

    private fun launchUrlProfileAndFinish(uri: Uri?, url: String, explicitName: String?) {
        launch {
            val uuid = withProfile {
                val type = when (uri?.getQueryParameter("type")?.lowercase(Locale.getDefault())) {
                    "url" -> Profile.Type.Url
                    "file" -> Profile.Type.File
                    else -> Profile.Type.Url
                }
                val name = explicitName ?: getString(R.string.new_profile)

                val parsedInterval = uri?.getQueryParameter("update-interval")?.toLongOrNull() ?: 0L
                val updateInterval = if (parsedInterval > 0) parsedInterval.coerceAtLeast(15L) else 0L
                val intervalMs = java.util.concurrent.TimeUnit.MINUTES.toMillis(updateInterval)

                create(type, name).also {
                    patch(it, name, url, intervalMs, null)
                }
            }
            startActivity(PropertiesActivity::class.intent.setUUID(uuid))
            finish()
        }
    }

    private fun importQrImageAndFinish(imageUri: Uri) {
        launch {
            try {
                val decoded = QrImageDecoder.decodeFromUri(this@ExternalControlActivity, imageUri)
                if (decoded.isNullOrBlank()) {
                    Toast.makeText(this@ExternalControlActivity, R.string.qr_code_not_found, Toast.LENGTH_LONG).show()
                    finish()
                } else {
                    handleImportedTextAndFinish(decoded.trim())
                }
            } catch (e: Exception) {
                Toast.makeText(
                    this@ExternalControlActivity,
                    e.message ?: getString(R.string.qr_code_not_found),
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
        }
    }

    private fun handleImportedTextAndFinish(raw: String, nameOverride: String? = null) {
        if (ProxyUriConverter.isProxyUri(raw)) {
            importProxyUriAndFinish(raw, nameOverride)
            return
        }

        val lower = raw.lowercase(Locale.ROOT)
        if (lower.startsWith("clash://") || lower.startsWith("clashmeta://")) {
            val parsed = Uri.parse(raw)
            val innerUrl = parsed.getQueryParameter("url")
            val explicitName = parsed.getQueryParameter("name") ?: nameOverride
            if (!innerUrl.isNullOrBlank()) {
                if (ProxyUriConverter.isProxyUri(innerUrl)) {
                    importProxyUriAndFinish(innerUrl, explicitName)
                } else {
                    launchUrlProfileAndFinish(parsed, innerUrl, explicitName)
                }
                return
            }
        }

        if (lower.startsWith("https://") || lower.startsWith("http://")) {
            launchUrlProfileAndFinish(null, raw, nameOverride)
            return
        }

        Toast.makeText(this, R.string.unsupported_proxy_uri, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun importProxyUriAndFinish(raw: String, nameOverride: String? = null) {
        launch {
            val converted = withContext(Dispatchers.Default) {
                ProxyUriConverter.convertToClashConfig(raw, getString(R.string.new_profile))
            }
            if (converted == null) {
                Toast.makeText(this@ExternalControlActivity, R.string.unsupported_proxy_uri, Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }

            try {
                ProxyProfileImporter.importProxyConfig(this@ExternalControlActivity, converted, nameOverride)
                val finalName = nameOverride?.trim().takeUnless { it.isNullOrEmpty() } ?: converted.name
                Toast.makeText(
                    this@ExternalControlActivity,
                    getString(R.string.format_profile_imported, finalName),
                    Toast.LENGTH_LONG
                ).show()
                startActivity(ProfilesActivity::class.intent)
            } catch (e: Exception) {
                Toast.makeText(
                    this@ExternalControlActivity,
                    e.message ?: getString(R.string.unsupported_proxy_uri),
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                finish()
            }
        }
    }

    private fun isClashRunning(): Boolean {
        return StatusClient(this).currentProfile() != null
    }

    private fun startClash() {
//        if (currentProfile == null) {
//            Toast.makeText(this, R.string.no_profile_selected, Toast.LENGTH_LONG).show()
//            return
//        }
        val vpnRequest = startClashService()
        if (vpnRequest != null) {
            Toast.makeText(this, R.string.unable_to_start_vpn, Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, R.string.external_control_started, Toast.LENGTH_LONG).show()
    }

    private fun stopClash() {
        stopClashService()
        Toast.makeText(this, R.string.external_control_stopped, Toast.LENGTH_LONG).show()
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
