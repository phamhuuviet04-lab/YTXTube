package com.tensei.ytxtube

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommendationEngineTest {

    private fun sampleVideo(
        id: String,
        title: String,
        channel: String,
        channelId: String? = null,
        views: Long = 50_000L,
        durationSec: Long = 600L,
        isShort: Boolean = false,
    ) = VideoItem(
        id = id,
        title = title,
        channel = channel,
        channelUrl = channelId?.let { "https://www.youtube.com/channel/$it" },
        thumbnail = null,
        avatar = null,
        durationSec = durationSec,
        views = views,
        uploaded = "1 day ago",
        isShort = isShort,
    )

    @Test
    fun parseHomeChipsExtractsYouTubeTopicBar() {
        val json = JSONObject(
            """
            {
              "contents": {
                "twoColumnBrowseResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "content": {
                        "richGridRenderer": {
                          "header": {
                            "feedFilterChipBarRenderer": {
                              "contents": [
                                {
                                  "chipCloudChipRenderer": {
                                    "text": { "runs": [{ "text": "All" }] },
                                    "isSelected": true
                                  }
                                },
                                {
                                  "chipCloudChipRenderer": {
                                    "text": { "runs": [{ "text": "Gaming" }] },
                                    "isSelected": false,
                                    "navigationEndpoint": {
                                      "continuationCommand": { "token": "CHIP_TOKEN_GAMING_1234567890" }
                                    }
                                  }
                                },
                                {
                                  "chipCloudChipRenderer": {
                                    "text": { "simpleText": "Kotlin" },
                                    "isSelected": false,
                                    "navigationEndpoint": {
                                      "continuationCommand": { "token": "CHIP_TOKEN_KOTLIN_1234567890" }
                                    }
                                  }
                                }
                              ]
                            }
                          }
                        }
                      }
                    }
                  }]
                }
              }
            }
            """.trimIndent(),
        )

        val chips = RecommendationEngine.parseHomeChips(json)
        assertEquals(3, chips.size)
        assertEquals("All", chips[0].label)
        assertNull(chips[0].token)
        assertTrue(chips[0].isSelected)

        assertEquals("Gaming", chips[1].label)
        assertEquals("CHIP_TOKEN_GAMING_1234567890", chips[1].token)
        assertFalse(chips[1].isSelected)

        assertEquals("Kotlin", chips[2].label)
        assertEquals("CHIP_TOKEN_KOTLIN_1234567890", chips[2].token)
    }

    @Test
    fun extractInterestTokensFiltersStopWordsAndPreservesMultilingualKeywords() {
        val history = listOf(
            sampleVideo("aaaaaaaaaaa", "Hướng dẫn lập trình Android Jetpack Compose cơ bản", "Dev VN"),
            sampleVideo("bbbbbbbbbbb", "Official Video 4K - Lofi Chill Beats for Coding", "Lofi Girl"),
        )
        val queries = listOf("kotlin coroutines tutorial")

        val tokens = RecommendationEngine.extractInterestTokens(history, queries)
        assertTrue("kotlin" in tokens)
        assertTrue("coroutines" in tokens)
        assertTrue("android" in tokens)
        assertTrue("compose" in tokens)
        assertFalse("official" in tokens)
        assertFalse("video" in tokens)
        assertFalse("4k" in tokens)
    }

    @Test
    fun rankAndInterleaveExcludesWatchedBoostsCoOccurrenceAndEnforcesDiversity() {
        val watched = setOf("watched0001")
        val affinity = mapOf("UCfavChannel000000000001" to 5.0)
        val tokens = setOf("kotlin", "compose", "android")

        val multiHit = sampleVideo("vidMulti001", "Kotlin Compose Architecture Deep Dive", "Channel A", "UCchanA0000000000000001")
        val watchedVid = sampleVideo("watched0001", "Already Watched Kotlin Video", "Channel A", "UCchanA0000000000000001")
        val shortVid = sampleVideo("vidShort001", "Quick Short", "Channel B", durationSec = 30L, isShort = true)
        val fav1 = sampleVideo("vidFav00001", "Android Performance Tips", "Fav Channel", "UCfavChannel000000000001")
        val fav2 = sampleVideo("vidFav00002", "Android Build Speed", "Fav Channel", "UCfavChannel000000000001")
        val fav3 = sampleVideo("vidFav00003", "Android Third Video Should Be Capped", "Fav Channel", "UCfavChannel000000000001")
        val other = sampleVideo("vidOther001", "Random Cooking Recipe", "Chef X", "UCchanX0000000000000001")

        val candidates = listOf(
            RecommendationEngine.ScoredCandidate(watchedVid, 10.0),
            RecommendationEngine.ScoredCandidate(shortVid, 10.0),
            RecommendationEngine.ScoredCandidate(multiHit, 3.0),
            RecommendationEngine.ScoredCandidate(multiHit, 3.0), // Appears in 2 related lists
            RecommendationEngine.ScoredCandidate(fav1, 3.5),
            RecommendationEngine.ScoredCandidate(fav2, 3.4),
            RecommendationEngine.ScoredCandidate(fav3, 3.3),
            RecommendationEngine.ScoredCandidate(other, 2.0),
        )

        val ranked = RecommendationEngine.rankAndInterleave(
            candidates = candidates,
            watchedIds = watched,
            channelAffinity = affinity,
            interestTokens = tokens,
            maxPerChannel = 2,
        )

        assertFalse("Watched video must be excluded", ranked.any { it.id == "watched0001" })
        assertFalse("Short must be excluded from main video feed", ranked.any { it.id == "vidShort001" })
        assertEquals("Multi-hit + keyword-matched video should rank #1", "vidMulti001", ranked.first().id)
        assertEquals(
            "Single channel should be capped to maxPerChannel=2",
            2,
            ranked.count { it.channel == "Fav Channel" },
        )
        // Greedy interleaving separates fav1 and fav2 with another channel so Fav Channel cards aren't back-to-back.
        for (i in 1 until ranked.size) {
            assertFalse(
                "Adjacent videos should not be from the same channel when alternatives exist",
                ranked[i].channel == ranked[i - 1].channel,
            )
        }
    }

    @Test
    fun buildLocalTopicChipsGeneratesChipsFromSearchAndHistory() {
        val history = listOf(
            sampleVideo("v1111111111", "Video 1", "Fireship", "UC1111111111111111111111"),
            sampleVideo("v2222222222", "Video 2", "Fireship", "UC1111111111111111111111"),
            sampleVideo("v3333333333", "Video 3", "MixiGaming", "UC2222222222222222222222"),
        )
        val queries = listOf("Nhạc Lo-fi", "Android Compose")
        val subs = listOf(ChannelRef("UC3333333333333333333333", "VTV24", null))

        val chips = RecommendationEngine.buildLocalTopicChips(history, queries, subs)
        assertTrue(chips.isNotEmpty())
        assertNull(chips.first().token)
        assertTrue(chips.any { it.label == "Nhạc Lo-fi" && it.token == "smart_topic:Nhạc Lo-fi" })
        assertTrue(chips.any { it.label == "Fireship" && it.token == "smart_topic:Fireship" })
        assertTrue(chips.any { it.label == "VTV24" && it.token == "smart_topic:VTV24" })
    }
}
