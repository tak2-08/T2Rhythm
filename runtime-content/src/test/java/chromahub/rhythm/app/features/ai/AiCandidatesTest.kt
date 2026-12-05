// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.features.ai

import org.junit.Assert.*
import org.junit.Test

class AiCandidatesTest {
    @Test fun koreanAndLatinWordsRankMatchesBeforeFavoritesWithoutWeightingRepeatedPromptWords() {
        val selected = AiCandidates.select(sequenceOf("좋아요", "재즈 jazz", "재즈", "다른 음악"),
            "재즈, JAZZ 재즈 재즈", text = { it }, favorite = { it == "좋아요" }, id = { it })
        assertEquals("재즈 jazz", selected[0])
        assertEquals("재즈", selected[1])
        assertEquals("좋아요", selected[2])
    }

    @Test fun largeSinglePassCatalogRetainsBoundedBestWindowIncludingLateMatches() {
        var evaluated = 0
        val selected = AiCandidates.select((0 until 100_000).asSequence(), "산책",
            text = { evaluated++; if (it >= 99_880) "산책" else "기타" },
            favorite = { false }, id = { it.toString() })
        assertEquals(100_000, evaluated)
        assertEquals(AiProtocol.MAX_TRACKS, selected.size)
        assertEquals((99_880 until 100_000).toSet(), selected.toSet())
    }

    @Test fun koreanParticlesAndRequestWordsDoNotHideTheMusicAskedFor() {
        val selected = AiCandidates.select(sequenceOf("밤편지 아이유 Palette", "노래방 히트곡 모음", "봄날 BTS", "기타 곡"),
            "아이유랑 비슷한 봄 노래 추천해줘", text = { it }, favorite = { false }, id = { it })
        assertEquals(setOf("밤편지 아이유 Palette", "봄날 BTS"), selected.take(2).toSet())
        assertEquals(setOf("아이유랑", "아이유"), AiCandidates.terms("아이유랑")[0])
        assertTrue(AiCandidates.terms("노래 추천해줘 please").isEmpty())
        assertEquals(listOf(setOf("봄")), AiCandidates.terms("봄 a"))
        assertEquals(listOf(setOf("가을")), AiCandidates.terms("가을"))
    }
}
