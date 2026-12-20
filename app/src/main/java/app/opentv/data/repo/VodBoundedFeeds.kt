/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.data.repo

import java.util.PriorityQueue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Only fields needed for ranking and grouping; no full Movie/Series entities or image URLs. */
data class VodFeedRow(
    val id: Long,
    val sourceId: Long,
    val genre: String?,
    val rating: Double?,
    val addedMillis: Long,
)

/** Use the database's existing INTEGER PRIMARY KEY. Each page is released before reading the next. */
internal const val VOD_FEED_PAGE_SIZE = 1000

internal suspend fun scanVodFeed(
    page: suspend (afterId: Long, limit: Int) -> List<VodFeedRow>,
    consume: (VodFeedRow) -> Unit,
): Long {
    var visited = 0L
    var afterId = 0L // Movie/Series use positive auto-generated Room primary keys.
    while (true) {
        currentCoroutineContext().ensureActive()
        val rows = page(afterId, VOD_FEED_PAGE_SIZE)
        if (rows.isEmpty()) return visited
        for (row in rows) {
            currentCoroutineContext().ensureActive()
            consume(row)
            visited++
        }
        check(rows.last().id > afterId) { "VOD feed page did not advance" }
        afterId = rows.last().id
        if (rows.size < VOD_FEED_PAGE_SIZE) return visited
    }
}

/** Comparator is best-first; heap head is the worst retained item. */
internal class VodTop<T>(private val limit: Int, private val bestFirst: Comparator<T>) {
    private val values = PriorityQueue<T>(maxOf(1, limit), bestFirst.reversed())
    fun add(item: T) {
        if (limit <= 0) return
        if (values.size < limit) values.add(item)
        else if (bestFirst.compare(item, values.peek()) < 0) {
            values.poll()
            values.add(item)
        }
    }
    fun sorted(): List<T> = values.sortedWith(bestFirst)
}

internal fun vodGenres(raw: String?): List<String> =
    raw?.split(',', '|')?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct().orEmpty()

internal fun vodAffinity(watched: Iterable<VodFeedRow>): Map<String, Int> {
    val result = HashMap<String, Int>()
    for (row in watched) for (genre in vodGenres(row.genre)) result[genre] = (result[genre] ?: 0) + 1
    return result
}

private val newest = compareByDescending<VodFeedRow> { it.addedMillis }.thenBy { it.id }
private val bestRated = compareByDescending<VodFeedRow> { it.rating ?: -1.0 }.then(newest)
private data class ScoredRow(val row: VodFeedRow, val score: Int)

internal data class VodFeedIds(val recommended: List<Long>, val genres: List<GenreGroup<Long>>) {
    fun allIds(): List<Long> = (recommended + genres.flatMap { it.items }).distinct()
}

/**
 * Exact genre counts across the library, with only N newest rows retained for each genre.
 * Recommendations retain only the best N matching and fallback rows, never sort the library.
 * Ties are deterministic by recency then primary key.
 */
internal class VodHomeSelector(
    private val watched: Set<Long> = emptySet(),
    private val affinity: Map<String, Int> = emptyMap(),
    private val recommendationLimit: Int = 0,
    private val maxGenres: Int = 12,
    private val perGenre: Int = 30,
) {
    private class Bucket(limit: Int) {
        var count = 0
        val top = VodTop(limit, newest)
    }
    private val buckets = HashMap<String, Bucket>()
    private val fallback = VodTop(recommendationLimit, bestRated)
    private val recommended = VodTop(
        recommendationLimit,
        compareByDescending<ScoredRow> { it.score }.thenComparator { a, b -> bestRated.compare(a.row, b.row) },
    )

    fun add(row: VodFeedRow) {
        val genres = vodGenres(row.genre)
        if (maxGenres > 0 && perGenre > 0) for (genre in genres) {
            val bucket = buckets.getOrPut(genre) { Bucket(perGenre) }
            bucket.count++
            bucket.top.add(row)
        }
        if (recommendationLimit <= 0 || row.id in watched) return
        fallback.add(row)
        if (affinity.isNotEmpty()) {
            val score = genres.sumOf { affinity[it] ?: 0 }
            if (score > 0) recommended.add(ScoredRow(row, score))
        }
    }

    fun finish(): VodFeedIds {
        val groups = buckets.entries.sortedWith(
            compareByDescending<Map.Entry<String, Bucket>> { it.value.count }
                .thenBy { it.key },
        ).take(maxOf(0, maxGenres)).map { GenreGroup(it.key, it.value.top.sorted().map(VodFeedRow::id)) }
        val picks = recommended.sorted().map { it.row.id }.ifEmpty { fallback.sorted().map(VodFeedRow::id) }
        return VodFeedIds(picks, groups)
    }
}

internal class VodRelatedSelector(
    private val targetId: Long,
    private val targetSourceId: Long,
    private val genres: Set<String>,
    limit: Int,
) {
    private val top = VodTop(
        limit,
        compareByDescending<ScoredRow> { it.score }
            .thenByDescending { it.row.sourceId == targetSourceId }
            .thenByDescending { it.row.rating ?: -1.0 }
            .thenByDescending { it.row.addedMillis }
            .thenBy { it.row.id },
    )
    fun add(row: VodFeedRow) {
        if (row.id == targetId) return
        val score = vodGenres(row.genre).count { it in genres }
        if (score > 0) top.add(ScoredRow(row, score))
    }
    fun ids(): List<Long> = top.sorted().map { it.row.id }
}
