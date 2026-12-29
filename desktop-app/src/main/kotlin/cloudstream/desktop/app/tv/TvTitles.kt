package cloudstream.desktop.app.tv

import cloudstream.desktop.app.domain.EpisodeItem
import cloudstream.desktop.app.domain.MediaCard
import cloudstream.desktop.app.domain.MediaDetails
import java.text.Normalizer
import kotlin.math.abs

/* The same film or series in different extensions. In doubt it is another one: a double in a search is better than the wrong film. */

private val YEAR = Regex("""\s*\(((?:19|20)\d\d)\)\s*$""")
private val NOT_IN_KEY = Regex("""[\p{P}\p{S}\p{Z}\s\u0300-\u036f]""")

/** [name] without what sites write differently: case, accents, punctuation, a year at the end. */
fun titleKey(name: String): String =
    Normalizer.normalize(name.replace(YEAR, "").replace("&", "and"), Normalizer.Form.NFD).lowercase().replace(NOT_IN_KEY, "").ifEmpty { name }

private fun yearOf(c: MediaCard) = c.year ?: YEAR.find(c.name)?.groupValues?.get(1)?.toInt()

/** "Movies", "Shows", another type, or null: unknown (sites call anime films "Anime" too). */
private fun kind(c: MediaCard) = when (c.type) {
    "Movie", "AnimeMovie" -> "Movies"
    "TvSeries", "Cartoon", "OVA", "AsianDrama" -> "Shows"
    null, "Anime", "Documentary", "Others" -> null
    else -> c.type
}

/** The row of a search a title (all its cards) belongs in. */
fun searchRow(same: List<MediaCard>): String =
    same.firstNotNullOfOrNull(::kind).let { k -> if (k == null && same.any { it.type == "Anime" }) "Shows" else k }?.takeIf { it == "Movies" || it == "Shows" } ?: "Other"

private fun byNameAndKind(cards: Collection<MediaCard>): List<List<MediaCard>> = cards.groupBy { titleKey(it.name) }.values
    .flatMap { named -> if (named.mapNotNull(::kind).distinct().size > 1) named.groupBy(::kind).values else listOf(named) }

/**
 * No provider has two of this name (remakes), and the years agree.
 * shortcut: a film and its remake pass for one when every provider finds only one of them and none gives a year; load their details too if that happens.
 */
private fun clear(g: List<MediaCard>) = g.distinctBy { it.provider }.size == g.size && g.mapNotNull(::yearOf).distinct().size <= 1

/** The cards named exactly [query] that only their details can tell apart. */
fun unclear(results: List<List<MediaCard>>, query: String): List<MediaCard> =
    byNameAndKind(results.flatten().filter { titleKey(it.name) == titleKey(query) }).filterNot(::clear).flatten()

/** Search [results] (one list per provider) as one entry per title, best match for [query] first. [details]: of [unclear] ones, by card. */
fun mergeSame(results: List<List<MediaCard>>, query: String, details: Map<MediaCard, MediaDetails> = emptyMap()): List<List<MediaCard>> {
    val place = LinkedHashMap<MediaCard, Int>()
    results.forEach { it.forEachIndexed { i, c -> place.putIfAbsent(c, i) } }
    val q = titleKey(query)
    fun match(key: String) = when { key == q -> 0; key.startsWith(q) -> 1; q in key -> 2; else -> 3 }
    fun same(a: MediaCard, b: MediaCard): Boolean {
        val x = details[a]; val y = details[b]
        return a.url == b.url || (if (x != null && y != null) sameTitle(x, y) else yearOf(a) != null && yearOf(a) == yearOf(b))
    }
    return byNameAndKind(place.keys)
        .flatMap { g -> if (clear(g)) listOf(g) else g.fold(mutableListOf<List<MediaCard>>()) { titles, c ->
            val i = titles.indexOfFirst { t -> t.any { same(it, c) } }
            if (i < 0) titles += listOf(c) else titles[i] = titles[i] + c
            titles
        } }
        .sortedWith(compareBy({ match(titleKey(it[0].name)) }, { g -> g.minOf { place.getValue(it) } }))
}

/** Certainly the same title: an id in common, or else the same name and year. */
fun sameTitle(a: MediaDetails, b: MediaDetails): Boolean {
    if (a.isMovie != b.isMovie || a.type == "Live" || b.type == "Live") return false
    val ids = a.syncIds.keys intersect b.syncIds.keys
    if (ids.isNotEmpty()) return ids.any { a.syncIds[it] == b.syncIds[it] }
    return a.year != null && a.year == b.year && titleKey(a.name) == titleKey(b.name)
}

/** [e] of [from] as [to] has it, or null when it is not there or may be another one: some sites split seasons differently. */
fun sameEpisode(from: MediaDetails, e: EpisodeItem, to: MediaDetails): EpisodeItem? {
    if (from.isMovie) return to.episodes.singleOrNull()
    if (e.episode == null) return null
    fun season(d: MediaDetails, x: EpisodeItem) = d.episodes.filter { (it.season ?: 1) == (x.season ?: 1) && it.group == x.group && !it.upcoming() }
    return to.episodes.firstOrNull { o ->
        if (o.episode != e.episode || (o.season ?: 1) != (e.season ?: 1) || (o.group != null && e.group != null && o.group != e.group)) return@firstOrNull false
        val a = season(from, e); val b = season(to, o)
        if (o.airDate == null || e.airDate == null) return@firstOrNull a.size == b.size
        // A site may be an episode behind in a running season; its day is proof when nothing else came out that day.
        abs(o.airDate - e.airDate) <= 3 * 24 * 3_600_000L &&
            (a.size == b.size || (a.count { it.airDate == e.airDate } == 1 && b.count { it.airDate == o.airDate } == 1))
    }
}
