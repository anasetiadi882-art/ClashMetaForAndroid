package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import com.github.kr328.clash.design.adapter.ProfileProviderAdapter
import com.github.kr328.clash.design.databinding.DesignNewProfileBinding
import com.github.kr328.clash.design.model.ProfileProvider
import com.github.kr328.clash.design.util.*

class NewProfileDesign(context: Context) : Design<NewProfileDesign.Request>(context) {
    sealed class Request {
        data class Create(val provider: ProfileProvider) : Request()
        data class OpenDetail(val provider: ProfileProvider.External) : Request()
        data class LaunchScanner(val provider: ProfileProvider.QR) : Request()
        data class LaunchQrImagePicker(val provider: ProfileProvider.QRImage) : Request()
        data class LaunchUriInput(val provider: ProfileProvider.UriLink) : Request()
        data class LaunchSshCreator(val provider: ProfileProvider.SshTunnel) : Request()
    }

    private val binding = DesignNewProfileBinding
        .inflate(context.layoutInflater, context.root, false)
    private val adapter = ProfileProviderAdapter(context, this::requestCreate, this::requestDetail)

    override val root: View
        get() = binding.root

    suspend fun patchProviders(providers: List<ProfileProvider>) {
        adapter.apply {
            patchDataSet(this::providers, providers)
        }
    }

    init {
        binding.self = this

        binding.activityBarLayout.applyFrom(context)

        binding.mainList.recyclerList.also {
            it.bindAppBarElevation(binding.activityBarLayout)
            it.applyLinearAdapter(context, adapter)
        }
    }

    private fun requestCreate(provider: ProfileProvider) {
        when (provider) {
            is ProfileProvider.QR -> requests.trySend(Request.LaunchScanner(provider))
            is ProfileProvider.QRImage -> requests.trySend(Request.LaunchQrImagePicker(provider))
            is ProfileProvider.UriLink -> requests.trySend(Request.LaunchUriInput(provider))
            is ProfileProvider.SshTunnel -> requests.trySend(Request.LaunchSshCreator(provider))
            else -> requests.trySend(Request.Create(provider))
        }
    }

    private fun requestDetail(provider: ProfileProvider): Boolean {
        if (provider !is ProfileProvider.External) return false

        requests.trySend(Request.OpenDetail(provider))

        return true
    }
}