package com.ricklearns.neon.voice

import com.ricklearns.neon.SttStatus
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LocalSttTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun LocalStt.awaitState(expected: SttStatus) {
        val until = System.nanoTime() + 2_000_000_000
        while (status() != expected && System.nanoTime() < until) Thread.sleep(2)
        assertEquals(expected, status())
    }

    private fun install(dir: File) {
        for (name in listOf("encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt")) {
            File(dir, "base.en-$name").writeText("test")
        }
    }

    @Test fun missingThenDownloadsLoadsReleasesAndDoesNotResurrect() {
        val external = tmp.newFolder()
        val internal = tmp.newFolder()
        val scanned = CountDownLatch(1)
        val loading = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val closed = AtomicInteger()
        val stt = LocalStt({
            val dirs = if (scanned.count != 0L) listOf(external) else listOf(external, internal)
            scanned.countDown()
            dirs
        }) { dir ->
            assertEquals(internal, dir)
            loading.countDown()
            ready.await(2, TimeUnit.SECONDS)
            object : RecognitionEngine {
                override fun decode(samples: FloatArray, sampleRate: Int): String {
                    assertEquals(16000, sampleRate)
                    assertArrayEquals(floatArrayOf(-1f, 0.5f), samples, 0f)
                    return "decoded"
                }
                override fun close() { closed.incrementAndGet() }
            }
        }
        try {
            assertTrue(scanned.await(2, TimeUnit.SECONDS))
            assertEquals(SttStatus.MISSING, stt.status())
            assertNull(stt.transcribePcm16(byteArrayOf()))
            install(internal)
            stt.reloadAsync()
            assertTrue(loading.await(2, TimeUnit.SECONDS))
            assertEquals(SttStatus.LOADING, stt.status())
            ready.countDown()
            stt.awaitState(SttStatus.READY)
            assertEquals("decoded", stt.transcribePcm16(byteArrayOf(0, -128, 0, 64)))
        } finally { ready.countDown(); stt.release() }
        stt.reloadAsync()
        stt.release()
        assertEquals(1, closed.get())
        assertEquals(SttStatus.MISSING, stt.status())
        assertNull(stt.transcribePcm16(byteArrayOf()))
    }

    @Test fun failedLoadCanRetryAndDecodeFailureAllowsFallback() {
        val dir = tmp.newFolder()
        install(dir)
        var first = true
        val stt = LocalStt({ listOf(dir) }) {
            if (first) { first = false; error("load failed") }
            object : RecognitionEngine {
                override fun decode(samples: FloatArray, sampleRate: Int): String = error("decode failed")
                override fun close() {}
            }
        }
        try {
            stt.awaitState(SttStatus.FAILED)
            stt.reloadAsync()
            stt.awaitState(SttStatus.READY)
            assertNull(stt.transcribePcm16(byteArrayOf(0, 0)))
            assertEquals(SttStatus.FAILED, stt.status())
        } finally { stt.release() }
    }
}
