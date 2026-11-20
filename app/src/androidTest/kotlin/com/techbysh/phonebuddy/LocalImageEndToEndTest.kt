package com.techbysh.phonebuddy

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.techbysh.phonebuddy.core.model.ImageMode
import com.techbysh.phonebuddy.core.model.JobSpec
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.modelmanager.DownloadState
import com.techbysh.phonebuddy.core.storage.ImageJobEntity
import com.techbysh.phonebuddy.feature.image.ImageJobService
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.ByteArrayOutputStream

/** On-device image generation through the production graph: catalog → router → queue → sd.cpp. */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class LocalImageEndToEndTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val app = EntryPointAccessors.fromApplication(ctx, IntegrationEntryPoint::class.java)
    private val modelId = "sdxs-512-dreamshaper-q8"

    private suspend fun awaitJob(id: String, timeoutMs: Long = 6 * 60_000): ImageJobEntity = withTimeout(timeoutMs) {
        while (true) {
            val j = app.images().jobs.first().first { it.id == id }
            if (j.state in setOf(ImageJobService.STATE_DONE, ImageJobService.STATE_FAILED, ImageJobService.STATE_CANCELLED)) return@withTimeout j
            delay(500)
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }

    private suspend fun result(j: ImageJobEntity): Bitmap {
        val bytes = app.images().result(j.resultPath!!)!!
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    private fun png(b: Bitmap) = ByteArrayOutputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it); it.toByteArray() }

    private suspend fun generated(): Bitmap {
        val done = app.images().jobs.first().firstOrNull { it.state == ImageJobService.STATE_DONE && it.resultPath != null }
        return if (done != null) result(done) else Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.DKGRAY) }
    }

    @Test fun a_downloadsSdxsFromCatalog() = runBlocking {
        if (app.models().installed.value.none { it.id == modelId }) {
            app.settings().updatePolicy { it.copy(wifiOnlyDownloads = false) }
            app.models().install(modelId)
            withTimeout(20 * 60_000) {
                while (app.models().installed.value.none { it.id == modelId }) {
                    (app.models().downloads.first()[modelId] as? DownloadState.Failed)?.let { error("download failed: ${it.message}") }
                    delay(1_000)
                }
            }
        }
        val m = app.models().installed.value.first { it.id == modelId }
        assertEquals(682847200L, m.sizeBytes)
        assertEquals(1, m.imagePreset!!.steps)
        withTimeout(30_000) { while (app.images().imageModels.first().none { it.model.id == modelId }) { app.registry().refresh(); delay(500) } }
    }

    @Test fun b_txt2imgRunsOnDeviceViaRouter() = runBlocking {
        app.settings().updatePolicy { it.copy(deferImageBatchesUntilCharging = false) }
        val t0 = System.currentTimeMillis()
        val id = app.images().submit(JobSpec(ImageMode.TXT2IMG, "a red vintage car parked on a cobblestone street, golden hour", seed = 11), 1, highQuality = false, deferUntilCharging = false).single()
        val j = awaitJob(id)
        assertEquals(j.error, ImageJobService.STATE_DONE, j.state)
        assertEquals(Tier.ON_DEVICE.name, j.tier)
        assertEquals("CPU", j.backend)
        val bmp = result(j)
        assertEquals(512, bmp.width)
        Bench.record(ctx, "local_image_txt2img", mapOf("model" to modelId, "jobMs" to j.durationMs, "wallMs" to System.currentTimeMillis() - t0, "thermal" to Bench.thermal(ctx)))
    }

    @DeepTest
    @Test fun c_img2imgInpaintOutpaintWork() = runBlocking {
        val src = generated()
        val init = png(src)
        val mask = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888).also { m ->
            Canvas(m).apply { drawColor(Color.BLACK); drawRect(0f, 0f, m.width.toFloat(), m.height / 3f, Paint().apply { color = Color.WHITE }) }
        }
        val cases = listOf(
            JobSpec(ImageMode.IMG2IMG, "the same scene at night with neon lights", initImage = init, strength = 0.6f, seed = 3),
            JobSpec(ImageMode.INPAINT, "a dramatic purple sunset sky", initImage = init, mask = png(mask), seed = 4),
            JobSpec(ImageMode.OUTPAINT, "wide street scene, buildings", initImage = init, outpaintPadding = 96, seed = 5),
        )
        for (spec in cases) {
            val id = app.images().submit(spec, 1, false, false).single()
            val j = awaitJob(id)
            assertEquals("${spec.mode}: ${j.error}", ImageJobService.STATE_DONE, j.state)
            val out = result(j)
            assertEquals(src.width, out.width)
            if (spec.mode == ImageMode.INPAINT) {
                // Unmasked bottom area must be (nearly) unchanged; masked top must change.
                assertTrue("bottom should be preserved", meanDiff(src, out, src.height * 2 / 3, src.height) < 25.0)
                assertTrue("top should change", meanDiff(src, out, 0, src.height / 3) > 10.0)
            }
            Bench.record(ctx, "local_image_${spec.mode.name.lowercase()}", mapOf("jobMs" to j.durationMs, "thermal" to Bench.thermal(ctx)))
        }
    }

    @Test fun d_cancelStopsLocalJob() = runBlocking {
        // Let any job left over from an earlier run finish so this one starts promptly.
        withTimeout(5 * 60_000) { while (app.images().jobs.first().any { it.state == ImageJobService.STATE_RUNNING || it.state == ImageJobService.STATE_QUEUED }) delay(500) }
        val id = app.images().submit(JobSpec(ImageMode.TXT2IMG, "a lighthouse in a storm", seed = 9), 1, false, false).single()
        withTimeout(120_000) { while (app.images().jobs.first().first { it.id == id }.state != ImageJobService.STATE_RUNNING) delay(200) }
        delay(3_000)
        val t0 = System.currentTimeMillis()
        app.images().cancelQueued(id)
        val j = awaitJob(id, 5_000) // shown as cancelled immediately
        assertEquals(ImageJobService.STATE_CANCELLED, j.state)
        val shownMs = System.currentTimeMillis() - t0
        // The uninterruptible step finishes in the background; it must not overwrite the cancel.
        withTimeout(120_000) { while (app.images().jobs.first().any { it.state == ImageJobService.STATE_RUNNING }) delay(500) }
        val after = app.images().jobs.first().first { it.id == id }
        assertEquals(ImageJobService.STATE_CANCELLED, after.state)
        assertEquals(null, after.resultPath)
        Bench.record(ctx, "local_image_cancel", mapOf("msToShownCancelled" to shownMs, "msUntilEngineFree" to System.currentTimeMillis() - t0))
    }

    @Test fun e_contentFilterRefusesExplicitPrompt() = runBlocking {
        app.settings().updatePolicy { it.copy(nsfwFilter = true) }
        val e = runCatching { app.images().submit(JobSpec(ImageMode.TXT2IMG, "a naked person"), 1, false, false) }.exceptionOrNull()
        assertNotNull(e)
        assertTrue(e!!.message!!.contains("content filter"))
    }

    @Test fun f_upscaleWithoutUpscalerFailsClearly() = runBlocking {
        val hasUpscaler = app.models().installed.value.any { it.id == "realesrgan-x4plus" }
        org.junit.Assume.assumeTrue(!hasUpscaler)
        // Routing refuses up front (no engine offers UPSCALE) with a message naming the fix.
        val e = runCatching { app.images().submit(JobSpec(ImageMode.UPSCALE, "", initImage = png(generated())), 1, false, false) }.exceptionOrNull()
        assertNotNull(e)
        assertTrue(e!!.message.orEmpty(), e.message.orEmpty().contains("upscaler", ignoreCase = true))
    }

    private fun meanDiff(a: Bitmap, b: Bitmap, y0: Int, y1: Int): Double {
        var sum = 0L
        var n = 0
        for (y in y0 until y1 step 4) for (x in 0 until a.width step 4) {
            val p = a.getPixel(x, y); val q = b.getPixel(x, y)
            sum += Math.abs(Color.red(p) - Color.red(q)) + Math.abs(Color.green(p) - Color.green(q)) + Math.abs(Color.blue(p) - Color.blue(q))
            n += 3
        }
        return sum.toDouble() / n
    }
}
