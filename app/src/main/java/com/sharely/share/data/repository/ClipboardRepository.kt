package com.sharely.share.data.repository

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class ClipboardMessage(val text: String, val timestamp: Long)

data class ClipboardMessages(
    val phoneToBrowserText: ClipboardMessage? = null,
    val browserToPhoneText: ClipboardMessage? = null,
)

class ClipboardRepository(private val now: () -> Long = System::currentTimeMillis) {
    private val _messages = MutableStateFlow(ClipboardMessages())
    val messages: StateFlow<ClipboardMessages> = _messages.asStateFlow()

    fun sendToBrowser(text: String): Boolean = publish(text) { copy(phoneToBrowserText = it) }

    fun receiveFromBrowser(text: String): Boolean = publish(text) { copy(browserToPhoneText = it) }

    fun clear() { _messages.value = ClipboardMessages() }

    private fun publish(text: String, update: ClipboardMessages.(ClipboardMessage) -> ClipboardMessages): Boolean {
        if (text.isBlank() || text.length > MAX_CLIPBOARD_LENGTH) return false
        val message = ClipboardMessage(text, now())
        _messages.update { it.update(message) }
        return true
    }

    companion object {
        internal const val MAX_CLIPBOARD_LENGTH = 4096
    }
}
