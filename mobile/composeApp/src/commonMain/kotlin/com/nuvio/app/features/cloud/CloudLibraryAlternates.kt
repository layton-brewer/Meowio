package com.nuvio.app.features.cloud

/** One file of one cloud item, as a playback choice. */
internal data class CloudPlaybackChoice(
    val item: CloudLibraryItem,
    val file: CloudLibraryFile,
)

/**
 * Other copies of the same episode or movie in the user's cloud library, used when the service
 * refuses the file that was picked for good (Real-Debrid "infringing_file", a file it no longer has).
 *
 * An episode matches on the show title and its SxxEyy tag ("American.Dad.S05E03.720p" and
 * "American Dad! - S05E03 - Title" are the same episode); a movie matches on its title and year.
 * A show year ("Doctor Who (2005)") must agree when both names carry one. Samples, trailers and
 * other extras, daily shows named by date, and files far smaller than the original are never
 * matched, so a wrong file is never played.
 */
internal object CloudLibraryAlternates {

    fun find(
        items: List<CloudLibraryItem>,
        item: CloudLibraryItem,
        file: CloudLibraryFile,
        limit: Int = MAX_ALTERNATES,
    ): List<CloudPlaybackChoice> {
        if (isExtra(file.name)) return emptyList()
        val wanted = mediaKey(item, file) ?: return emptyList()
        return items.asSequence()
            .flatMap { candidateItem -> candidateItem.files.asSequence().map { CloudPlaybackChoice(candidateItem, it) } }
            .filter { (candidateItem, candidateFile) ->
                candidateFile.playable &&
                    !(candidateItem.providerId == item.providerId && candidateItem.id == item.id && candidateFile.id == file.id)
            }
            // A whole-torrent entry plays the torrent's largest file, which is not a given episode.
            .filterNot { (_, candidateFile) -> wanted.episode != null && candidateFile.id.orEmpty().startsWith(RD_LOOKUP_PREFIX) }
            .filterNot { (_, candidateFile) -> isExtra(candidateFile.name) }
            .filter { (_, candidateFile) -> sizeFits(file.sizeBytes, candidateFile.sizeBytes) }
            .filter { (candidateItem, candidateFile) -> mediaKey(candidateItem, candidateFile)?.matches(wanted) == true }
            // Another torrent first: a second file of the refused torrent is likely refused too.
            .sortedBy { (candidateItem, _) -> candidateItem.providerId == item.providerId && candidateItem.id == item.id }
            .take(limit)
            .toList()
    }

    /**
     * [titleYear] is a year written next to the title ("Show (2005) S01E02"); it is not part of the
     * episode key, but two different years mean two different shows.
     */
    internal data class MediaKey(
        val title: String,
        val season: Int?,
        val episode: Int?,
        val year: Int?,
        val titleYear: Int? = null,
    ) {
        fun matches(other: MediaKey): Boolean =
            title == other.title && season == other.season && episode == other.episode && year == other.year &&
                (titleYear == null || other.titleYear == null || titleYear == other.titleYear)
    }

    internal fun mediaKey(item: CloudLibraryItem, file: CloudLibraryFile): MediaKey? {
        val fileName = file.name.substringAfterLast('/').substringAfterLast('\\')
        episodeKey(fileName)?.let { key ->
            // "S01E02.mkv" inside "Show.Name.S01.1080p": the title comes from the torrent.
            if (key.title.isNotEmpty()) return key
            val (itemTitle, itemYear) = titleBefore(item.name, SEASON_TAG.find(item.name)?.range?.first)
            return key.copy(title = itemTitle, titleYear = itemYear).takeIf { itemTitle.isNotEmpty() }
        }
        // A one-file torrent's file is often named after the torrent, or the torrent names the episode.
        episodeKey(item.name)?.takeIf { it.title.isNotEmpty() && item.files.count { it.playable } <= 1 }?.let { return it }
        return movieKey(fileName) ?: movieKey(item.name)?.takeIf { item.files.count { it.playable } <= 1 }
    }

    private fun episodeKey(name: String): MediaKey? {
        val match = EPISODE_TAG.find(name) ?: return null
        val groups = match.groupValues
        val season = groups[1].ifEmpty { groups[3] }.toIntOrNull() ?: return null
        val episode = groups[2].ifEmpty { groups[4] }.toIntOrNull() ?: return null
        val (title, titleYear) = titleBefore(name, match.range.first)
        return MediaKey(title = title, season = season, episode = episode, year = null, titleYear = titleYear)
    }

    private fun movieKey(name: String): MediaKey? {
        val match = YEAR.find(name) ?: return null
        // "The.Daily.Show.2024.01.15": a date names one episode, not a movie year.
        if (DATE_AFTER_YEAR.find(name, match.range.last + 1)?.range?.first == match.range.last + 1) return null
        val title = titleBefore(name, match.range.first).first.takeIf { it.isNotEmpty() } ?: return null
        return MediaKey(title = title, season = null, episode = null, year = match.groupValues[1].toInt())
    }

    /**
     * The title part of a release name, lower case, letters and digits only, and a trailing year
     * ("Show (2005) S01E02") split off.
     */
    private fun titleBefore(name: String, end: Int?): Pair<String, Int?> {
        val raw = if (end != null) name.substring(0, end) else name
        val words = raw.lowercase()
            .replace("&", " and ")
            .replace(NON_ALPHANUMERIC, " ")
            .trim()
            .split(' ')
            .filter { it.isNotEmpty() }
            .toMutableList()
        var year: Int? = null
        if (words.size > 1 && words.last().matches(YEAR_WORD)) year = words.removeAt(words.lastIndex).toInt()
        return words.joinToString(" ") to year
    }

    private fun isExtra(name: String): Boolean {
        val normalized = name.replace('\\', '/')
        val segments = normalized.split('/')
        return EXTRA_WORD.containsMatchIn(segments.last()) ||
            segments.dropLast(1).any { it.trim().lowercase() in EXTRA_FOLDERS }
    }

    /** A copy far smaller than the original is a sample or a cut, not the same video. */
    private fun sizeFits(originalBytes: Long?, candidateBytes: Long?): Boolean {
        if (originalBytes == null || candidateBytes == null || originalBytes <= 0L) return true
        return candidateBytes * 10 >= originalBytes * 4
    }

    private const val MAX_ALTERNATES = 4
    private val EPISODE_TAG = Regex(
        "(?<![a-z0-9])(?:s(\\d{1,2})[ ._-]?e(\\d{1,3})|(\\d{1,2})x(\\d{2,3}))(?![0-9])",
        RegexOption.IGNORE_CASE,
    )
    private val SEASON_TAG = Regex("(?<![a-z0-9])(?:s\\d{1,2}|season[ ._-]?\\d{1,2})(?![0-9])", RegexOption.IGNORE_CASE)
    private val YEAR = Regex("(?<![0-9])((?:19|20)\\d{2})(?![0-9])")
    private val YEAR_WORD = Regex("(?:19|20)\\d{2}")
    private val DATE_AFTER_YEAR = Regex("[ ._-](?:0[1-9]|1[0-2])[ ._-](?:0[1-9]|[12]\\d|3[01])(?![0-9])")
    private val NON_ALPHANUMERIC = Regex("[^a-z0-9]+")
    private val EXTRA_WORD = Regex(
        "(?:^|[^a-z0-9])(?:sample|trailer|featurettes?|extras?|behind[ ._-]the[ ._-]scenes|deleted[ ._-]scenes?|interviews?|making[ ._-]of)(?:[^a-z0-9]|$)",
        RegexOption.IGNORE_CASE,
    )
    private val EXTRA_FOLDERS = setOf("sample", "samples", "extras", "featurettes", "trailers", "interviews", "behind the scenes", "deleted scenes")
}
