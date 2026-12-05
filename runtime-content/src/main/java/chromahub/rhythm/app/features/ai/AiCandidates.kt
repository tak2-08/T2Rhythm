// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.features.ai

import java.util.Locale
import java.util.PriorityQueue

/** One pass over the local catalog; retain only the request window, never a sorted catalog copy. */
internal object AiCandidates {
    private data class Ranked<T>(val value: T, val score: Int, val tie: Int)

    /** Request words that describe the request itself, not the music to match. */
    private val stopWords = setOf(
        "노래", "음악", "곡", "곡들", "추천", "추천해줘", "추천해", "해줘", "줘", "좀", "듣고", "싶어", "들을", "만한",
        "플레이리스트", "리스트", "같은", "느낌", "분위기", "for", "the", "and", "song", "songs", "music",
        "playlist", "recommend", "some", "please", "with",
    )

    /** Longest first, so "에서" wins over "서" and "이랑" over "랑". */
    private val particles = listOf(
        "에서는", "으로는", "이랑", "에서", "으로", "처럼", "까지", "부터", "같은", "하고", "에게",
        "의", "를", "을", "이", "가", "은", "는", "랑", "와", "과", "로", "에", "도", "만",
    )
    private val hangul = Regex("""\p{IsHangul}+""")

    /** A Korean word and its stem without a trailing particle: "아이유랑" also finds "아이유". */
    internal fun terms(prompt: String): List<Set<String>> = prompt.lowercase(Locale.ROOT)
        .split(Regex("""[^\p{L}\p{N}]+""")).asSequence()
        .filter { it.isNotBlank() && it !in stopWords }
        .map { word ->
            val stem = if (!hangul.matches(word)) null else particles.firstOrNull {
                word.length - it.length >= 1 && word.endsWith(it)
            }?.let { word.removeSuffix(it) }
            // A one-syllable stem is too broad: "가을" must not become "가".
            setOfNotNull(word, stem?.takeIf { it !in stopWords && it.length >= 2 })
        }
        // Single Hangul syllables are words ("봄", "비"); single Latin letters are noise.
        .filter { forms -> forms.any { it.length >= 2 || hangul.matches(it) } }
        .distinctBy { it.first() }.toList()

    fun <T> select(candidates: Sequence<T>, prompt: String, text: (T) -> String,
        favorite: (T) -> Boolean, id: (T) -> String): List<T> {
        val words = terms(prompt)
        val order = compareBy<Ranked<T>> { it.score }.thenByDescending { it.tie }
        val best = PriorityQueue(AiProtocol.MAX_TRACKS, order)
        for (item in candidates) {
            val description = text(item).lowercase(Locale.ROOT)
            val ranked = Ranked(item, words.count { forms -> forms.any(description::contains) } * 10 +
                if (favorite(item)) 3 else 0, id(item).hashCode())
            if (best.size < AiProtocol.MAX_TRACKS) best.add(ranked)
            else if (order.compare(ranked, best.peek()) > 0) { best.poll(); best.add(ranked) }
        }
        return best.sortedWith(order.reversed()).map { it.value }
    }
}
