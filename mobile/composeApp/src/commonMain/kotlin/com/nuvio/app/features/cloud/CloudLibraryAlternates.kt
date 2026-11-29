package com.nuvio.app.features.cloud

/** One file of one cloud item, as a playback choice. */
internal data class CloudPlaybackChoice(
    val item: CloudLibraryItem,
    val file: CloudLibraryFile,
)

/**
 * Other copies of the same episode or movie in the user's cloud library, used when the service
 * refuses the file that was picked (Real-Debrid "infringing_file", a dead hoster link...).
 *
 * An episode matches on the show title and its SxxEyy tag ("American.Dad.S05E03.720p" and
 * "American Dad! - S05E03 - Title" are the same episode); a movie matches on its title and year.
 * Nothing without a clear tag or year is matched, so a wrong file is never played.
 */
internal object CloudLibraryAlternates {

    fun find(
        items: List<CloudLibraryItem>,
        item: CloudLibraryItem,
        file: CloudLibraryFile,
        limit: Int = MAX_ALTERNATES,
    ): List<CloudPlaybackChoice> {
        val wanted = mediaKey(item, file) ?: return emptyList()
        return items.asSequence()
            .flatMap { candidateItem -> candidateItem.files.asSequence().map { CloudPlaybackChoice(candidateItem, it) } }
            .filter { (candidateItem, candidateFile) ->
                candidateFile.playable &&
                    !(candidateItem.providerId == item.providerId && candidateItem.id == item.id && candidateFile.id == file.id)
            }
            // A whole-torrent entry plays the torrent's largest file, which is not a given episode.
            .filterNot { (_, candidateFile) -> wanted.episode != null && candidateFile.id.orEmpty().startsWith(RD_LOOKUP_PREFIX) }
            .filter { (candidateItem, candidateFile) -> mediaKey(candidateItem, candidateFile) == wanted }
            // Another torrent first: a second file of the refused torrent is likely refused too.
            .sortedBy { (candidateItem, _) -> candidateItem.providerId == item.providerId && candidateItem.id == item.id }
            .take(limit)
            .toList()
    }

    internal data class MediaKey(val title: String, val season: Int?, val episode: Int?, val year: Int?)

    internal fun mediaKey(item: CloudLibraryItem, file: CloudLibraryFile): MediaKey? {
        val fileName = file.name.substringAfterLast('/').substringAfterLast('\\')
        episodeKey(fileName)?.let { key ->
            // "S01E02.mkv" inside "Show.Name.S01.1080p": the title comes from the torrent.
            if (key.title.isNotEmpty()) return key
            val itemTitle = titleBefore(item.name, SEASON_TAG.find(item.name)?.range?.first)
            return key.copy(title = itemTitle).takeIf { itemTitle.isNotEmpty() }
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
        return MediaKey(title = titleBefore(name, match.range.first), season = season, episode = episode, year = null)
    }

    private fun movieKey(name: String): MediaKey? {
        val match = YEAR.find(name) ?: return null
        val title = titleBefore(name, match.range.first).takeIf { it.isNotEmpty() } ?: return null
        return MediaKey(title = title, season = null, episode = null, year = match.groupValues[1].toInt())
    }

    /** The title part of a release name, lower case, letters and digits only, without a trailing year. */
    private fun titleBefore(name: String, end: Int?): String {
        val raw = if (end != null) name.substring(0, end) else name
        val words = raw.lowercase()
            .replace("&", " and ")
            .replace(NON_ALPHANUMERIC, " ")
            .trim()
            .split(' ')
            .filter { it.isNotEmpty() }
            .toMutableList()
        // "Show (2005) S01E02": the year belongs to the show, not to the key.
        if (words.size > 1 && words.last().matches(YEAR_WORD)) words.removeAt(words.lastIndex)
        return words.joinToString(" ")
    }

    private const val MAX_ALTERNATES = 4
    private val EPISODE_TAG = Regex(
        "(?<![a-z0-9])(?:s(\\d{1,2})[ ._-]?e(\\d{1,3})|(\\d{1,2})x(\\d{2,3}))(?![0-9])",
        RegexOption.IGNORE_CASE,
    )
    private val SEASON_TAG = Regex("(?<![a-z0-9])(?:s\\d{1,2}|season[ ._-]?\\d{1,2})(?![0-9])", RegexOption.IGNORE_CASE)
    private val YEAR = Regex("(?<![0-9])((?:19|20)\\d{2})(?![0-9])")
    private val YEAR_WORD = Regex("(?:19|20)\\d{2}")
    private val NON_ALPHANUMERIC = Regex("[^a-z0-9]+")
}
