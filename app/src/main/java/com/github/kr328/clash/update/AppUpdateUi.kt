package com.github.kr328.clash.update

import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.github.kr328.clash.design.R as DesignR
import com.github.kr328.clash.design.dialog.requestModelTextInput
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

object AppUpdateUi {
    suspend fun checkAndPromptUpdate(
        activity: AppCompatActivity,
        manual: Boolean,
    ) {
        val updater = AppUpdater(activity)
        if (!manual && !updater.shouldAutoCheck()) return

        if (manual && updater.isPlaceholderUrl()) {
            promptConfigureServer(activity, updater)
            return
        }

        val info = try {
            updater.checkForUpdate()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (manual) {
                Toast.makeText(
                    activity,
                    e.message ?: activity.getString(DesignR.string.update_check_failed),
                    Toast.LENGTH_LONG,
                ).show()
            }
            return
        }

        if (info == null) {
            if (manual) {
                Toast.makeText(
                    activity,
                    activity.getString(DesignR.string.update_already_latest, updater.getCurrentVersionName()),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            return
        }

        showUpdateAvailableDialog(activity, updater, info)
    }

    private suspend fun promptConfigureServer(
        activity: AppCompatActivity,
        updater: AppUpdater,
    ) {
        val entered = activity.requestModelTextInput(
            initial = updater.getManifestUrl(),
            title = activity.getString(DesignR.string.update_server_title),
            hint = activity.getString(DesignR.string.update_server_hint),
            error = activity.getString(DesignR.string.update_server_error),
            validator = {
                val t = it.trim()
                t.isEmpty() || (t.startsWith("https://", ignoreCase = true) && !t.contains("yourdomain.com", ignoreCase = true))
            },
        ).trim()

        if (entered.startsWith("https://", ignoreCase = true) && !entered.contains("yourdomain.com", ignoreCase = true)) {
            updater.setCustomManifestUrl(entered)
            checkAndPromptUpdate(activity, manual = true)
        }
    }

    private fun showUpdateAvailableDialog(
        activity: AppCompatActivity,
        updater: AppUpdater,
        info: AppUpdateInfo,
    ) {
        val message = buildString {
            append(activity.getString(DesignR.string.update_version_summary, info.versionName, info.versionCode))
            if (info.changelog.isNotBlank()) {
                append("\n\n")
                append(info.changelog)
            }
        }

        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(DesignR.string.update_available_title, info.versionName))
            .setMessage(message)
            .setCancelable(!info.forceUpdate)
            .setPositiveButton(DesignR.string.update_now) { _, _ ->
                startDownloadAndInstall(activity, updater, info)
            }

        if (!info.forceUpdate) {
            builder.setNegativeButton(DesignR.string.update_later, null)
        }

        builder.show()
    }

    private fun startDownloadAndInstall(
        activity: AppCompatActivity,
        updater: AppUpdater,
        info: AppUpdateInfo,
    ) {
        val density = activity.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad / 2)
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = false
        }
        val statusText = TextView(activity).apply {
            text = activity.getString(DesignR.string.update_downloading, 0)
            gravity = Gravity.END
            setPadding(0, (8 * density).toInt(), 0, 0)
        }
        container.addView(progressBar)
        container.addView(statusText)

        var downloadJob: kotlinx.coroutines.Job? = null
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(DesignR.string.update_downloading_title)
            .setView(container)
            .setCancelable(false)
            .apply {
                if (!info.forceUpdate) {
                    setNegativeButton(DesignR.string.cancel) { _, _ ->
                        downloadJob?.cancel()
                    }
                }
            }
            .show()

        downloadJob = activity.lifecycleScope.launch {
            try {
                val apkFile = updater.downloadAndVerifyApk(info) { pct ->
                    activity.runOnUiThread {
                        if (pct < 0) {
                            progressBar.isIndeterminate = true
                            statusText.text = activity.getString(DesignR.string.loading)
                        } else {
                            progressBar.isIndeterminate = false
                            progressBar.progress = pct
                            statusText.text = activity.getString(DesignR.string.update_downloading, pct)
                        }
                    }
                }
                withContext(Dispatchers.Main) {
                    dialog.dismiss()
                    installApkOrRequestPermission(activity, updater, apkFile)
                }
            } catch (_: CancellationException) {
                withContext(Dispatchers.Main) {
                    dialog.dismiss()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    dialog.dismiss()
                    Toast.makeText(
                        activity,
                        e.message ?: activity.getString(DesignR.string.update_download_failed),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    private fun installApkOrRequestPermission(
        activity: AppCompatActivity,
        updater: AppUpdater,
        apkFile: File,
    ) {
        if (!updater.canRequestPackageInstalls()) {
            MaterialAlertDialogBuilder(activity)
                .setTitle(DesignR.string.update_permission_title)
                .setMessage(DesignR.string.update_permission_message)
                .setPositiveButton(DesignR.string.ok) { _, _ ->
                    activity.startActivity(updater.buildInstallPermissionIntent())
                }
                .setNegativeButton(DesignR.string.cancel, null)
                .show()
            return
        }

        activity.startActivity(updater.buildInstallApkIntent(apkFile))
    }
}
