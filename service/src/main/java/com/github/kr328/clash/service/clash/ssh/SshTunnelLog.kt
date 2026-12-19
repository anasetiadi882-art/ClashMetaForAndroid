package com.github.kr328.clash.service.clash.ssh

import android.content.Context
import android.content.Intent
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.service.util.sendBroadcastSelf
import java.io.File
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object SshTunnelLog {
    private const val FILE_NAME = "ssh_tunnel.log"
    private const val MAX_LINES = 200
    private val lock = Any()

    private fun logFile(context: Context): File = File(context.cacheDir, FILE_NAME)

    fun clear(context: Context, notify: Boolean = true) {
        synchronized(lock) {
            val file = logFile(context)
            if (file.exists()) {
                runCatching { file.writeText("", StandardCharsets.UTF_8) }
            }
        }
        if (notify) {
            context.sendBroadcastSelf(Intent(Intents.ACTION_SSH_LOG_UPDATED))
        }
    }

    fun append(context: Context, message: String) {
        val cleanMessage = message
            .replace("\r\n", " ")
            .replace("\n", " ")
            .replace("\r", " ")
            .trim()
        if (cleanMessage.isEmpty()) return

        val timestamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$timestamp] $cleanMessage"

        synchronized(lock) {
            val file = logFile(context)
            val lines = if (file.isFile) {
                runCatching { file.readLines(StandardCharsets.UTF_8) }
                    .getOrDefault(emptyList())
                    .toMutableList()
            } else {
                mutableListOf()
            }
            lines.add(line)
            val trimmed = if (lines.size > MAX_LINES) {
                lines.subList(lines.size - MAX_LINES, lines.size)
            } else {
                lines
            }
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(trimmed.joinToString("\n") + "\n", StandardCharsets.UTF_8)
            }
        }

        context.sendBroadcastSelf(Intent(Intents.ACTION_SSH_LOG_UPDATED))
    }

    fun readAll(context: Context): List<String> {
        synchronized(lock) {
            val file = logFile(context)
            if (!file.isFile) return emptyList()
            return runCatching {
                file.readLines(StandardCharsets.UTF_8).filter { it.isNotBlank() }
            }.getOrDefault(emptyList())
        }
    }
}
