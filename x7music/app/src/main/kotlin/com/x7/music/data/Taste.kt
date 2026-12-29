package com.x7.music.data

import com.x7.music.yt.VideoSubstitute.normalize
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlin.random.Random
import kotlin.random.asJavaRandom

/** One time a song was heard: [value] goes from 1, heard to the end, to -1, skipped at once. */
class Listen(val song: Song, val at: Long, val value: Float, val kids: Boolean)

/**
 * What the driver likes, learned from [listens] and [liked] songs, and the choice of the next songs from it.
 *
 * YouTube's radios say which songs belong together; this only decides which of those come first:
 * - the ranks a song has in several radios are added up (reciprocal rank fusion);
 * - each artist has a share of songs enjoyed and an uncertainty, and is drawn from both (Thompson sampling): artists that
 *   are hardly known get their chance, and lose it when they are skipped;
 * - songs of the last days wait, the same artist does not come twice in a row, other versions of a song do not come at all.
 *
 * Songs for children are a taste of their own: [kids] says which of the two this is.
 */
class Taste(
    listens: List<Listen>, liked: List<Song>, private val kids: Boolean,
    private val now: Long, private val random: Random = Random.Default,
) {
    private class Counts(var good: Double = 0.0, var bad: Double = 0.0)

    private val artists = HashMap<String, Counts>()
    private val songs = HashMap<String, Double>()
    private val lastHeard = HashMap<String, Long>()

    /** Songs enjoyed, the most enjoyed first. */
    val favourites: List<Song>

    /** Names as they are written on the songs, the most enjoyed first. */
    val favouriteArtists: List<String>

    init {
        val known = LinkedHashMap<String, Song>()
        for (listen in listens) {
            if (listen.kids != kids) continue
            val id = listen.song.id
            val days = max(0L, now - listen.at) / DAY
            // A skip may only mean "not now": it counts for less, and is forgotten sooner.
            val value = listen.value * 0.5.pow(days / if (listen.value > 0) 45.0 else 14.0)
            known[id] = listen.song
            songs.merge(id, value, Double::plus)
            lastHeard.merge(id, listen.at, ::maxOf)
            for (artist in listen.song.artists()) artists.getOrPut(artist, ::Counts).run {
                if (value > 0) good += value else bad -= value / 2
            }
        }
        for (song in liked) {
            if (isKids(song) != kids) continue
            known[song.id] = song
            songs.merge(song.id, 2.0, Double::plus)
            for (artist in song.artists()) artists.getOrPut(artist, ::Counts).good += 1.5
        }
        favourites = known.values.filter { songs.getValue(it.id) > 0.25 }.sortedByDescending { songs.getValue(it.id) }
        favouriteArtists = known.values.flatMap { it.artist.split(separators) }.map { it.trim() }.filter { it.isNotEmpty() }
            .distinctBy(::normalize).map { it to (artists[normalize(it)] ?: Counts()) }
            .filter { (_, counts) -> counts.good - counts.bad > 0.75 }.sortedByDescending { (_, counts) -> counts.good - counts.bad }
            .map { it.first }
    }

    class Source(val songs: List<Song>, val weight: Double)

    /** The next [count] songs out of [sources], in the order to play them, after the songs of [queue]. Songs in another language than [anchor] stay back, and so do remixes unless it is one. */
    fun pick(sources: List<Source>, queue: List<Song>, count: Int, anchor: Song? = null): List<Song> {
        val fused = LinkedHashMap<String, Double>()
        val found = HashMap<String, Song>()
        for (source in sources) source.songs.distinctBy { it.id }.forEachIndexed { rank, song ->
            found.putIfAbsent(song.id, song)
            fused.merge(song.id, source.weight / (RANK_FLATTENING + rank), Double::plus)
        }
        val best = fused.values.maxOrNull() ?: return emptyList()
        val draws = HashMap<String, Double>()
        val remixes = anchor != null && isRemix(anchor)
        val vietnamese = anchor?.let(::isVietnamese)
        val ids = queue.mapTo(HashSet()) { it.id }
        val titles = queue.mapTo(HashSet()) { it.titleKey() }

        class Candidate(val song: Song) {
            val artists = song.artists()
            val title = song.titleKey()
            val new = artists.none { it in this@Taste.artists }
            val score = fused.getValue(song.id) / best +
                0.8 * (artists.map { draws.getOrPut(it) { draw(it) } }.average().takeIf { !it.isNaN() } ?: 0.0) +
                0.3 * tanh(songs[song.id] ?: 0.0) - tired(song) + (if (kids && isKids(song)) 0.2 else 0.0) -
                (if (!remixes && isRemix(song)) 0.4 else 0.0) -
                if (vietnamese != null && isVietnamese(song) != vietnamese) 0.3 else 0.0
        }

        val pool = found.values
            .filter { it.id !in ids && (kids || !isKids(it)) && (it.seconds ?: 0) <= LONGEST_SONG && (songs[it.id] ?: 0.0) > -0.3 }
            .map(::Candidate).sortedByDescending { it.score }.toMutableList()
        val before = ArrayDeque(queue.takeLast(ARTIST_GAP).map { it.artists() })
        val picked = ArrayList<Song>()
        while (picked.size < count) {
            pool.removeAll { it.title in titles }
            val others = pool.filter { c -> before.lastOrNull().orEmpty().none { it in c.artists } }.ifEmpty { pool }
            // Every fourth song is by someone never heard before, however well the known ones do.
            val allowed = if (!kids && picked.size % NEW_EVERY == NEW_EVERY - 1) others.filter { it.new }.ifEmpty { others } else others
            val next = allowed.maxByOrNull { c -> c.score - if (before.any { artists -> artists.any { it in c.artists } }) 0.3 else 0.0 } ?: break
            picked += next.song
            pool -= next
            titles += next.title
            before.addLast(next.artists)
            if (before.size > ARTIST_GAP) before.removeFirst()
        }
        return picked
    }

    /** Around 0 for an artist never heard; up to 0.5 for one always enjoyed. */
    private fun draw(artist: String): Double {
        val counts = artists[artist] ?: Counts()
        val total = counts.good + counts.bad + 2
        val mean = (counts.good + 1) / total
        val spread = sqrt(mean * (1 - mean) / (total + 1))
        return (mean + spread * random.asJavaRandom().nextGaussian()).coerceIn(0.0, 1.0) - 0.5
    }

    /** Close to 1 for a song just heard, a third after a day. Children want the same song again. */
    private fun tired(song: Song): Double {
        val at = lastHeard[song.id] ?: return 0.0
        return exp(-max(0L, now - at) / DAY) * if (kids) 0.3 else 1.0
    }

    companion object {
        private const val DAY = 24 * 60 * 60 * 1000.0
        private const val RANK_FLATTENING = 10
        private const val ARTIST_GAP = 3
        private const val NEW_EVERY = 4
        private const val LONGEST_SONG = 15 * 60

        /** What hearing [heardMs] of a song says; null when it says nothing. */
        fun value(heardMs: Long, songMs: Long, finished: Boolean, skipped: Boolean): Float? {
            if (heardMs < 3_000) return null
            val share = heardMs.toFloat() / (if (songMs > 0) songMs else 240_000L)
            return when {
                finished -> if (share >= 0.5f) 1f else 0f
                skipped -> when { share < 0.25f -> -1f; share < 0.5f -> -0.5f; share < 0.8f -> 0f; else -> 0.5f }
                else -> when { share < 0.5f -> 0f; share < 0.8f -> 0.5f; else -> 1f }
            }
        }

        private val separators = Regex("\\s*(?:,|&|;|\\bft\\.?\\b|\\bfeat\\.?\\b)\\s*", RegexOption.IGNORE_CASE)

        fun Song.artists(): List<String> = artist.split(separators).map(::normalize).filter { it.isNotEmpty() }.distinct()

        private val aside = Regex("[(\\[].*?[)\\]]|\\|.*|\\b(?:ft|feat)\\b.*", RegexOption.IGNORE_CASE)
        private val version = Regex("\\b(?:remix|cover|live|lofi|lo fi|acoustic|karaoke|official|mv|music video|audio|lyrics?|ver|version|speed up|sped up)\\b")

        /** The same for every version of a song. */
        fun Song.titleKey(): String =
            normalize(normalize(title.replace(aside, " ")).replace(version, " ")).ifEmpty { normalize(title) }

        private val remix = Regex(" (?:remix|mix|lofi|lo fi|speed up|sped up|nightcore|karaoke|beat|vinahouse|nonstop) ")

        fun isRemix(song: Song): Boolean = remix.containsMatchIn(" ${normalize(song.title)} ")

        private val vietnameseLetters = Regex("[ăđơưạảấầẩẫậắằẳẵặẹẻẽếềểễệỉịĩọỏốồổỗộớờởỡợụủũứừửữựỳỵỷỹ]", RegexOption.IGNORE_CASE)

        fun isVietnamese(song: Song): Boolean = vietnameseLetters.containsMatchIn("${song.title} ${song.artist}")

        private val kidsArtist = Regex("(?:^|[,&]\\s*)bé\\s", RegexOption.IGNORE_CASE)
        private val kidsWords = Regex(
            " (?:thieu nhi|tre em|mam non|cocomelon|pinkfong|baby shark|babybus|wolfoo|super simple songs|" +
                "nursery rhymes?|for kids|kids songs?|xuan mai|chu voi con|chu ech con|con co be be|bac kim thang|mot con vit|" +
                "(?:hai|2) con than lan con|chau len ba|chau yeu ba|ca nha thuong nhau|con heo dat|kia con buom vang|ba thuong con|" +
                "di hoc ve|truong chau day la truong mam non|chi ong nau|ru con|ga trong meo con va cun con) "
        )

        fun isKids(song: Song): Boolean =
            kidsArtist.containsMatchIn(song.artist) || kidsWords.containsMatchIn(" ${normalize("${song.title} ${song.artist}")} ")
    }
}
