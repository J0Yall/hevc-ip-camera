package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Converts a finished H.264 MP4 recording into an H.265/HEVC MP4 in place.
 *
 * Design intent: the live streaming pipeline (RTSP / MJPEG / browser H.264 playback) is left
 * completely untouched. Recordings are still produced by the shared H.264 hardware encoder
 * exactly as before; only after a clip is finalized do we transcode that finished file from
 * AVC to HEVC. This keeps the live camera path stable while still delivering HEVC files on disk.
 *
 * The transcode is done with Jetpack Media3 [Transformer], which uses the device hardware
 * codecs and is the officially supported way to export HEVC.
 */
object HevcTranscoder {
    private const val TAG = "HevcTranscoder"
    private const val TIMEOUT_MS = 10 * 60 * 1000L // 10 minutes for long clips

    /**
     * Transcode the recording identified by [relativePath] to HEVC, replacing the original
     * file in place on success. On any failure the original H.264 file is left untouched,
     * so a codec problem on a given device degrades gracefully to a valid (H.264) recording.
     *
     * @return true if the file on disk is now HEVC, false if it remains H.264.
     */
    fun transcodeToHevc(context: Context, relativePath: String): Boolean {
        val appContext = context.applicationContext
        val open = RecordingsHelper.open(appContext, relativePath) ?: run {
            Log.w(TAG, "transcode: cannot open $relativePath")
            return false
        }

        val input = File.createTempFile("hevc_in_", ".mp4", appContext.cacheDir)
        val output = File.createTempFile("hevc_out_", ".mp4", appContext.cacheDir)
        try {
            open.stream.use { inputStream ->
                input.outputStream().use { out -> inputStream.copyTo(out, 64 * 1024) }
            }

            if (!transcodeFile(appContext, input, output)) return false
            if (!output.exists() || output.length() <= 0L) {
                Log.w(TAG, "transcode: empty output for $relativePath")
                return false
            }

            // Replace the finalized recording in place, keeping the same relative path
            // (and therefore the same name shown in the web gallery / API).
            val replaced = RecordingsHelper.replaceWithFile(appContext, relativePath, output)
            if (!replaced) {
                Log.w(TAG, "transcode: failed to write back $relativePath")
                return false
            }
            Log.i(TAG, "transcode: $relativePath -> HEVC (${output.length()} bytes)")
            return true
        } catch (e: Exception) {
            Log.w(TAG, "transcode failed for $relativePath: ${e.message}")
            return false
        } finally {
            try { if (input.exists()) input.delete() } catch (_: Exception) {}
            try { if (output.exists()) output.delete() } catch (_: Exception) {}
        }
    }

    /**
     * Runs Media3 Transformer on two plain files and blocks until it completes.
     *
     * Transformer must be created AND started on the same thread (its "application thread"),
     * and its listener callbacks are delivered on that thread's Looper. So we build/start it
     * on the main thread and block this worker thread on [latch] — the main thread stays free
     * to deliver the completion callback, avoiding a deadlock.
     */
    private fun transcodeFile(context: Context, input: File, output: File): Boolean {
        val latch = CountDownLatch(1)
        var succeeded = false
        var failure: ExportException? = null
        var startError: Exception? = null
        var transformerRef: Transformer? = null

        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.post {
            try {
                val transformer = Transformer.Builder(context)
                    .setVideoMimeType(MimeTypes.VIDEO_H265)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition,
                                                 exportResult: ExportResult) {
                            succeeded = true
                            latch.countDown()
                        }

                        override fun onError(composition: Composition,
                                             exportResult: ExportResult,
                                             exportException: ExportException) {
                            failure = exportException
                            latch.countDown()
                        }
                    })
                    .build()
                transformerRef = transformer
                transformer.start(MediaItem.fromUri(Uri.fromFile(input)), output.absolutePath)
            } catch (e: Exception) {
                startError = e
                latch.countDown()
            }
        }

        val finished = latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (!finished) {
            Log.w(TAG, "transcode: timeout, cancelling")
            mainHandler.post {
                try { transformerRef?.cancel() } catch (_: Exception) {}
            }
            return false
        }
        if (startError != null) {
            Log.w(TAG, "transcode: start failed: ${startError?.message}")
            return false
        }
        if (!succeeded) {
            Log.w(TAG, "transcode: encoder error: $failure")
        }
        return succeeded
    }
}
