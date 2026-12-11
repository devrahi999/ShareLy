package com.sharely.share.ui.main

import android.app.Application
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.webkit.MimeTypeMap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sharely.share.R
import com.sharely.share.data.repository.ClipboardRepository
import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.QueueTarget
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.data.stagedFileInfo
import com.sharely.share.server.BINARY_MIME_TYPE
import com.sharely.share.server.normalizedMimeType
import com.sharely.share.server.safeFileName
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface ShareInput<out T> {
    data class Streams<T>(val uris: List<T>) : ShareInput<T>
    data class Text(val text: String) : ShareInput<Nothing>
    data object Invalid : ShareInput<Nothing>
}

/** Keep Android's parcel reading at the boundary; a malformed stream never routes as clipboard text. */
internal fun <T : Any> decodeShareInput(
    action: String?, mime: String?, stream: Any?, clipUris: Sequence<T>, text: CharSequence?, asUri: (Any?) -> T?,
): ShareInput<T>? {
    val extras = when (action) {
        Intent.ACTION_SEND -> sequenceOf(stream)
        Intent.ACTION_SEND_MULTIPLE -> (stream as? List<*>)?.asSequence() ?: sequenceOf(stream)
        else -> return null
    }
    val limit = FileQueueRepository.MAX_FILES + 1
    val uris = extras.mapNotNull(asUri).distinct().take(limit).toList()
    if (uris.isNotEmpty()) return ShareInput.Streams(uris)
    // A text share can have a ClipData URI for its link-preview artwork, not a shared file.
    if (stream == null && normalizedMimeType(mime) == "text/plain" && !text.isNullOrBlank()) {
        return ShareInput.Text(text.toString())
    }
    val clipStreams = clipUris.distinct().take(limit).toList()
    return when {
        clipStreams.isNotEmpty() -> ShareInput.Streams(clipStreams)
        else -> ShareInput.Invalid
    }
}

internal sealed interface ExternalShare {
    data class Files(
        val id: String,
        val files: List<StagedFile>,
        val incomplete: Boolean,
        val shortcutTarget: QueueTarget? = null,
    ) : ExternalShare {
        fun destination(batchId: String?, choice: String?): QueueTarget? = if (batchId == id) {
            QueueTarget.entries.firstOrNull { it.name == choice }
        } else null
    }
    data class Text(val text: String) : ExternalShare
    data object Unreadable : ExternalShare
    data object TextTooLong : ExternalShare
}

/** Lives with MainActivity's task, not a dialog, so a temporary grant survives onboarding and rotation. */
internal class IncomingShareHandler(private val app: Application) : AndroidViewModel(app) {
    private val _pending = MutableStateFlow<ExternalShare?>(null)
    val pending = _pending.asStateFlow()
    private var resolving: Job? = null
    val hasUnfinishedShare get() = pending.value != null || resolving?.isActive == true

    fun offer(intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        resolving?.cancel()
        _pending.value = null
        val input = try { intent.extractShare() } catch (_: RuntimeException) { ShareInput.Invalid }
        val shortcutId = if (Build.VERSION.SDK_INT >= 29) {
            try { intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID) } catch (_: RuntimeException) { null }
        } else null
        when (input) {
            is ShareInput.Text -> _pending.value = if (input.text.length <= ClipboardRepository.MAX_CLIPBOARD_LENGTH) {
                ExternalShare.Text(input.text)
            } else ExternalShare.TextTooLong
            is ShareInput.Streams -> resolving = viewModelScope.launch {
                val mime = intent.type
                val files = withContext(Dispatchers.IO) {
                    input.uris.take(FileQueueRepository.MAX_FILES).mapNotNull { resolve(it, mime) }
                }
                _pending.value = if (files.isEmpty()) ExternalShare.Unreadable else ExternalShare.Files(
                    UUID.randomUUID().toString(), files, files.size != input.uris.size,
                    ShareShortcutsHelper.sharedFileTarget(action, shortcutId),
                )
            }
            ShareInput.Invalid, null -> _pending.value = ExternalShare.Unreadable
        }
    }

    fun consume(share: ExternalShare) = _pending.compareAndSet(share, null)

    private fun resolve(uri: Uri, intentMime: String?): StagedFile? {
        val fallbackMime = normalizedMimeType(intentMime)
        fun mimeFor(name: String, providerMime: String?): String {
            val mime = normalizedMimeType(providerMime)
            if (mime != BINARY_MIME_TYPE) return mime
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: fallbackMime
        }
        val resolver = app.contentResolver
        app.stagedFileInfo(uri)?.let { file ->
            val size = file.size ?: runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { it.length.takeIf { length -> length >= 0L } }
            }.getOrNull()
            return file.copy(size = size, mimeType = mimeFor(file.name, file.mimeType))
        }
        // Some sharing providers grant a stream without implementing OpenableColumns.
        return runCatching {
            resolver.openAssetFileDescriptor(uri, "r")?.use { fd ->
                val name = safeFileName(uri.lastPathSegment.orEmpty(), app.getString(R.string.unnamed_file))
                val mime = runCatching { resolver.getType(uri) }.getOrNull()
                StagedFile(uri.toString(), name, fd.length.takeIf { it >= 0L }, mimeFor(name, mime))
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION") // Read either EXTRA_STREAM shape as untrusted data on every API level.
    private fun Intent.extractShare(): ShareInput<Uri>? = decodeShareInput(
        action, type, extras?.get(Intent.EXTRA_STREAM),
        clipData?.let { clip -> (0 until clip.itemCount).asSequence().mapNotNull { contentUri(clip.getItemAt(it).uri) } }
            ?: emptySequence(),
        getCharSequenceExtra(Intent.EXTRA_TEXT), ::contentUri,
    )

    private fun contentUri(value: Any?) = (value as? Uri)?.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT && !it.authority.isNullOrBlank() }
}
