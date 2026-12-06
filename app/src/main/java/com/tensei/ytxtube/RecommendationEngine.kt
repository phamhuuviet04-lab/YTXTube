package com.tensei.ytxtube

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import java.util.Locale
import kotlin.math.ln

@Immutable
data class HomeTopicChip(
    val label: String,
    val token: String?,
    val isSelected: Boolean = false,
)

/**
 * Hybrid recommendation engine for YTXTube:
 * 1. Signed-in mode: parses YouTube's real dynamic Home category chips
 *    (`feedFilterChipBarRenderer`) so tapping any chip queries YouTube's
 *    personalised continuation directly.
 * 2. Signed-out / fallback mode: builds a personalised Home feed on-device from
 *    recent WatchHistory (via YouTube's own `/next` related recommendations),
 *    frequently watched channels, LocalSubscriptions, SearchHistory, and a
 *    persistent anonymous VISITOR_DATA token.
 */
object RecommendationEngine {

    private const val PREFS = "ytx_recommender"
    private const val KEY_ANON_VISITOR = "anon_visitor_data"

    private var prefs: SharedPreferences? = null

    @Volatile
    private var anonVisitor: String? = null

    private val anonSeenIds = LinkedHashSet<String>()

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        }
        anonVisitor = prefs?.getString(KEY_ANON_VISITOR, null)?.takeIf { it.isNotBlank() }
    }

    internal fun anonymousVisitorData(): String? = anonVisitor

    internal fun updateAnonymousVisitorData(value: String?) {
        val clean = value?.trim()?.takeIf { it.isNotBlank() } ?: return
        if (clean == anonVisitor) return
        anonVisitor = clean
        prefs?.edit()?.putString(KEY_ANON_VISITOR, clean)?.apply()
    }

    internal fun clearSessionSeen() {
        synchronized(anonSeenIds) { anonSeenIds.clear() }
    }

    /**
     * Parses YouTube's dynamic Home topic bar (`feedFilterChipBarRenderer`)
     * from a `FEwhat_to_watch` browse response.
     */
    internal fun parseHomeChips(root: JSONObject): List<HomeTopicChip> {
        val out = ArrayList<HomeTopicChip>()
        val seenLabels = HashSet<String>()

        root.walk { key, obj ->
            if (key != "feedFilterChipBarRenderer") return@walk
            val contents = obj.optJSONArray("contents") ?: return@walk
            for (i in 0 until contents.length()) {
                val chip = contents.optJSONObject(i)?.optJSONObject("chipCloudChipRenderer") ?: continue
                val label = extractChipText(chip)?.trim().orEmpty()
                if (label.isBlank()) continue
                if (!seenLabels.add(label.lowercase(Locale.ROOT))) continue

                val selected = chip.optBoolean("isSelected", false)
                val nav = chip.optJSONObject("navigationEndpoint")
                val token = nav?.optJSONObject("continuationCommand")?.optString("token")?.takeIf { it.isNotBlank() }
                    ?: nav?.optJSONObject("reloadContinuationData")?.optString("continuation")?.takeIf { it.isNotBlank() }
                    ?: chip.collectStrings("token").firstOrNull { it.length > 16 }

                // Keep "All" (selected default with null token) and chips with a valid continuation token.
                if (selected || token != null) {
                    out += HomeTopicChip(
                        label = label,
                        token = if (selected && out.isEmpty()) null else token,
                        isSelected = selected,
                    )
                }
            }
        }
        return out
    }

    private fun extractChipText(chip: JSONObject): String? {
        val textObj = chip.optJSONObject("text") ?: return null
        textObj.optString("simpleText").takeIf { it.isNotBlank() }?.let { return it }
        val runs = textObj.optJSONArray("runs") ?: return null
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    internal data class ScoredCandidate(
        val video: VideoItem,
        val baseScore: Double,
    )

    private val STOP_WORDS = setOf(
        // English
        "the", "and", "for", "with", "from", "this", "that", "your", "have", "what", "when", "where",
        "how", "why", "who", "all", "new", "best", "top", "official", "video", "music", "audio",
        "lyrics", "full", "live", "episode", "part", "season", "feat", "remix", "cover", "shorts",
        "youtube", "watch", "channel", "hd", "4k", "1080p", "2024", "2025", "2026", "mv", "ost",
        "clip", "trailer", "review", "vs", "ft", "into", "about", "more", "out", "you", "are",
        // Vietnamese
        "cua", "của", "cho", "với", "voi", "những", "nhung", "các", "cac", "một", "mot", "này", "nay",
        "khi", "như", "nhu", "được", "duoc", "không", "khong", "trong", "từ", "tu", "người", "nguoi",
        "ngày", "ngay", "nhất", "nhat", "tập", "tap", "phần", "phan", "việt", "viet", "nam", "trực",
        "tiếp", "tiep", "chính", "thức", "thuc", "mới", "moi", "hay", "nhạc", "nhac", "xem", "nghe",
    )

    internal fun extractInterestTokens(
        history: List<VideoItem>,
        queries: List<String>,
        maxTokens: Int = 40,
    ): Set<String> {
        val freq = HashMap<String, Double>()
        queries.take(15).forEachIndexed { idx, q ->
            val weight = 2.4 / (1.0 + idx * 0.15)
            tokenize(q).forEach { tok -> freq[tok] = (freq[tok] ?: 0.0) + weight }
        }
        history.take(50).forEachIndexed { idx, item ->
            val weight = 1.5 / (1.0 + idx * 0.08)
            tokenize(item.title).forEach { tok -> freq[tok] = (freq[tok] ?: 0.0) + weight }
        }
        return freq.entries
            .sortedByDescending { it.value }
            .take(maxTokens)
            .map { it.key }
            .toSet()
    }

    internal fun computeChannelAffinity(
        history: List<VideoItem>,
        localSubs: List<ChannelRef>,
    ): Map<String, Double> {
        val scores = HashMap<String, Double>()
        localSubs.forEach { sub ->
            val key = channelKey(sub.id, sub.name)
            if (key.isNotBlank()) scores[key] = (scores[key] ?: 0.0) + 3.5
        }
        history.take(80).forEachIndexed { idx, item ->
            val key = channelKey(item.channelId(), item.channel)
            if (key.isNotBlank()) {
                val recencyWeight = 2.0 / (1.0 + idx * 0.12)
                scores[key] = (scores[key] ?: 0.0) + recencyWeight
            }
        }
        return scores
    }

    /**
     * Ranks candidate videos by multi-signal relevance (co-occurrence across
     * related feeds, channel affinity, title keyword overlap) while enforcing
     * channel diversity so no single channel floods the Home feed.
     */
    internal fun rankAndInterleave(
        candidates: List<ScoredCandidate>,
        watchedIds: Set<String>,
        channelAffinity: Map<String, Double>,
        interestTokens: Set<String>,
        maxPerChannel: Int = 2,
    ): List<VideoItem> {
        if (candidates.isEmpty()) return emptyList()

        data class Acc(val video: VideoItem, var score: Double, var hits: Int)

        val merged = LinkedHashMap<String, Acc>()
        for (c in candidates) {
            val v = c.video
            if (v.id.isBlank() || v.id in watchedIds || v.looksShort()) continue
            val existing = merged[v.id]
            if (existing == null) {
                merged[v.id] = Acc(v, c.baseScore, 1)
            } else {
                // Appearing in multiple related/search sources is a strong taste match.
                existing.hits += 1
                existing.score += c.baseScore + 2.2
            }
        }

        val scored = merged.values.map { acc ->
            val v = acc.video
            val chKey = channelKey(v.channelId(), v.channel)
            val chBoost = (channelAffinity[chKey] ?: 0.0).coerceAtMost(8.0) * 0.65

            val titleTokens = tokenize(v.title)
            val overlap = if (interestTokens.isEmpty()) 0 else titleTokens.count { it in interestTokens }
            val topicBoost = overlap.coerceAtMost(5) * 0.9

            val popularityBonus = if (v.views > 1_000L) ln(v.views.toDouble()) * 0.08 else 0.0
            acc.video to (acc.score + chBoost + topicBoost + popularityBonus)
        }.sortedByDescending { it.second }

        // Greedy diversity interleaving: always pick the highest-scoring
        // eligible candidate from a different channel than the previous card,
        // while capping each channel at maxPerChannel.
        val remaining = scored.map { it.first }.toMutableList()
        val result = ArrayList<VideoItem>(remaining.size)
        val perChannel = HashMap<String, Int>()
        var lastChannel: String? = null

        while (remaining.isNotEmpty()) {
            val pickIdx = remaining.indexOfFirst { video ->
                val ch = channelKey(video.channelId(), video.channel).ifBlank { video.id }
                (perChannel[ch] ?: 0) < maxPerChannel && ch != lastChannel
            }.takeIf { it >= 0 } ?: remaining.indexOfFirst { video ->
                val ch = channelKey(video.channelId(), video.channel).ifBlank { video.id }
                (perChannel[ch] ?: 0) < maxPerChannel
            }
            if (pickIdx < 0) break
            val chosen = remaining.removeAt(pickIdx)
            val ch = channelKey(chosen.channelId(), chosen.channel).ifBlank { chosen.id }
            result += chosen
            perChannel[ch] = (perChannel[ch] ?: 0) + 1
            lastChannel = ch
        }
        return result
    }

    /**
     * Builds dynamic topic chips for signed-out mode from the user's real
     * SearchHistory, frequently watched channels, and local subscriptions.
     */
    internal fun buildLocalTopicChips(
        history: List<VideoItem>,
        queries: List<String>,
        localSubs: List<ChannelRef>,
        selectedToken: String? = null,
    ): List<HomeTopicChip> {
        val chips = ArrayList<HomeTopicChip>()
        val seen = HashSet<String>()

        chips += HomeTopicChip(
            label = I18n.t("filter_all", "All"),
            token = null,
            isSelected = selectedToken == null,
        )
        seen += "all"

        fun addTopic(label: String, query: String) {
            val clean = label.trim()
            if (clean.length < 2 || clean.length > 28) return
            if (!seen.add(clean.lowercase(Locale.ROOT))) return
            val tok = "smart_topic:$query"
            chips += HomeTopicChip(
                label = clean,
                token = tok,
                isSelected = selectedToken == tok,
            )
        }

        // 1. Recent search queries (most explicit user interest signal).
        queries.take(4).forEach { q -> addTopic(q, q) }

        // 2. Top watched channels.
        val channelCounts = LinkedHashMap<String, Int>()
        history.filter { !it.looksShort() && it.channel.isNotBlank() }.take(40).forEach { v ->
            channelCounts[v.channel] = (channelCounts[v.channel] ?: 0) + 1
        }
        channelCounts.entries
            .sortedByDescending { it.value }
            .take(4)
            .forEach { (name, _) -> addTopic(name, name) }

        // 3. Imported local subscriptions.
        localSubs.filter { it.name.isNotBlank() }.take(3).forEach { sub ->
            addTopic(sub.name, sub.name)
        }

        return if (chips.size > 1) chips.take(10) else emptyList()
    }

    /**
     * Generates a personalised Home feed without requiring Google Sign-In,
     * powered by WatchHistory related recommendations, top watched/subscribed
     * channels, SearchHistory, and regional Trending for discovery.
     */
    suspend fun smartHomeFeed(next: String? = null): FeedPage = coroutineScope {
        WatchHistory.load()
        LocalSubscriptions.load()

        val history = WatchHistory.videos
        val nonShortHistory = history.filter { !it.looksShort() }
        val queries = SearchHistory.queries
        val localSubs = LocalSubscriptions.channels

        val pageIndex = next?.removePrefix("smart_feed:page:")?.toIntOrNull() ?: 0
        val chips = if (pageIndex == 0) buildLocalTopicChips(history, queries, localSubs) else emptyList()

        val hasPersonalSignals = nonShortHistory.isNotEmpty() || queries.isNotEmpty() || localSubs.isNotEmpty()
        if (!hasPersonalSignals) {
            // Brand-new install with no local history yet: use regional Trending + Shorts.
            val trendCursor = next?.removePrefix("smart_feed:trend:")?.takeIf { next.startsWith("smart_feed:trend:") }
            val trendDeferred = async { runCatching { YouTube.trending(trendCursor) }.getOrNull() }
            val shortsDeferred = if (next == null) async { runCatching { InnerTube.shorts(null, emptySet()) }.getOrNull() } else null

            val trendPage = trendDeferred.await()
            val shelf = shortsDeferred?.await()?.videos?.take(8).orEmpty()
            val trendVideos = trendPage?.videos.orEmpty()
            if (trendVideos.isNotEmpty()) {
                val nextToken = trendPage?.next?.let { "smart_feed:trend:$it" } ?: "smart_feed:page:1"
                return@coroutineScope FeedPage(trendVideos, nextToken, shorts = shelf, chips = chips)
            }
        }

        val watchedIds = history.mapTo(HashSet()) { it.id }
        val alreadyShown = synchronized(anonSeenIds) { HashSet(anonSeenIds) }
        val excludeIds = HashSet<String>(watchedIds.size + alreadyShown.size).apply {
            addAll(watchedIds)
            if (pageIndex > 0) addAll(alreadyShown)
        }
        val channelAffinity = computeChannelAffinity(history, localSubs)
        val interestTokens = extractInterestTokens(history, queries)

        // Pick diverse seed videos from WatchHistory for this page slice.
        val seedOffset = pageIndex * 3
        val diverseSeeds = ArrayList<VideoItem>()
        val seedChannels = HashSet<String>()
        for (v in nonShortHistory.drop(seedOffset)) {
            val ch = channelKey(v.channelId(), v.channel).ifBlank { v.id }
            if (seedChannels.add(ch)) {
                diverseSeeds += v
                if (diverseSeeds.size >= 4) break
            }
        }
        // If user scrolled past all history seeds, cycle back with different offset.
        if (diverseSeeds.isEmpty() && nonShortHistory.isNotEmpty()) {
            diverseSeeds += nonShortHistory.shuffled().take(3)
        }

        // Top channels to pull fresh uploads from (local subs + top watched).
        val seedChannelIds = LinkedHashSet<String>()
        if (pageIndex == 0) {
            nonShortHistory.mapNotNull { it.channelId() }.take(3).forEach(seedChannelIds::add)
            localSubs.map { it.id }.take(3).forEach(seedChannelIds::add)
        } else {
            localSubs.drop(pageIndex * 2).map { it.id }.take(2).forEach(seedChannelIds::add)
        }

        val seedQueries = queries.drop(pageIndex).take(2)

        val relatedDeferred = diverseSeeds.mapIndexed { idx, seed ->
            async {
                val weight = 4.5 - idx * 0.4
                runCatching { InnerTube.relatedForVideo(seed.id) }
                    .getOrDefault(emptyList())
                    .mapIndexed { pos, item -> ScoredCandidate(item, weight - pos * 0.08) }
            }
        }

        val channelDeferred = seedChannelIds.take(3).map { cid ->
            async {
                runCatching { InnerTube.channelVideos(cid, null).videos.take(5) }
                    .getOrDefault(emptyList())
                    .mapIndexed { pos, item -> ScoredCandidate(item, 3.8 - pos * 0.15) }
            }
        }

        val searchDeferred = seedQueries.map { q ->
            async {
                runCatching { YouTube.search(q).take(10) }
                    .getOrDefault(emptyList())
                    .mapIndexed { pos, item -> ScoredCandidate(item, 3.2 - pos * 0.1) }
            }
        }

        // Light regional trending blend on page 0 for freshness/discovery.
        val trendingDeferred = if (pageIndex == 0 || diverseSeeds.isEmpty()) {
            async {
                runCatching { YouTube.trending(null).videos.take(10) }
                    .getOrDefault(emptyList())
                    .mapIndexed { pos, item -> ScoredCandidate(item, 1.4 - pos * 0.05) }
            }
        } else null

        val shortsDeferred = if (pageIndex == 0) {
            async { runCatching { InnerTube.shorts(null, emptySet()) }.getOrNull() }
        } else null

        val allCandidates = ArrayList<ScoredCandidate>()
        relatedDeferred.awaitAll().forEach(allCandidates::addAll)
        channelDeferred.awaitAll().forEach(allCandidates::addAll)
        searchDeferred.awaitAll().forEach(allCandidates::addAll)
        trendingDeferred?.await()?.let(allCandidates::addAll)

        var ranked = rankAndInterleave(
            candidates = allCandidates,
            watchedIds = excludeIds,
            channelAffinity = channelAffinity,
            interestTokens = interestTokens,
            maxPerChannel = 2,
        )

        // If everything was filtered as already-seen, relax session exclusion.
        if (ranked.size < 8) {
            ranked = rankAndInterleave(
                candidates = allCandidates,
                watchedIds = watchedIds,
                channelAffinity = channelAffinity,
                interestTokens = interestTokens,
                maxPerChannel = 3,
            )
        }

        synchronized(anonSeenIds) {
            ranked.forEach { anonSeenIds.add(it.id) }
            if (anonSeenIds.size > 600) {
                val excess = anonSeenIds.size - 400
                val iter = anonSeenIds.iterator()
                repeat(excess) { if (iter.hasNext()) { iter.next(); iter.remove() } }
            }
        }

        val shelf = shortsDeferred?.await()?.videos?.take(8).orEmpty()
        FeedPage(
            videos = ranked,
            next = "smart_feed:page:${pageIndex + 1}",
            shorts = shelf,
            chips = chips,
        )
    }

    /**
     * Loads videos for a local smart topic chip (`smart_topic:<query>`).
     */
    suspend fun smartTopicFeed(topicToken: String, next: String? = null): FeedPage {
        val query = topicToken.removePrefix("smart_topic:").trim()
        if (query.isBlank()) return smartHomeFeed(next)
        val pageCursor = next?.takeUnless { it.startsWith("smart_feed:") || it.startsWith("smart_topic:") }
        val page = YouTube.searchPage(query, pageCursor)
        return FeedPage(
            videos = page.videos,
            next = page.next,
        )
    }

    private fun channelKey(channelId: String?, channelName: String): String =
        channelId?.takeIf { it.startsWith("UC") } ?: channelName.trim().lowercase(Locale.ROOT)

    private fun tokenize(text: String): List<String> =
        text.lowercase(Locale.ROOT)
            .split(Regex("[^\\p{L}\\p{Nd}]+"))
            .filter { it.length >= 3 && it !in STOP_WORDS }
}
