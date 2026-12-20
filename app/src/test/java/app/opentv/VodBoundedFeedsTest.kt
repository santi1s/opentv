/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv

import app.opentv.data.repo.VodFeedRow
import app.opentv.data.repo.VodHomeSelector
import app.opentv.data.repo.VodRelatedSelector
import app.opentv.data.repo.VOD_FEED_PAGE_SIZE
import app.opentv.data.repo.scanVodFeed
import app.opentv.data.repo.vodAffinity
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.Test

class VodBoundedFeedsTest {
    private fun row(id: Long, genre: String?, rating: Double? = null, added: Long = id, source: Long = 1) =
        VodFeedRow(id, source, genre, rating, added)

    @Test
    fun `genre groups count multi genre titles and keep newest members`() {
        val selector = VodHomeSelector(maxGenres = 2, perGenre = 2)
        listOf(
            row(1, "Action | Comedy", added = 90),
            row(2, "Action, Action", added = 10),
            row(3, "Drama", added = 100),
            row(4, "Action, Comedy", added = 80),
            row(5, "Comedy", added = 70),
            row(6, "Action", added = 20),
        ).forEach(selector::add)
        val groups = selector.finish().genres
        assertThat(groups.map { it.genre }).containsExactly("Action", "Comedy").inOrder()
        assertThat(groups[0].items).containsExactly(1L, 4L).inOrder()
        assertThat(groups[1].items).containsExactly(1L, 4L).inOrder()
    }

    @Test
    fun `recommendations use watched genre affinity exclude watched and rank ties`() {
        val watched = listOf(row(1, "Action, Drama"), row(2, "Drama"))
        val selector = VodHomeSelector(setOf(1L, 2L), vodAffinity(watched), recommendationLimit = 3)
        (watched + listOf(
            row(3, "Action", rating = 9.0),
            row(4, "Drama", rating = 4.0),
            row(5, "Action, Drama", rating = 1.0),
            row(6, "Comedy", rating = 10.0),
        )).forEach(selector::add)
        assertThat(selector.finish().recommended).containsExactly(5L, 4L, 3L).inOrder()
    }

    @Test
    fun `fresh profile fallback selects best rated then newest and stable id`() {
        val selector = VodHomeSelector(recommendationLimit = 3)
        listOf(
            row(1, null, null),
            row(2, null, 7.0, 100),
            row(3, null, 8.0, 80),
            row(4, null, 7.0, 110),
            row(5, null, 7.0, 110),
        ).forEach(selector::add)
        assertThat(selector.finish().recommended).containsExactly(3L, 4L, 5L).inOrder()
    }

    @Test
    fun `related picks favor genre overlap then source then rating`() {
        val selector = VodRelatedSelector(1, 1, setOf("Action", "Drama"), 3)
        listOf(
            row(1, "Action, Drama", 10.0),
            row(2, "Action", 9.0),
            row(3, "Action, Drama", 1.0, source = 2),
            row(4, "Drama", 2.0),
            row(5, "Drama", 10.0, source = 2),
        ).forEach(selector::add)
        assertThat(selector.ids()).containsExactly(3L, 2L, 4L).inOrder()
    }

    @Test
    fun `144294 movie fixture visits every row in bounded pages and hydrates only winners`() = runBlocking<Unit> {
        val total = 144_294L
        var pages = 0
        var visited = 0L
        val selector = VodHomeSelector(recommendationLimit = 30)
        scanVodFeed(
            page = { afterId, limit ->
                pages++
                assertThat(limit).isEqualTo(VOD_FEED_PAGE_SIZE)
                val end = minOf(total, afterId + limit)
                (afterId + 1..end).map { id ->
                    row(id, "Genre ${id % 12}", rating = (id % 10).toDouble())
                }
            },
            consume = { visited++; selector.add(it) },
        )
        val result = selector.finish()
        assertThat(visited).isEqualTo(total)
        assertThat(pages).isEqualTo(145)
        assertThat(result.recommended).hasSize(30)
        assertThat(result.genres).hasSize(12)
        assertThat(result.genres.all { it.items.size == 30 }).isTrue()
        assertThat(result.allIds().size).isAtMost(390)
        assertThat(result.recommended.first()).isEqualTo(144289L)
    }

    @Test
    fun `no matching affinity falls back to top rated unwatched`() {
        val selector = VodHomeSelector(setOf(1L), mapOf("Drama" to 1), recommendationLimit = 2)
        listOf(row(1, "Drama", 10.0), row(2, "Comedy", 6.0), row(3, "Action", 8.0)).forEach(selector::add)
        assertThat(selector.finish().recommended).containsExactly(3L, 2L).inOrder()
    }
}
