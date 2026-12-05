// SPDX-License-Identifier: GPL-3.0-or-later
package kr.co.metadata.crawler

import java.text.Normalizer

object CatalogIdentity {
    /** Duration is corroborating evidence, never a replacement for title and artist identity. */
    fun durationMatches(expectedMs: Long, candidateMs: Long?, tolerancePercent: Double = 3.0): Boolean {
        require(tolerancePercent.isFinite() && tolerancePercent in 0.0..30.0)
        if (expectedMs <= 0) return true
        if (candidateMs == null || candidateMs <= 0) return false
        val tolerance = (expectedMs * tolerancePercent / 100.0).toLong().coerceAtLeast(1_000L)
        return kotlin.math.abs(expectedMs - candidateMs) <= tolerance
    }
    fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase().filter(Char::isLetterOrDigit)
    fun missing(value: String?): Boolean = value.isNullOrBlank() || value.trim().lowercase() in setOf(
        "unknown", "<unknown>", "unknown title", "unknown artist", "unknown album", "unknown genre", "알 수 없음",
    )
    private fun aliases(value: String): Set<String> = (value.split(Regex("[,;·]")) +
        Regex("\\(([^)]+)\\)").findAll(value).map { it.groupValues[1] }.toList() +
        value.replace(Regex("\\([^)]*\\)"), "")).map(::normalize).filter(String::isNotBlank).toSet()

    /** Joiners used in credited artist fields: "A & B", "A x B", "A / B", "A feat. B". */
    private val creditJoiners = Regex("(?i)\\s+(?:&|x|×|/|feat\\.?|ft\\.?|featuring|with)\\s+|\\s*[&/＆]\\s*|\\s*[,;·，、]\\s*")
    private fun creditAliases(value: String): Set<String> {
        val nfkc = Normalizer.normalize(value, Normalizer.Form.NFKC)
        val bracketless = nfkc.replace(Regex("[(\\[]([^)\\]]*)[)\\]]"), " , $1 , ")
        return aliases(value) + aliases(nfkc.replace(Regex("[\\[\\]]"), "")) +
            bracketless.split(creditJoiners).map(::normalize).filter(String::isNotBlank)
    }

    /** Credit fields: any credited performer may corroborate a track or album, as comma lists already did. */
    fun artistMatches(expected: String, candidate: String): Boolean =
        !missing(expected) && !missing(candidate) && creditAliases(expected).intersect(creditAliases(candidate)).isNotEmpty()

    /** Artist entities (profile, photo): a duet credit must not resolve to one member's page. */
    fun artistNameMatches(expected: String, candidate: String): Boolean =
        !missing(expected) && aliases(expected).intersect(aliases(candidate)).isNotEmpty()

    private val creditSegment = Regex("(?i)\\s*[(\\[]\\s*(?:feat\\.?|ft\\.?|featuring|prod\\.?|prod\\.?\\s+by|produced\\s+by)\\s[^)\\]]*[)\\]]")
    private val trailingCredit = Regex("(?i)\\s+(?:feat\\.|ft\\.|featuring)\\s+.+$")

    /** Removes guest/producer credits only; edition markers such as Inst., Live or Remix stay significant. */
    fun withoutCredits(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .replace(creditSegment, " ").replace(trailingCredit, "").replace(Regex("\\s+"), " ").trim()

    fun titleMatches(expected: String, candidate: String): Boolean {
        if (missing(expected) || missing(candidate)) return false
        val a = normalize(expected); val b = normalize(candidate)
        if (a == b) return a.isNotEmpty()
        val creditFreeA = normalize(withoutCredits(expected))
        return creditFreeA.isNotEmpty() && creditFreeA == normalize(withoutCredits(candidate))
    }

    private val releaseSuffix = Regex("(?i)\\s*(?:-\\s*(?:single|ep)|[(\\[]\\s*(?:single|ep)\\s*[)\\]])\\s*$")

    /** Album titles also tolerate store suffixes such as "- Single" or "(EP)" added by download stores. */
    fun albumTitleMatches(expected: String, candidate: String): Boolean = titleMatches(expected, candidate) ||
        titleMatches(expected.replace(releaseSuffix, "").ifBlank { expected }, candidate.replace(releaseSuffix, "").ifBlank { candidate })

    fun select(hits: List<SearchHit>, name: String, artist: String?): SearchHit? {
        val matching = hits.filter { hit ->
            if (hit.kind == EntityKind.ARTIST) artistNameMatches(name, hit.title)
            else if (hit.kind == EntityKind.ALBUM) albumTitleMatches(name, hit.title) && (hit.artists == null || artist == null || artistMatches(artist, hit.artists))
            else titleMatches(name, hit.title) && (hit.artists == null || artist == null || artistMatches(artist, hit.artists))
        }.distinctBy { it.providerId }
        return matching.singleOrNull() // Ambiguous matches need a human; never import the first search result blindly.
    }
}
