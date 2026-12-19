package com.github.kr328.clash.util

import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Locale

data class ConvertedProxyConfig(
    val name: String,
    val yaml: String,
    val proxyCount: Int,
)

object ProxyUriConverter {
    private val supportedSchemes = listOf(
        "vmess://",
        "vless://",
        "trojan://",
        "ss://",
        "hy2://",
        "hysteria2://",
        "ssh://",
    )

    fun isProxyUri(raw: String): Boolean {
        val lines = extractCandidateLines(raw)
        return lines.any { line ->
            val lower = line.lowercase(Locale.ROOT)
            supportedSchemes.any { lower.startsWith(it) }
        }
    }

    fun convertToClashConfig(raw: String, fallbackName: String = "Imported Proxy"): ConvertedProxyConfig? {
        val lines = extractCandidateLines(raw)
        if (lines.size == 1 && lines[0].lowercase(Locale.ROOT).startsWith("ssh://")) {
            return SshProfileConverter.convertSshUri(lines[0], fallbackName)
        }
        val proxies = mutableListOf<Map<String, Any?>>()
        val usedNames = mutableSetOf<String>()

        for (line in lines) {
            val lower = line.lowercase(Locale.ROOT)
            val parsed = when {
                lower.startsWith("vmess://") -> parseVmess(line)
                lower.startsWith("vless://") -> parseVless(line)
                lower.startsWith("trojan://") -> parseTrojan(line)
                lower.startsWith("ss://") -> parseShadowsocks(line)
                lower.startsWith("hy2://") || lower.startsWith("hysteria2://") -> parseHysteria2(line)
                else -> null
            } ?: continue

            val rawName = (parsed["name"] as? String)?.trim().takeUnless { it.isNullOrEmpty() }
                ?: fallbackName
            val uniqueName = makeUniqueName(rawName, usedNames)
            val mutable = parsed.toMutableMap()
            mutable["name"] = uniqueName
            proxies.add(mutable)
        }

        if (proxies.isEmpty()) return null

        val profileName = if (proxies.size == 1) {
            proxies[0]["name"] as String
        } else {
            fallbackName
        }

        val yaml = buildClashYaml(proxies)
        return ConvertedProxyConfig(
            name = profileName,
            yaml = yaml,
            proxyCount = proxies.size,
        )
    }

    private fun extractCandidateLines(raw: String): List<String> {
        val rawLines = raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (rawLines.size <= 1) return rawLines

        val merged = mutableListOf<String>()
        for (line in rawLines) {
            val lower = line.lowercase(Locale.ROOT)
            val startsWithScheme = supportedSchemes.any { lower.startsWith(it) }
            val previous = merged.lastOrNull()
            if (!startsWithScheme &&
                previous != null &&
                previous.lowercase(Locale.ROOT).startsWith("vmess://") &&
                !line.contains("://") &&
                !line.any { it.isWhitespace() }
            ) {
                merged[merged.lastIndex] = previous + line
            } else {
                merged.add(line)
            }
        }
        return merged
    }

    private fun makeUniqueName(base: String, used: MutableSet<String>): String {
        if (used.add(base)) return base
        var index = 2
        while (true) {
            val candidate = "$base $index"
            if (used.add(candidate)) return candidate
            index++
        }
    }

    private fun parseVmess(raw: String): Map<String, Any?>? {
        val afterScheme = raw.substring("vmess://".length).trim()
        if (afterScheme.isEmpty()) return null

        val fragmentIdx = afterScheme.indexOf('#')
        val fragmentName = if (fragmentIdx >= 0) {
            Uri.decode(afterScheme.substring(fragmentIdx + 1)).trim()
        } else {
            ""
        }
        val mainPart = (if (fragmentIdx >= 0) afterScheme.substring(0, fragmentIdx) else afterScheme)
            .substringBefore('?')
            .trim()

        val decoded = decodeBase64Lenient(mainPart)
            ?.trim()
            ?.removePrefix("\uFEFF")

        if (decoded != null && decoded.startsWith("{")) {
            val json = try {
                JSONObject(decoded)
            } catch (_: Exception) {
                null
            }
            if (json != null) {
                return parseVmessJson(json, fragmentName)
            }
        }

        return parseVmessUri(raw, decoded, fragmentName)
    }

    private fun parseVmessJson(json: JSONObject, fallbackRemark: String): Map<String, Any?>? {
        val server = json.optCleanString("add")
        val uuid = json.optCleanString("id")
        val port = json.opt("port")?.toString()?.trim()?.toIntOrNull()
        if (server.isEmpty() || uuid.isEmpty() || port == null || port !in 1..65535) {
            return null
        }

        val name = json.optCleanString("ps")
            .ifEmpty { fallbackRemark }
            .ifEmpty { "$server:$port" }
        val alterId = json.opt("aid")?.toString()?.trim()?.toIntOrNull() ?: 0
        val cipher = json.optCleanString("scy")
            .ifEmpty { json.optCleanString("cipher") }
            .ifEmpty {
                val sec = json.optCleanString("security")
                if (sec.equals("tls", ignoreCase = true) || sec.equals("xtls", ignoreCase = true)) "" else sec
            }
            .ifEmpty { "auto" }
        val net = json.optCleanString("net").lowercase(Locale.ROOT).ifEmpty { "tcp" }
        val type = json.optCleanString("type").lowercase(Locale.ROOT)
        val host = json.optCleanString("host")
        val path = json.optCleanString("path")
        val tlsRaw = json.optCleanString("tls").lowercase(Locale.ROOT)
        val securityRaw = json.optCleanString("security").lowercase(Locale.ROOT)
        val tlsEnabled = tlsRaw == "tls" || tlsRaw == "true" || tlsRaw == "1" ||
            tlsRaw == "xtls" || securityRaw == "tls"
        val primaryHost = host.substringBefore(',').trim()
        val sni = json.optCleanString("sni").ifEmpty { primaryHost }
        val fp = json.optCleanString("fp")
        val alpnRaw = json.optCleanString("alpn")
        val skipCertVerify = isTruthy(json.optCleanString("skip-cert-verify")) ||
            isTruthy(json.optCleanString("allowInsecure")) ||
            isTruthy(json.optCleanString("insecure"))

        return buildVmessProxyMap(
            name = name,
            server = server,
            port = port,
            uuid = uuid,
            alterId = alterId,
            cipher = cipher,
            net = net,
            type = type,
            host = host,
            path = path,
            tlsEnabled = tlsEnabled,
            sni = sni,
            fp = fp,
            alpnRaw = alpnRaw,
            skipCertVerify = skipCertVerify,
        )
    }

    private fun parseVmessUri(raw: String, decodedPayload: String?, fallbackRemark: String): Map<String, Any?>? {
        val candidateUri = if (decodedPayload != null && decodedPayload.contains("@") && !raw.contains("@")) {
            val queryPart = raw.substringAfter('?', "")
            val rebuilt = buildString {
                append("vmess://")
                append(decodedPayload)
                if (queryPart.isNotEmpty()) {
                    append('?').append(queryPart)
                }
            }
            parseUri(rebuilt)
        } else {
            parseUri(raw)
        } ?: return null

        val server = candidateUri.host?.trim().orEmpty()
        val port = candidateUri.port
        val userInfo = candidateUri.userInfo?.trim().orEmpty()
        if (server.isEmpty() || userInfo.isEmpty() || port !in 1..65535) return null

        val (cipher, uuid) = if (userInfo.contains(':')) {
            userInfo.substringBefore(':').ifEmpty { "auto" } to userInfo.substringAfter(':')
        } else {
            (candidateUri.getQueryParameter("encryption")?.trim()?.ifEmpty { "auto" } ?: "auto") to userInfo
        }
        if (uuid.isEmpty()) return null

        val name = candidateUri.fragment?.trim().takeUnless { it.isNullOrEmpty() }
            ?: candidateUri.getQueryParameter("remarks")?.trim().takeUnless { it.isNullOrEmpty() }
            ?: fallbackRemark.takeIf { it.isNotEmpty() }
            ?: "$server:$port"
        val alterId = candidateUri.getQueryParameter("alterId")?.trim()?.toIntOrNull()
            ?: candidateUri.getQueryParameter("aid")?.trim()?.toIntOrNull()
            ?: 0
        val net = candidateUri.getQueryParameter("type")?.trim()?.lowercase(Locale.ROOT)
            ?.takeUnless { it.isEmpty() }
            ?: candidateUri.getQueryParameter("obfs")?.trim()?.lowercase(Locale.ROOT)
                ?.takeUnless { it.isEmpty() }
            ?: "tcp"
        val normalizedNet = if (net == "websocket") "ws" else net
        val host = candidateUri.getQueryParameter("host")?.trim()
            ?.takeUnless { it.isEmpty() }
            ?: candidateUri.getQueryParameter("obfsParam")?.trim().orEmpty()
        val path = candidateUri.getQueryParameter("path")?.trim().orEmpty()
        val security = candidateUri.getQueryParameter("security")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val tlsEnabled = security == "tls" || isTruthy(candidateUri.getQueryParameter("tls"))
        val sni = candidateUri.getQueryParameter("sni")?.trim()
            ?.takeUnless { it.isEmpty() }
            ?: candidateUri.getQueryParameter("peer")?.trim()
            ?: host.substringBefore(',').trim()
        val fp = candidateUri.getQueryParameter("fp")?.trim().orEmpty()
        val alpnRaw = candidateUri.getQueryParameter("alpn").orEmpty()
        val skipCertVerify = isTruthy(candidateUri.getQueryParameter("allowInsecure")) ||
            isTruthy(candidateUri.getQueryParameter("insecure"))

        return buildVmessProxyMap(
            name = name,
            server = server,
            port = port,
            uuid = uuid,
            alterId = alterId,
            cipher = cipher,
            net = normalizedNet,
            type = "",
            host = host,
            path = path,
            tlsEnabled = tlsEnabled,
            sni = sni,
            fp = fp,
            alpnRaw = alpnRaw,
            skipCertVerify = skipCertVerify,
        )
    }

    private fun buildVmessProxyMap(
        name: String,
        server: String,
        port: Int,
        uuid: String,
        alterId: Int,
        cipher: String,
        net: String,
        type: String,
        host: String,
        path: String,
        tlsEnabled: Boolean,
        sni: String,
        fp: String,
        alpnRaw: String,
        skipCertVerify: Boolean,
    ): Map<String, Any?> {
        val proxy = linkedMapOf<String, Any?>(
            "name" to name,
            "type" to "vmess",
            "server" to server,
            "port" to port,
            "uuid" to uuid,
            "alterId" to alterId,
            "cipher" to cipher,
            "udp" to true,
        )

        if (tlsEnabled) {
            proxy["tls"] = true
            if (sni.isNotEmpty()) {
                proxy["servername"] = sni
            }
            if (skipCertVerify) {
                proxy["skip-cert-verify"] = true
            }
            if (fp.isNotEmpty()) {
                proxy["client-fingerprint"] = fp
            }
            val alpnList = parseAlpn(alpnRaw)
            if (alpnList.isNotEmpty()) {
                proxy["alpn"] = alpnList
            }
        }

        when (net) {
            "ws", "httpupgrade" -> {
                proxy["network"] = "ws"
                val wsOpts = linkedMapOf<String, Any?>()
                wsOpts["path"] = path.ifEmpty { "/" }
                val primaryHost = host.substringBefore(',').trim()
                if (primaryHost.isNotEmpty()) {
                    wsOpts["headers"] = linkedMapOf("Host" to primaryHost)
                }
                if (net == "httpupgrade") {
                    wsOpts["v2ray-http-upgrade"] = true
                }
                proxy["ws-opts"] = wsOpts
            }
            "grpc" -> {
                proxy["network"] = "grpc"
                val grpcOpts = linkedMapOf<String, Any?>()
                if (path.isNotEmpty()) {
                    grpcOpts["grpc-service-name"] = path
                }
                proxy["grpc-opts"] = grpcOpts
            }
            "h2", "http" -> {
                proxy["network"] = "h2"
                val h2Opts = linkedMapOf<String, Any?>()
                if (host.isNotEmpty()) {
                    h2Opts["host"] = host.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                }
                if (path.isNotEmpty()) {
                    h2Opts["path"] = path
                }
                proxy["h2-opts"] = h2Opts
            }
            "tcp" -> {
                if (type == "http") {
                    proxy["network"] = "http"
                    val httpOpts = linkedMapOf<String, Any?>()
                    if (path.isNotEmpty()) {
                        httpOpts["path"] = path.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    }
                    if (host.isNotEmpty()) {
                        httpOpts["headers"] = linkedMapOf(
                            "Host" to host.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                        )
                    }
                    proxy["http-opts"] = httpOpts
                }
            }
        }

        return proxy
    }

    private fun parseVless(raw: String): Map<String, Any?>? {
        val uri = parseUri(raw) ?: return null
        val server = uri.host?.trim().orEmpty()
        val port = uri.port
        val uuid = uri.userInfo?.trim().orEmpty()
        if (server.isEmpty() || uuid.isEmpty() || port !in 1..65535) return null

        val name = uri.fragment?.trim().takeUnless { it.isNullOrEmpty() } ?: "$server:$port"
        val security = uri.getQueryParameter("security")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val type = uri.getQueryParameter("type")?.trim()?.lowercase(Locale.ROOT)?.ifEmpty { "tcp" } ?: "tcp"
        val host = uri.getQueryParameter("host")?.trim().orEmpty()
        val path = uri.getQueryParameter("path")?.trim().orEmpty()
        val serviceName = uri.getQueryParameter("serviceName")?.trim().orEmpty()
        val sni = uri.getQueryParameter("sni")?.trim().orEmpty()
        val fp = uri.getQueryParameter("fp")?.trim().orEmpty()
        val flow = uri.getQueryParameter("flow")?.trim().orEmpty()
        val pbk = uri.getQueryParameter("pbk")?.trim().orEmpty()
        val sid = uri.getQueryParameter("sid")?.trim().orEmpty()
        val alpnList = parseAlpn(uri.getQueryParameter("alpn").orEmpty())
        val skipCertVerify = isTruthy(uri.getQueryParameter("allowInsecure")) ||
            isTruthy(uri.getQueryParameter("insecure"))

        val proxy = linkedMapOf<String, Any?>(
            "name" to name,
            "type" to "vless",
            "server" to server,
            "port" to port,
            "uuid" to uuid,
            "udp" to true,
        )

        if (flow.isNotEmpty()) {
            proxy["flow"] = flow
        }

        if (security == "tls" || security == "reality") {
            proxy["tls"] = true
            val servername = sni.ifEmpty { host }
            if (servername.isNotEmpty()) {
                proxy["servername"] = servername
            }
            if (skipCertVerify) {
                proxy["skip-cert-verify"] = true
            }
            if (fp.isNotEmpty()) {
                proxy["client-fingerprint"] = fp
            }
            if (alpnList.isNotEmpty()) {
                proxy["alpn"] = alpnList
            }
            if (security == "reality" && pbk.isNotEmpty()) {
                val realityOpts = linkedMapOf<String, Any?>("public-key" to pbk)
                if (sid.isNotEmpty()) {
                    realityOpts["short-id"] = sid
                }
                proxy["reality-opts"] = realityOpts
            }
        }

        when (type) {
            "ws" -> {
                proxy["network"] = "ws"
                val wsOpts = linkedMapOf<String, Any?>()
                wsOpts["path"] = path.ifEmpty { "/" }
                if (host.isNotEmpty()) {
                    wsOpts["headers"] = linkedMapOf("Host" to host)
                }
                proxy["ws-opts"] = wsOpts
            }
            "grpc" -> {
                proxy["network"] = "grpc"
                val grpcOpts = linkedMapOf<String, Any?>()
                val svc = serviceName.ifEmpty { path }
                if (svc.isNotEmpty()) {
                    grpcOpts["grpc-service-name"] = svc
                }
                proxy["grpc-opts"] = grpcOpts
            }
            "h2", "http" -> {
                proxy["network"] = "h2"
                val h2Opts = linkedMapOf<String, Any?>()
                if (host.isNotEmpty()) {
                    h2Opts["host"] = host.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                }
                if (path.isNotEmpty()) {
                    h2Opts["path"] = path
                }
                proxy["h2-opts"] = h2Opts
            }
        }

        return proxy
    }

    private fun parseTrojan(raw: String): Map<String, Any?>? {
        val uri = parseUri(raw) ?: return null
        val server = uri.host?.trim().orEmpty()
        val port = uri.port
        val password = uri.userInfo?.trim().orEmpty()
        if (server.isEmpty() || password.isEmpty() || port !in 1..65535) return null

        val name = uri.fragment?.trim().takeUnless { it.isNullOrEmpty() } ?: "$server:$port"
        val sni = uri.getQueryParameter("sni")?.trim()
            .takeUnless { it.isNullOrEmpty() }
            ?: uri.getQueryParameter("peer")?.trim().orEmpty()
        val host = uri.getQueryParameter("host")?.trim().orEmpty()
        val path = uri.getQueryParameter("path")?.trim().orEmpty()
        val serviceName = uri.getQueryParameter("serviceName")?.trim().orEmpty()
        val type = uri.getQueryParameter("type")?.trim()?.lowercase(Locale.ROOT)?.ifEmpty { "tcp" } ?: "tcp"
        val fp = uri.getQueryParameter("fp")?.trim().orEmpty()
        val alpnList = parseAlpn(uri.getQueryParameter("alpn").orEmpty())
        val skipCertVerify = isTruthy(uri.getQueryParameter("allowInsecure")) ||
            isTruthy(uri.getQueryParameter("insecure"))

        val proxy = linkedMapOf<String, Any?>(
            "name" to name,
            "type" to "trojan",
            "server" to server,
            "port" to port,
            "password" to password,
            "udp" to true,
        )

        val resolvedSni = sni.ifEmpty { host }
        if (resolvedSni.isNotEmpty()) {
            proxy["sni"] = resolvedSni
        }
        if (skipCertVerify) {
            proxy["skip-cert-verify"] = true
        }
        if (fp.isNotEmpty()) {
            proxy["client-fingerprint"] = fp
        }
        if (alpnList.isNotEmpty()) {
            proxy["alpn"] = alpnList
        }

        when (type) {
            "ws" -> {
                proxy["network"] = "ws"
                val wsOpts = linkedMapOf<String, Any?>()
                wsOpts["path"] = path.ifEmpty { "/" }
                if (host.isNotEmpty()) {
                    wsOpts["headers"] = linkedMapOf("Host" to host)
                }
                proxy["ws-opts"] = wsOpts
            }
            "grpc" -> {
                proxy["network"] = "grpc"
                val grpcOpts = linkedMapOf<String, Any?>()
                val svc = serviceName.ifEmpty { path }
                if (svc.isNotEmpty()) {
                    grpcOpts["grpc-service-name"] = svc
                }
                proxy["grpc-opts"] = grpcOpts
            }
        }

        return proxy
    }

    private fun parseShadowsocks(raw: String): Map<String, Any?>? {
        val withoutScheme = raw.substring("ss://".length).trim()
        val fragmentIndex = withoutScheme.indexOf('#')
        val fragment = if (fragmentIndex >= 0) {
            Uri.decode(withoutScheme.substring(fragmentIndex + 1)).trim()
        } else {
            ""
        }
        val mainPart = (if (fragmentIndex >= 0) withoutScheme.substring(0, fragmentIndex) else withoutScheme)
            .substringBefore('?')

        val (method, password, server, port) = if (mainPart.contains('@')) {
            val userInfoRaw = mainPart.substringBefore('@')
            val hostPort = mainPart.substringAfter('@')
            val hostUri = parseUri("ss://$hostPort") ?: return null
            val host = hostUri.host?.trim().orEmpty()
            val p = hostUri.port
            val cred = if (userInfoRaw.contains(':')) {
                Uri.decode(userInfoRaw)
            } else {
                decodeBase64Lenient(userInfoRaw) ?: return null
            }
            val sep = cred.indexOf(':')
            if (sep <= 0) return null
            Quad(cred.substring(0, sep), cred.substring(sep + 1), host, p)
        } else {
            val decoded = decodeBase64Lenient(mainPart) ?: return null
            val atIdx = decoded.lastIndexOf('@')
            if (atIdx <= 0) return null
            val cred = decoded.substring(0, atIdx)
            val hostPort = decoded.substring(atIdx + 1)
            val hostUri = parseUri("ss://$hostPort") ?: return null
            val sep = cred.indexOf(':')
            if (sep <= 0) return null
            Quad(cred.substring(0, sep), cred.substring(sep + 1), hostUri.host?.trim().orEmpty(), hostUri.port)
        }

        if (method.isEmpty() || server.isEmpty() || port !in 1..65535) return null

        val name = fragment.ifEmpty { "$server:$port" }
        return linkedMapOf(
            "name" to name,
            "type" to "ss",
            "server" to server,
            "port" to port,
            "cipher" to method,
            "password" to password,
            "udp" to true,
        )
    }

    private fun parseHysteria2(raw: String): Map<String, Any?>? {
        val uri = parseUri(raw) ?: return null
        val server = uri.host?.trim().orEmpty()
        val port = uri.port
        val password = uri.userInfo?.trim().orEmpty()
        if (server.isEmpty() || password.isEmpty() || port !in 1..65535) return null

        val name = uri.fragment?.trim().takeUnless { it.isNullOrEmpty() } ?: "$server:$port"
        val sni = uri.getQueryParameter("sni")?.trim().orEmpty()
        val obfs = uri.getQueryParameter("obfs")?.trim().orEmpty()
        val obfsPassword = uri.getQueryParameter("obfs-password")?.trim().orEmpty()
        val skipCertVerify = isTruthy(uri.getQueryParameter("insecure")) ||
            isTruthy(uri.getQueryParameter("allowInsecure"))

        val proxy = linkedMapOf<String, Any?>(
            "name" to name,
            "type" to "hysteria2",
            "server" to server,
            "port" to port,
            "password" to password,
        )

        if (sni.isNotEmpty()) {
            proxy["sni"] = sni
        }
        if (skipCertVerify) {
            proxy["skip-cert-verify"] = true
        }
        if (obfs.isNotEmpty() && obfs != "none") {
            proxy["obfs"] = obfs
            if (obfsPassword.isNotEmpty()) {
                proxy["obfs-password"] = obfsPassword
            }
        }

        return proxy
    }

    private fun JSONObject.optCleanString(key: String): String {
        return if (isNull(key)) "" else optString(key, "").trim()
    }

    private fun parseUri(raw: String): Uri? {
        return try {
            Uri.parse(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseAlpn(raw: String): List<String> {
        return raw.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun isTruthy(value: String?): Boolean {
        val normalized = value?.trim()?.lowercase(Locale.ROOT) ?: return false
        return normalized == "1" || normalized == "true" || normalized == "yes"
    }

    private fun decodeBase64Lenient(input: String): String? {
        val cleaned = input.replace("\\s".toRegex(), "")
            .replace('-', '+')
            .replace('_', '/')
        if (cleaned.isEmpty()) return null

        val padded = when (cleaned.length % 4) {
            2 -> "$cleaned=="
            3 -> "$cleaned="
            else -> cleaned
        }

        return try {
            String(Base64.decode(padded, Base64.DEFAULT), StandardCharsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    internal fun buildClashYaml(proxies: List<Map<String, Any?>>): String {
        val sb = StringBuilder()
        sb.appendLine("mixed-port: 7890")
        sb.appendLine("allow-lan: false")
        sb.appendLine("mode: rule")
        sb.appendLine("log-level: warning")
        sb.appendLine("ipv6: false")
        sb.appendLine("unified-delay: true")
        sb.appendLine("tcp-concurrent: true")
        sb.appendLine("find-process-mode: off")
        sb.appendLine()
        sb.appendLine("dns:")
        sb.appendLine("  enable: true")
        sb.appendLine("  enhanced-mode: fake-ip")
        sb.appendLine("  fake-ip-range: 198.18.0.1/16")
        sb.appendLine("  fake-ip-filter:")
        sb.appendLine("    - \"*.lan\"")
        sb.appendLine("    - \"*.local\"")
        sb.appendLine("  respect-rules: true")
        sb.appendLine("  proxy-server-nameserver:")
        sb.appendLine("    - system://")
        sb.appendLine("  nameserver:")
        sb.appendLine("    - tcp://1.1.1.1")
        sb.appendLine("    - tcp://8.8.8.8")
        sb.appendLine()
        sb.appendLine("proxies:")
        for (proxy in proxies) {
            val entries = proxy.entries.toList()
            for ((index, entry) in entries.withIndex()) {
                val prefix = if (index == 0) "  - " else "    "
                appendYamlEntry(sb, prefix, "    ", entry.key, entry.value)
            }
        }
        sb.appendLine()
        sb.appendLine("proxy-groups:")
        sb.appendLine("  - name: \"PROXY\"")
        sb.appendLine("    type: select")
        sb.appendLine("    proxies:")
        for (proxy in proxies) {
            sb.appendLine("      - ${yamlQuote(proxy["name"] as String)}")
        }
        sb.appendLine("      - DIRECT")
        sb.appendLine()
        sb.appendLine("rules:")
        // Reject QUIC (UDP:443) immediately so social media apps switch to fast HTTP/2 over TCP
        sb.appendLine("  - AND,((NETWORK,UDP),(DST-PORT,443)),REJECT")
        sb.appendLine("  - MATCH,PROXY")
        return sb.toString()
    }

    private fun appendYamlEntry(
        sb: StringBuilder,
        firstIndent: String,
        childIndent: String,
        key: String,
        value: Any?,
    ) {
        when (value) {
            null -> Unit
            is Boolean, is Number -> sb.appendLine("$firstIndent$key: $value")
            is String -> sb.appendLine("$firstIndent$key: ${yamlQuote(value)}")
            is List<*> -> {
                sb.appendLine("$firstIndent$key:")
                for (item in value) {
                    if (item is String) {
                        sb.appendLine("$childIndent  - ${yamlQuote(item)}")
                    } else if (item != null) {
                        sb.appendLine("$childIndent  - $item")
                    }
                }
            }
            is Map<*, *> -> {
                sb.appendLine("$firstIndent$key:")
                for ((k, v) in value) {
                    if (k != null && v != null) {
                        appendYamlEntry(sb, "$childIndent  ", "$childIndent  ", k.toString(), v)
                    }
                }
            }
        }
    }

    private fun yamlQuote(value: String): String {
        val escaped = value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", "\\r")
            .replace("\n", "\\n")
            .replace("\t", "\\t")
        return "\"$escaped\""
    }

    private data class Quad(
        val method: String,
        val password: String,
        val server: String,
        val port: Int,
    )
}
