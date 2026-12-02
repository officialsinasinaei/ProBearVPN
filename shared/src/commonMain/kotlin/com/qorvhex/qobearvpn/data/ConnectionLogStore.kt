package com.qorvhex.qobearvpn.data

import com.qorvhex.qobearvpn.platform.PlatformLock
import com.qorvhex.qobearvpn.platform.currentTimeFormatted
import com.qorvhex.qobearvpn.platform.withPlatformLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LogEntry(val timestamp: String, val tag: String, val message: String, val isError: Boolean = false)

object ConnectionLogStore {
    private const val MAX_ENTRIES = 250
    private val lock = PlatformLock()
    private val entries = ArrayDeque<LogEntry>(MAX_ENTRIES)
    private val mutable = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = mutable.asStateFlow()

    fun append(tag: String, message: String, isError: Boolean = false) = withPlatformLock(lock) {
        val clean = sanitize(message)
        if (clean.isBlank()) return@withPlatformLock
        if (entries.size >= MAX_ENTRIES) entries.removeAt(0)
        entries.add(
            LogEntry(
                timestamp = currentTimeFormatted(),
                tag = tag,
                message = clean,
                isError = isError,
            )
        )
        mutable.value = entries.toList()
    }

    fun clear() = withPlatformLock(lock) {
        entries.clear()
        mutable.value = emptyList()
    }

    private fun sanitize(msg: String): String {
        val lower = msg.lowercase()
        for (secret in listOf("password", "passwd", "token", "private", "-----begin", "<ca>", "<key>")) {
            if (secret in lower) return "[redacted sensitive line]"
        }
        return msg.trim().take(300)
    }
}
