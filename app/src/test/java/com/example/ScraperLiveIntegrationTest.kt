package com.example

import com.example.data.AnichinScraper
import com.example.data.DonghubScraper
import com.example.data.MultiSourceAnimeRepository
import com.example.data.SamehadakuScraper
import com.example.data.ScheduleRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pengujian integrasi jaringan live ke sumber scraper produksi.
 * Di-ignore pada suite unit test CI default agar build deterministik & tidak bergantung jaringan luar.
 */
@Ignore("Live network integration test — jalankan manual saat memverifikasi domain scraper aktif")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class ScraperLiveIntegrationTest {

    @Test
    fun `test live scraping pipeline end-to-end audit`() = runBlocking {
        val sb = StringBuilder()
        val repo = MultiSourceAnimeRepository()
        val scheduleRepo = ScheduleRepository()

        val samehadakuUpdates = SamehadakuScraper.fetchLatestUpdates(1)
        val donghubUpdates = DonghubScraper.fetchLatestUpdates(1)
        val anichinUpdates = AnichinScraper.fetchLatestUpdates(1)
        val combinedUpdates = repo.getLatestUpdates(12000L)
        val donghubSchedule = DonghubScraper.fetchSchedule()
        val combinedSchedule = scheduleRepo.getReleaseSchedule()

        sb.append("Samehadaku updates: ${samehadakuUpdates.size} (base=${SamehadakuScraper.BASE_URL})\n")
        sb.append("Donghub/Donghive updates: ${donghubUpdates.size} (base=${DonghubScraper.BASE_URL})\n")
        sb.append("Anichin updates: ${anichinUpdates.size} (base=${AnichinScraper.BASE_URL})\n")
        sb.append("Combined deduplicated updates: ${combinedUpdates.size}\n")
        sb.append("Donghub schedule days: ${donghubSchedule.size}\n")
        sb.append("Combined schedule days: ${combinedSchedule.size}\n")

        println(sb.toString())

        assertTrue("Expected Samehadaku updates > 0", samehadakuUpdates.isNotEmpty())
        assertTrue("Expected Donghub/Donghive updates > 0", donghubUpdates.isNotEmpty())
        assertTrue("Expected Combined updates > 0", combinedUpdates.isNotEmpty())
        assertTrue("Expected Combined schedule > 0", combinedSchedule.isNotEmpty())
    }
}
