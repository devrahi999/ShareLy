package com.sharely.share.ui.main

import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.text.format.DateUtils
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.SeekBar
import android.widget.VideoView
import androidx.core.view.isVisible
import com.sharely.share.R
import com.sharely.share.databinding.DialogPendingFilePreviewBinding
import com.sharely.share.databinding.ViewAudioControlsBinding
import com.sharely.share.ui.view.onBouncyClick
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Keep playback alive only while the preview is started. Returning signals that playback failed. */
internal suspend fun previewPendingVideo(ui: DialogPendingFilePreviewBinding, file: File, windowManager: WindowManager, secure: Boolean) {
    val frame = ui.videoFrame
    val video = VideoView(frame.context)
    if (secure) video.setSecure(true)
    // Use a fresh anchor so the native controller's layout listener can't outlive this playback in the preview layout.
    val anchor = FrameLayout(frame.context).apply {
        addView(video, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
    }
    val failed = CompletableDeferred<Unit>()
    val handler = Handler(video.context.mainLooper)
    // Don't release the player from inside VideoView's own prepared/surface callbacks.
    val reportFailure = Runnable { failed.complete(Unit) }
    fun guard(action: () -> Unit) {
        try {
            action()
        } catch (_: RuntimeException) {
            handler.post(reportFailure)
        } catch (_: OutOfMemoryError) {
            handler.post(reportFailure)
        }
    }

    // Android 7 in particular relies on the parent WindowManager to supply the controller panel's token.
    val controller = object : MediaController(object : ContextWrapper(video.context) {
        override fun getSystemService(name: String): Any? =
            if (name == Context.WINDOW_SERVICE) windowManager else super.getSystemService(name)
    }) {
        override fun show(timeout: Int) {
            if (video.windowToken != null && video.isShown && !failed.isCompleted) guard { super.show(timeout) }
        }
    }
    val showControls = Runnable { controller.show(0) }
    val uri = Uri.fromFile(file)
    val source = object : SurfaceHolder.Callback {
        // Set the URI after VideoView has its surface so player setup is inside the error guard.
        override fun surfaceCreated(holder: SurfaceHolder) = guard { video.setVideoURI(uri) }
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
        override fun surfaceDestroyed(holder: SurfaceHolder) = guard { video.setVideoURI(null) }
    }
    try {
        video.setMediaController(controller)
        video.setOnPreparedListener {
            guard {
                ui.previewLoading.isVisible = false
                video.seekTo(1) // Display the first frame without autoplaying received media.
                video.post(showControls)
            }
        }
        video.setOnErrorListener { _, _, _ -> handler.post(reportFailure); true }
        video.holder.addCallback(source)
        frame.addView(anchor, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        frame.isVisible = true
        failed.await()
    } finally {
        handler.removeCallbacks(reportFailure)
        video.removeCallbacks(showControls)
        video.holder.removeCallback(source)
        video.setOnPreparedListener(null)
        try {
            video.setMediaController(null) // Hides the old controller.
            video.setVideoURI(null)
        } finally {
            try {
                video.suspend() // Releases the player even if preparation or decoding failed.
            } finally {
                video.setOnErrorListener(null)
                frame.removeView(anchor)
                frame.isVisible = false
            }
        }
    }
}

internal suspend fun previewPendingAudio(
    controls: ViewAudioControlsBinding, file: File, startPlaying: Boolean = false, onReady: () -> Unit,
): Unit = coroutineScope {
    val context = controls.root.context
    val player = MediaPlayer()
    val failed = CompletableDeferred<Unit>()
    var ready = false
    var duration = 0
    var dragging = false

    fun setPlaying(playing: Boolean) = with(controls.playPause) {
        setImageResource(if (playing) R.drawable.ic_preview_pause else R.drawable.ic_preview_play)
        contentDescription = context.getString(if (playing) R.string.incoming_preview_pause else R.string.incoming_preview_play)
    }

    fun renderTime(position: Int) {
        val label = context.getString(R.string.incoming_preview_timeline,
            DateUtils.formatElapsedTime(position / 1000L), DateUtils.formatElapsedTime(duration / 1000L))
        if (controls.playbackTime.text != label) controls.playbackTime.text = label
    }

    fun usePlayer(action: MediaPlayer.() -> Unit) {
        if (!ready || failed.isCompleted) return
        try { player.action() } catch (_: RuntimeException) { failed.complete(Unit) }
    }

    try {
        controls.playPause.isEnabled = false
        controls.playbackSeek.isEnabled = false
        setPlaying(false)
        player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
        player.setOnErrorListener { _, _, _ -> failed.complete(Unit); true }
        player.setOnPreparedListener { prepared ->
            ready = true
            usePlayer {
                duration = prepared.duration.coerceAtLeast(0)
                controls.playbackSeek.max = duration
                controls.playbackSeek.progress = 0
                controls.playbackSeek.isEnabled = duration > 0
                controls.playPause.isEnabled = true
                renderTime(0)
                controls.root.isVisible = true
                onReady()
                if (startPlaying) {
                    start()
                    setPlaying(true)
                }
            }
        }
        player.setOnCompletionListener {
            setPlaying(false)
            if (!dragging) {
                controls.playbackSeek.progress = duration
                renderTime(duration)
            }
        }
        controls.playPause.onBouncyClick {
            usePlayer {
                val startPlayback = !isPlaying
                if (startPlayback) start() else pause()
                setPlaying(startPlayback)
            }
        }
        controls.playbackSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar) { dragging = true }

            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                renderTime(progress)
                if (!dragging) usePlayer { seekTo(progress) } // Keyboard and accessibility adjustments.
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                dragging = false
                usePlayer { seekTo(seekBar.progress) }
            }
        })
        file.inputStream().use { player.setDataSource(it.fd) }
        player.prepareAsync()

        val ticker = launch {
            while (true) {
                delay(250)
                if (!dragging) usePlayer {
                    if (isPlaying) {
                        val position = currentPosition.coerceIn(0, duration)
                        controls.playbackSeek.progress = position
                        renderTime(position)
                    }
                }
            }
        }
        try { failed.await() } finally { ticker.cancel() }
    } finally {
        controls.playPause.setOnClickListener(null)
        controls.playbackSeek.setOnSeekBarChangeListener(null)
        player.setOnPreparedListener(null)
        player.setOnCompletionListener(null)
        player.setOnErrorListener(null)
        try {
            player.release()
        } finally {
            controls.root.isVisible = false
        }
    }
}
