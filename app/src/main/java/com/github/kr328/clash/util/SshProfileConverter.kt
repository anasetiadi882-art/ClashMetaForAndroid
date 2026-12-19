package com.github.kr328.clash.util

import android.net.Uri
import com.github.kr328.clash.service.clash.ssh.SshTunnelRelay
import org.json.JSONObject
import java.util.Locale

data class SshTargetSpec(
    val host: String,
    val port: Int,
    val username: String,
    val password: String,
)

data class SshHostPort(
    val host: String,
    val port: Int,
)

object SshProfileConverter {
    fun parseDarkTunnelTarget(raw: String): SshTargetSpec? {
        val trimmed = raw.trim().removePrefix("ssh://")
        val atIdx = trimmed.indexOf('@')
        if (atIdx <= 0 || atIdx >= trimmed.length - 1) return null

        val left = trimmed.substring(0, atIdx).trim()
        val right = trimmed.substring(atIdx + 1).trim()

        val hostPort = parseHostPort(left, defaultPort = 22) ?: return null
        val colonIdx = right.indexOf(':')
        if (colonIdx <= 0) return null

        val username = right.substring(0, colonIdx).trim()
        val password = right.substring(colonIdx + 1)
        if (username.isEmpty()) return null

        return SshTargetSpec(
            host = hostPort.host,
            port = hostPort.port,
            username = username,
            password = password,
        )
    }

    fun parseHostPort(raw: String, defaultPort: Int = 80): SshHostPort? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        val lastColon = trimmed.lastIndexOf(':')
        if (lastColon <= 0) {
            return SshHostPort(trimmed, defaultPort)
        }

        val host = trimmed.substring(0, lastColon).trim()
        val port = trimmed.substring(lastColon + 1).trim().toIntOrNull() ?: return null
        if (host.isEmpty() || port !in 1..65535) return null
        return SshHostPort(host, port)
    }

    fun buildConfig(
        profileName: String?,
        target: SshTargetSpec,
        proxy: SshHostPort?,
        mode: String,
        enhanced: Boolean,
        sni: String,
        payload: String,
    ): ConvertedProxyConfig {
        val cleanName = profileName?.trim().takeUnless { it.isNullOrEmpty() }
            ?: "${target.host}:${target.port}"
        val cleanPayload = payload.trim()

        // Always route through SshTunnelRelay so handshake and connection logs are visible in all SSH modes
        val needsRelay = true

        val sshServer = if (needsRelay) "127.0.0.1" else target.host
        val sshPort = if (needsRelay) SshTunnelRelay.DEFAULT_LOCAL_PORT else target.port

        val proxyEntry = linkedMapOf<String, Any?>(
            "name" to cleanName,
            "type" to "ssh",
            "server" to sshServer,
            "port" to sshPort,
            "username" to target.username,
            "password" to target.password,
            "host-key-algorithms" to listOf(
                "ssh-ed25519",
                "ecdsa-sha2-nistp256",
                "ecdsa-sha2-nistp384",
                "ecdsa-sha2-nistp521",
                "rsa-sha2-512",
                "rsa-sha2-256",
                "ssh-rsa",
            ),
        )

        val baseYaml = ProxyUriConverter.buildClashYaml(listOf(proxyEntry))
        val finalYaml = if (needsRelay) {
            val meta = JSONObject().apply {
                put("localPort", SshTunnelRelay.DEFAULT_LOCAL_PORT)
                put("targetHost", target.host)
                put("targetPort", target.port)
                put("proxyHost", proxy?.host.orEmpty())
                put("proxyPort", proxy?.port ?: 0)
                put("mode", mode)
                put("enhanced", enhanced)
                put("sni", sni.trim())
                put("payload", cleanPayload)
            }
            "${SshTunnelRelay.META_PREFIX} $meta\n$baseYaml"
        } else {
            baseYaml
        }

        return ConvertedProxyConfig(
            name = cleanName,
            yaml = finalYaml,
            proxyCount = 1,
        )
    }

    fun convertSshUri(raw: String, fallbackName: String = "SSH Tunnel"): ConvertedProxyConfig? {
        val uri = try {
            Uri.parse(raw.trim())
        } catch (_: Exception) {
            return null
        }

        val fragmentName = uri.fragment?.trim().takeUnless { it.isNullOrEmpty() }
        val userInfo = uri.userInfo?.trim().orEmpty()
        val host = uri.host?.trim().orEmpty()
        val port = uri.port

        val target = if (host.isNotEmpty() && port in 1..65535 && userInfo.contains(':')) {
            val sep = userInfo.indexOf(':')
            val user = userInfo.substring(0, sep).trim()
            val pass = userInfo.substring(sep + 1)
            if (user.isEmpty()) return null
            SshTargetSpec(host, port, user, pass)
        } else {
            val mainPart = raw.trim().substringBefore('#').substringBefore('?')
            parseDarkTunnelTarget(mainPart) ?: return null
        }

        val proxyParam = uri.getQueryParameter("proxy")?.trim().orEmpty()
        val proxy = if (proxyParam.isNotEmpty()) parseHostPort(proxyParam, 80) else null
        val payload = uri.getQueryParameter("payload")?.trim().orEmpty()
        val sni = uri.getQueryParameter("sni")?.trim().orEmpty()
        val enhanced = uri.getQueryParameter("enhanced")?.lowercase(Locale.ROOT) != "false"
        val modeParam = uri.getQueryParameter("mode")?.trim()?.uppercase(Locale.ROOT).orEmpty()
        val mode = when (modeParam) {
            SshTunnelRelay.MODE_DIRECT,
            SshTunnelRelay.MODE_PROXY_PAYLOAD,
            SshTunnelRelay.MODE_SSL_SNI,
            SshTunnelRelay.MODE_SSL_PAYLOAD -> modeParam
            else -> when {
                sni.isNotEmpty() && payload.isNotEmpty() -> SshTunnelRelay.MODE_SSL_PAYLOAD
                sni.isNotEmpty() -> SshTunnelRelay.MODE_SSL_SNI
                proxy != null || payload.isNotEmpty() -> SshTunnelRelay.MODE_PROXY_PAYLOAD
                else -> SshTunnelRelay.MODE_DIRECT
            }
        }

        val name = fragmentName ?: fallbackName.takeIf { it != "SSH Tunnel" && it != "New Profile" }
            ?: "${target.host}:${target.port}"
        return buildConfig(
            profileName = name,
            target = target,
            proxy = proxy,
            mode = mode,
            enhanced = enhanced,
            sni = sni,
            payload = payload,
        )
    }
}
