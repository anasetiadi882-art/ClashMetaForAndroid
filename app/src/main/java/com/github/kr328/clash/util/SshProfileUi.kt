package com.github.kr328.clash.util

import android.content.Context
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.github.kr328.clash.design.R as DesignR
import com.github.kr328.clash.service.clash.ssh.SshTunnelRelay
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

object SshProfileUi {
    private val modeKeys = listOf(
        SshTunnelRelay.MODE_PROXY_PAYLOAD,
        SshTunnelRelay.MODE_DIRECT,
        SshTunnelRelay.MODE_SSL_SNI,
        SshTunnelRelay.MODE_SSL_PAYLOAD,
    )

    suspend fun requestSshProfileConfig(context: Context): ConvertedProxyConfig? =
        suspendCancellableCoroutine { cont ->
            val density = context.resources.displayMetrics.density
            val pad = (20 * density).toInt()
            val gap = (10 * density).toInt()

            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad / 2, pad, pad / 2)
            }

            fun makeInput(hintRes: Int, singleLine: Boolean = true, minLines: Int = 1): Pair<TextInputLayout, TextInputEditText> {
                val edit = TextInputEditText(context).apply {
                    if (singleLine) {
                        isSingleLine = true
                    } else {
                        isSingleLine = false
                        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        this.minLines = minLines
                        maxLines = 6
                    }
                }
                val layout = TextInputLayout(context).apply {
                    boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                    hint = context.getString(hintRes)
                    isErrorEnabled = true
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = gap
                    }
                    addView(edit)
                }
                return layout to edit
            }

            val (nameLayout, nameEdit) = makeInput(DesignR.string.ssh_name_hint)
            val (targetLayout, targetEdit) = makeInput(DesignR.string.ssh_target_hint)

            val modeLabel = TextView(context).apply {
                text = context.getString(DesignR.string.ssh_mode_label)
                setPadding(0, gap, 0, (4 * density).toInt())
            }
            val modeLabels = listOf(
                context.getString(DesignR.string.ssh_mode_proxy_target),
                context.getString(DesignR.string.ssh_mode_direct),
                context.getString(DesignR.string.ssh_mode_ssl_sni),
                context.getString(DesignR.string.ssh_mode_ssl_payload),
            )
            val modeSpinner = Spinner(context).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, modeLabels)
                setSelection(0)
            }

            val enhancedSwitch = SwitchMaterial(context).apply {
                text = context.getString(DesignR.string.ssh_enhanced_label)
                isChecked = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = gap / 2
                }
            }

            val (proxyLayout, proxyEdit) = makeInput(DesignR.string.ssh_proxy_hint)
            val (sniLayout, sniEdit) = makeInput(DesignR.string.ssh_sni_hint)
            val (payloadLayout, payloadEdit) = makeInput(
                DesignR.string.ssh_payload_hint,
                singleLine = false,
                minLines = 3,
            )

            fun updateFieldVisibility(position: Int) {
                val mode = modeKeys[position]
                proxyLayout.visibility = if (mode == SshTunnelRelay.MODE_DIRECT) View.GONE else View.VISIBLE
                sniLayout.visibility = if (mode == SshTunnelRelay.MODE_SSL_SNI || mode == SshTunnelRelay.MODE_SSL_PAYLOAD) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
                payloadLayout.visibility = if (mode == SshTunnelRelay.MODE_SSL_SNI) View.GONE else View.VISIBLE
                enhancedSwitch.visibility = if (mode == SshTunnelRelay.MODE_SSL_SNI) View.GONE else View.VISIBLE
            }

            modeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    updateFieldVisibility(position)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
            updateFieldVisibility(0)

            root.addView(nameLayout)
            root.addView(targetLayout)
            root.addView(modeLabel)
            root.addView(modeSpinner)
            root.addView(enhancedSwitch)
            root.addView(proxyLayout)
            root.addView(sniLayout)
            root.addView(payloadLayout)

            val scroll = ScrollView(context).apply {
                addView(root)
            }

            val dialog = MaterialAlertDialogBuilder(context)
                .setTitle(DesignR.string.ssh_profile_title)
                .setView(scroll)
                .setPositiveButton(DesignR.string.ssh_save, null)
                .setNegativeButton(DesignR.string.cancel) { _, _ ->
                    if (!cont.isCompleted) cont.resume(null)
                }
                .setOnDismissListener {
                    if (!cont.isCompleted) cont.resume(null)
                }
                .create()

            cont.invokeOnCancellation { dialog.dismiss() }

            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    targetLayout.error = null
                    proxyLayout.error = null

                    val targetRaw = targetEdit.text?.toString().orEmpty()
                    val parsedTarget = SshProfileConverter.parseDarkTunnelTarget(targetRaw)
                    if (parsedTarget == null) {
                        targetLayout.error = context.getString(DesignR.string.ssh_invalid_target)
                        return@setOnClickListener
                    }

                    val mode = modeKeys[modeSpinner.selectedItemPosition]
                    val proxyRaw = proxyEdit.text?.toString().orEmpty().trim()
                    val parsedProxy = if (proxyRaw.isNotEmpty()) {
                        val p = SshProfileConverter.parseHostPort(proxyRaw, 80)
                        if (p == null) {
                            proxyLayout.error = context.getString(DesignR.string.ssh_invalid_proxy)
                            return@setOnClickListener
                        }
                        p
                    } else {
                        null
                    }

                    val config = SshProfileConverter.buildConfig(
                        profileName = nameEdit.text?.toString(),
                        target = parsedTarget,
                        proxy = parsedProxy,
                        mode = mode,
                        enhanced = enhancedSwitch.isChecked,
                        sni = sniEdit.text?.toString().orEmpty(),
                        payload = payloadEdit.text?.toString().orEmpty(),
                    )
                    if (!cont.isCompleted) cont.resume(config)
                    dialog.dismiss()
                }
            }

            dialog.show()
        }
}
