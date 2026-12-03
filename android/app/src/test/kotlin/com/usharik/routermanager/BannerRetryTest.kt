package com.usharik.routermanager

import org.junit.Assert.assertEquals
import org.junit.Test

/** Повторы загрузки баннера: сворачивания приложения не расходуют попытки и не роняют его (Crashlytics, gm.a). */
class BannerRetryTest {
    private val posted = mutableListOf<Pair<Long, () -> Unit>>()
    private val retry = BannerRetry({ delay, block -> posted += delay to block }, { posted.clear() })

    private fun fire() { val (_, block) = posted.removeAt(0); block() }

    @Test fun pauseAndResumeKeepTheSameDelay() {
        retry.failed {}
        repeat(20) {
            retry.pause()
            retry.resume()
        }
        assertEquals(listOf(BannerRetry.DELAYS_MS[0]), posted.map { it.first })
    }

    @Test fun stopsAfterAllDelaysEvenWithResumes() {
        var loads = 0
        repeat(10) {
            retry.failed { loads++ }
            retry.pause()
            retry.resume()
            if (posted.isNotEmpty()) fire()
        }
        assertEquals(BannerRetry.DELAYS_MS.size, loads)
        retry.pause()
        retry.resume()
        assertEquals(0, posted.size)
    }

    @Test fun delaysGrowAndResetAfterSuccess() {
        retry.failed {}; assertEquals(3_000L, posted.single().first); fire()
        retry.failed {}; assertEquals(10_000L, posted.single().first); fire()
        retry.reset()
        retry.failed {}; assertEquals(3_000L, posted.single().first)
    }
}
