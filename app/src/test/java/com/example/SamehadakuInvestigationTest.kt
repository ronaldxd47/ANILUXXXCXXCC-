package com.example

import com.example.data.SamehadakuScraper
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class SamehadakuInvestigationTest {

    @Test
    fun testSamehadakuLiveFetch() = runBlocking {
        println("=== PROBING SAMEHADAKU ===")
        val updates = SamehadakuScraper.fetchLatestUpdates(1)
        println("Updates count: ${updates.size}")
        if (updates.isNotEmpty()) {
            val first = updates.first()
            println("First anime: ${first.title} -> ${first.link}")
            val ep = SamehadakuScraper.fetchEpisodeDetail(first.link)
            println("Episode: ${ep?.title}")
            println("Stream Embeds: ${ep?.streamEmbeds?.size}")
            ep?.streamEmbeds?.forEachIndexed { idx, s ->
                println("  Embed #$idx: [${s.serverName}] -> ${s.iframeUrl}")
            }
            println("Downloads: ${ep?.downloads?.size}")
            ep?.downloads?.forEach { dl ->
                println("  DL: ${dl.resolution} -> ${dl.links.map { "${it.host}:${it.url}" }}")
            }
        }
    }
}
