package com.github.kr328.clash.util

import android.content.Context
import com.github.kr328.clash.remote.FilesClient
import com.github.kr328.clash.service.document.Paths
import com.github.kr328.clash.service.model.Profile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.util.UUID

object ProxyProfileImporter {
    suspend fun importProxyConfig(
        context: Context,
        converted: ConvertedProxyConfig,
        nameOverride: String? = null,
    ): UUID {
        val profileName = nameOverride?.trim().takeUnless { it.isNullOrEmpty() } ?: converted.name

        return withProfile {
            val uuid = create(Profile.Type.File, profileName)
            try {
                val target = FilesClient(context)
                    .buildDocumentUri("$uuid/${Paths.CONFIGURATION_ID}")

                withContext(Dispatchers.IO) {
                    (context.contentResolver.openOutputStream(target, "rwt")
                        ?: throw FileNotFoundException("Unable to open $target")).use { output ->
                        output.write(converted.yaml.toByteArray(Charsets.UTF_8))
                    }
                }

                coroutineScope {
                    commit(uuid)
                }

                uuid
            } catch (e: Exception) {
                release(uuid)
                throw e
            }
        }
    }
}
