package com.github.kr328.clash.service.clash.ssh

import android.content.Context
import android.content.Intent
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.service.util.sendBroadcastSelf
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object SshTunnelLog {
    private const val FILE_NAME = "ssh_tunnel.log"
    private const val MAX_BYTES = 32 * 1024L
    private const val KEEP_LINES = 150
    private val threadLock = Any()

    private fun logFile(context: Context): File = File(context.cacheDir, FILE_NAME)

    fun clear(context: Context, notify: Boolean = true) {
        synchronized(threadLock) {
            val file = logFile(context)
            file.parentFile?.mkdirs()
            runCatching {
                RandomAccessFile(file, "rw").use { raf ->
                    raf.channel.lock().use {
                        raf.setLength(0L)
                    }
                }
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
        val lineBytes = "[$timestamp] $cleanMessage\n".toByteArray(StandardCharsets.UTF_8)

        synchronized(threadLock) {
            val file = logFile(context)
            file.parentFile?.mkdirs()
            runCatching {
                RandomAccessFile(file, "rw").use { raf ->
                    raf.channel.lock().use {
                        val len = raf.length()
                        raf.seek(len)
                        raf.write(lineBytes)

                        if (len + lineBytes.size > MAX_BYTES) {
                            raf.seek(0L)
                            val raw = ByteArray((len + lineBytes.size).toInt())
                            raf.readFully(raw)
                            val lines = String(raw, StandardCharsets.UTF_8)
                                .lineSequence()
                                .filter { it.isNotBlank() }
                                .toList()
                            val trimmed = if (lines.size > KEEP_LINES) {
                                lines.subList(lines.size - KEEP_LINES, lines.size)
                            } else {
                                lines
                            }
                            val rewritten = (trimmed.joinToString("\n") + "\n")
                                .toByteArray(StandardCharsets.UTF_8)
                            raf.setLength(0L)
                            raf.seek(0L)
                            raf.write(rewritten)
                        }
                    }
                }
            }
        }

        context.sendBroadcastSelf(Intent(Intents.ACTION_SSH_LOG_UPDATED))
    }

    fun readAll(context: Context): List<String> {
        synchronized(threadLock) {
            val file = logFile(context)
            if (!file.isFile) return emptyList()
            return runCatching {
                RandomAccessFile(file, "rw").use { raf ->
                    raf.channel.lock().use {
                        val len = raf.length().toInt()
                        if (len <= 0) return@use emptyList()
                        val raw = ByteArray(len)
                        raf.seek(0L)
                        raf.readFully(raw)
                        String(raw, StandardCharsets.UTF_8)
                            .lineSequence()
                            .filter { it.isNotBlank() }
                            .toList()
                    }
                }
            }.getOrDefault(emptyList())
        }
    }
}
