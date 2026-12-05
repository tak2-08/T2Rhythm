// SPDX-License-Identifier: GPL-3.0-or-later
package kr.co.metadata.crawler

import kotlin.test.*

class CatalogIdentityTest {
    private fun hit(id: String, title: String, artist: String?) = SearchHit(Provider.BUGS_MOBILE, EntityKind.TRACK, id, title, "https://music.bugs.co.kr/track/$id", artist)
    @Test fun `matches bilingual artist aliases and normalized title punctuation`() {
        assertTrue(CatalogIdentity.artistMatches("IU", "아이유(IU)"))
        assertTrue(CatalogIdentity.titleMatches("밤 편지", "밤편지"))
        assertEquals("1", CatalogIdentity.select(listOf(hit("1", "밤편지", "아이유(IU)")), "밤 편지", "IU")?.providerId)
    }
    @Test fun `does not attach another artists cover or a different song`() {
        assertNull(CatalogIdentity.select(listOf(hit("1", "밤편지", "Another artist")), "밤편지", "아이유"))
        assertNull(CatalogIdentity.select(listOf(hit("1", "다른 노래", "아이유")), "밤편지", "아이유"))
        assertFalse(CatalogIdentity.artistMatches("Unknown Artist", "Unknown Artist"))
    }
    @Test fun `ambiguous versions need a human while duplicate links are harmless`() {
        val first = hit("1", "밤편지", "아이유")
        assertNull(CatalogIdentity.select(listOf(first, first.copy(providerId = "2")), "밤편지", "아이유"))
        assertEquals(first, CatalogIdentity.select(listOf(first, first), "밤편지", "아이유"))
    }
    @Test fun `guest and producer credits do not hide the same recording`() {
        assertTrue(CatalogIdentity.titleMatches("Hype Boy (Feat. 지코)", "Hype Boy"))
        assertTrue(CatalogIdentity.titleMatches("밤편지 [Prod. by 이종훈]", "밤편지"))
        assertTrue(CatalogIdentity.titleMatches("Love wins all feat. 뷔", "Love wins all (Feat. 뷔)"))
        assertTrue(CatalogIdentity.titleMatches("에잇（Prod.&Feat. SUGA of BTS）", "에잇 (Prod.&Feat. SUGA of BTS)"))
        assertEquals("1", CatalogIdentity.select(listOf(hit("1", "Hype Boy", "NewJeans")), "Hype Boy (Feat. 지코)", "NewJeans")?.providerId)
    }
    @Test fun `edition markers remain different recordings after credit removal`() {
        assertFalse(CatalogIdentity.titleMatches("밤편지 (Inst.)", "밤편지"))
        assertFalse(CatalogIdentity.titleMatches("Hype Boy (Feat. 지코) (Live)", "Hype Boy"))
        assertFalse(CatalogIdentity.titleMatches("Stay (With Me)", "Stay"))
        assertFalse(CatalogIdentity.titleMatches("(Feat. 지코)", "Hype Boy"))
        assertFalse(CatalogIdentity.titleMatches("Unknown", "Unknown"))
    }
    @Test fun `credited artist fields accept common joiners`() {
        assertTrue(CatalogIdentity.artistMatches("아이유 & 박명수", "아이유, 박명수"))
        assertTrue(CatalogIdentity.artistMatches("아이유 x 박명수", "박명수"))
        assertTrue(CatalogIdentity.artistMatches("ZICO feat. 아이유", "아이유(IU)"))
        assertTrue(CatalogIdentity.artistMatches("아이유/박명수", "IU, 아이유"))
        assertTrue(CatalogIdentity.artistMatches("[아이유]", "아이유"))
        assertFalse(CatalogIdentity.artistMatches("Max", "a"))
        assertFalse(CatalogIdentity.artistMatches("아이유 & 박명수", "Unknown Artist"))
        assertFalse(CatalogIdentity.artistMatches("아이유 & 박명수", "지코"))
    }
    @Test fun `artist entities keep their strict identity`() {
        assertTrue(CatalogIdentity.artistNameMatches("IU", "아이유(IU)"))
        assertFalse(CatalogIdentity.artistNameMatches("아이유 & 박명수", "박명수"))
        val page = SearchHit(Provider.MELON, EntityKind.ARTIST, "9", "박명수", "https://www.melon.com/artist/detail.htm?artistId=9")
        assertNull(CatalogIdentity.select(listOf(page), "아이유 & 박명수", null))
    }
    @Test fun `album titles tolerate store release suffixes only`() {
        assertTrue(CatalogIdentity.albumTitleMatches("Love poem - EP", "Love poem"))
        assertTrue(CatalogIdentity.albumTitleMatches("Drama (Single)", "Drama"))
        assertFalse(CatalogIdentity.albumTitleMatches("Love poem - Live", "Love poem"))
        assertFalse(CatalogIdentity.albumTitleMatches("- EP", "Love poem"))
        val album = SearchHit(Provider.BUGS_MOBILE, EntityKind.ALBUM, "5", "Love poem", "https://music.bugs.co.kr/album/5", "아이유")
        assertEquals("5", CatalogIdentity.select(listOf(album), "Love poem - EP", "IU, 아이유")?.providerId)
    }
}
