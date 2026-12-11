package com.sharely.share.ui.main

import android.annotation.SuppressLint
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.text.format.DateUtils
import android.view.MotionEvent
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import com.sharely.share.R
import com.sharely.share.data.VOICE_NOTE_MAX_BYTES
import com.sharely.share.data.VOICE_NOTE_MAX_MILLIS
import com.sharely.share.data.repository.deletePrivateMedia
import com.sharely.share.databinding.ViewVoiceComposerBinding
import com.sharely.share.ui.view.applyBouncyTap
import com.sharely.share.ui.view.dp
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/** The microphone belongs to the visible composer. Only a finished recording can move to a sharing session. */
internal class VoiceNoteComposer(
    private val ui: ViewVoiceComposerBinding,
    private val scope: CoroutineScope,
    private val directory: File,
    @param:StringRes private val idleHint: Int,
    private val hasMicPermission: () -> Boolean,
    private val destination: () -> ((File) -> Boolean)?,
    private val onRecordingChanged: () -> Unit,
    private val message: (Int) -> Unit,
) {
    private class Capture(
        val file: File,
        val byTouch: Boolean,
        val deliver: (File) -> Boolean,
        var recorder: MediaRecorder?,
        val startedAt: Long,
    )

    private var capture: Capture? = null
    private var ticker: Job? = null
    private var startX = 0f
    private val slideDistance = ui.root.dp(72f)
    val isRecording get() = capture != null // Includes the capped recording awaiting release.

    init {
        ui.voiceHint.setText(idleHint)
        // performClick is a start/send alternative for a keyboard, switch access, or screen reader.
        ui.microphone.setOnClickListener { if (isRecording) send() else start(byTouch = false) }
        ui.microphone.applyBouncyTap(::hold)
    }

    private fun hold(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                if (!isRecording) start(byTouch = true)
                if (capture?.byTouch == true) ui.microphone.parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> if (capture?.byTouch == true && slidAway(event)) cancel(announce = true)
            MotionEvent.ACTION_UP -> {
                if (capture?.byTouch == true && slidAway(event)) cancel(announce = true) else if (isRecording) send()
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> if (capture?.byTouch == true) cancel()
        }
        return true
    }

    private fun slidAway(event: MotionEvent) = abs(event.rawX - startX) >= slideDistance

    @SuppressLint("MissingPermission") // The permission check happens before the recorder is opened.
    @Suppress("DEPRECATION") // MediaRecorder(Context) was introduced in Android 12.
    private fun start(byTouch: Boolean) {
        val deliver = destination() ?: return
        if (!hasMicPermission()) return
        var file: File? = null
        var recorder: MediaRecorder? = null
        try {
            if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw IOException("No recording directory")
            val output = File.createTempFile("note-", ".m4a", directory).also { file = it }
            val activeRecorder = (if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ui.root.context) else MediaRecorder()).also { recorder = it }
            with(activeRecorder) {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioChannels(1)
                setAudioSamplingRate(44_100)
                setAudioEncodingBitRate(64_000)
                setMaxDuration(VOICE_NOTE_MAX_MILLIS)
                setMaxFileSize(VOICE_NOTE_MAX_BYTES)
                setOutputFile(output.absolutePath)
                prepare()
                start()
            }
            val current = Capture(output, byTouch, deliver, activeRecorder, SystemClock.elapsedRealtime())
            capture = current
            activeRecorder.setOnErrorListener { _, _, _ ->
                if (capture === current) cancel(R.string.voice_record_failed)
            }
            activeRecorder.setOnInfoListener { _, what, _ ->
                if (capture === current && (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED ||
                        what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED)
                ) reachLimit(current)
            }
            render(current)
            onRecordingChanged()
            ticker = scope.launch {
                while (capture === current && current.recorder != null) {
                    val elapsed = SystemClock.elapsedRealtime() - current.startedAt
                    if (elapsed >= VOICE_NOTE_MAX_MILLIS) {
                        reachLimit(current)
                        break
                    }
                    renderTime(elapsed)
                    delay(minOf(250L, VOICE_NOTE_MAX_MILLIS - elapsed))
                }
            }
        } catch (_: Exception) {
            if (capture != null) cancel(R.string.voice_record_failed) else {
                release(recorder)
                file?.let(::deletePrivateMedia)
                message(R.string.voice_record_failed)
            }
        }
    }

    private fun reachLimit(current: Capture) {
        if (current.recorder == null) return
        if (!seal(current, atLimit = true)) return cancel(R.string.voice_record_failed)
        renderTime((SystemClock.elapsedRealtime() - current.startedAt).coerceAtMost(VOICE_NOTE_MAX_MILLIS.toLong()))
        render(current)
    }

    private fun send() {
        val current = capture ?: return
        val elapsed = SystemClock.elapsedRealtime() - current.startedAt
        if (elapsed < MIN_RECORDING_MILLIS) return cancel(R.string.voice_too_short)
        reset()
        if (!seal(current, atLimit = elapsed >= VOICE_NOTE_MAX_MILLIS)) {
            deletePrivateMedia(current.file)
            message(R.string.voice_record_failed)
            return
        }
        val accepted = try { current.deliver(current.file) } catch (_: Exception) { false }
        if (!accepted) {
            deletePrivateMedia(current.file)
            message(R.string.voice_send_failed)
        }
    }

    private fun seal(current: Capture, atLimit: Boolean): Boolean {
        val recorder = current.recorder ?: return true
        current.recorder = null
        val stopped = runCatching { recorder.stop() }.isSuccess
        release(recorder)
        if (current.file.length() !in 1..VOICE_NOTE_MAX_BYTES) return false
        // Some recorders finalize themselves at the native cap before posting their callback.
        return stopped || (atLimit && hasFinalizedAudio(current.file))
    }

    private fun hasFinalizedAudio(file: File): Boolean {
        val metadata = MediaMetadataRetriever()
        return try {
            metadata.setDataSource(file.absolutePath)
            val duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            duration != null && duration in MIN_RECORDING_MILLIS..(VOICE_NOTE_MAX_MILLIS + AAC_PADDING_MILLIS) &&
                metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
        } catch (_: Exception) {
            false
        } finally {
            runCatching { metadata.release() }
        }
    }

    fun cancel(announce: Boolean = false) = cancel(if (announce) R.string.voice_cancelled else null)

    private fun cancel(@StringRes feedback: Int?) {
        val current = capture ?: return
        reset()
        release(current.recorder)
        deletePrivateMedia(current.file)
        feedback?.let(message)
    }

    private fun reset() {
        capture = null
        ticker?.cancel()
        ticker = null
        ui.microphone.parent?.requestDisallowInterceptTouchEvent(false)
        render(null)
        onRecordingChanged()
    }

    private fun release(recorder: MediaRecorder?) {
        if (recorder == null) return
        recorder.setOnErrorListener(null)
        recorder.setOnInfoListener(null)
        runCatching { recorder.release() }
    }

    private fun render(current: Capture?) = with(ui) {
        val capped = current != null && current.recorder == null
        microphone.isSelected = current != null
        voiceMeter.isVisible = current != null
        recordingWave.isVisible = current != null && !capped
        voiceTitle.setText(when {
            capped -> R.string.voice_ready
            current != null -> R.string.voice_recording
            else -> R.string.voice_hold
        })
        voiceHint.setText(when (current?.byTouch) {
            true -> R.string.voice_recording_hint
            false -> R.string.voice_recording_accessible
            null -> idleHint
        })
        microphone.contentDescription = root.context.getString(if (current == null) R.string.voice_hold_description else R.string.voice_activate_send)
        if (current != null && !capped) renderTime(0L)
    }

    private fun renderTime(elapsed: Long) {
        val label = DateUtils.formatElapsedTime(elapsed / 1000L)
        if (ui.voiceTimer.text != label) ui.voiceTimer.text = label
    }

    private companion object {
        const val MIN_RECORDING_MILLIS = 500L
        const val AAC_PADDING_MILLIS = 64L
    }
}
