package com.nuvio.app.features.cloud

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CloudLibraryAlternatesTest {
    private fun torrent(id: String, name: String, vararg files: Pair<String, String>) = CloudLibraryItem(
        providerId = "realdebrid",
        providerName = "Real-Debrid",
        id = id,
        type = CloudLibraryItemType.Torrent,
        name = name,
        files = files.map { (fileId, fileName) -> CloudLibraryFile(id = fileId, name = fileName) },
    )

    @Test
    fun `same episode from another torrent is found and other episodes are not`() {
        val refused = torrent("A", "American.Dad.S05.720p", "l1" to "American.Dad.S05E03.720p.mkv", "l2" to "American.Dad.S05E04.720p.mkv")
        val other = torrent("B", "American Dad! Season 5", "l3" to "American Dad! - S05E03 - Title.mkv", "l4" to "American Dad! - S05E05.mkv")
        val unrelated = torrent("C", "Family.Guy.S05", "l5" to "Family.Guy.S05E03.mkv")

        val found = CloudLibraryAlternates.find(listOf(refused, other, unrelated), refused, refused.files.first())

        assertEquals(listOf("l3"), found.map { it.file.id })
    }

    @Test
    fun `episode files without a title take the torrent title`() {
        val refused = torrent("A", "Show.Name.S01.1080p", "l1" to "S01E02.mkv")
        val other = torrent("B", "Show.Name.S01E02.720p", "l2" to "Show.Name.S01E02.720p.mkv")

        val found = CloudLibraryAlternates.find(listOf(refused, other), refused, refused.files.first())

        assertEquals(listOf("l2"), found.map { it.file.id })
    }

    @Test
    fun `movies match on title and year only`() {
        val refused = torrent("A", "Some.Movie.2010.1080p", "l1" to "Some.Movie.2010.1080p.mkv")
        val sameMovie = torrent("B", "Some Movie (2010) 720p", "l2" to "Some Movie (2010) 720p.mp4")
        val remake = torrent("C", "Some.Movie.2021.1080p", "l3" to "Some.Movie.2021.1080p.mkv")

        val found = CloudLibraryAlternates.find(listOf(refused, sameMovie, remake), refused, refused.files.first())

        assertEquals(listOf("l2"), found.map { it.file.id })
    }

    @Test
    fun `names without an episode tag or year match nothing`() {
        val refused = torrent("A", "Random Clip", "l1" to "clip.mkv")
        val other = torrent("B", "Random Clip", "l2" to "clip.mkv")

        assertTrue(CloudLibraryAlternates.find(listOf(refused, other), refused, refused.files.first()).isEmpty())
    }

    @Test
    fun `samples and extras are never picked`() {
        val refused = torrent("A", "Some.Movie.2010.1080p", "l1" to "Some.Movie.2010.1080p.mkv", "l2" to "Some.Movie.2010.sample.mkv")
        val extras = torrent("B", "Some Movie 2010 Extras", "l3" to "Featurettes/Some.Movie.2010.Making.Of.mkv")

        assertTrue(CloudLibraryAlternates.find(listOf(refused, extras), refused, refused.files.first()).isEmpty())
    }

    @Test
    fun `shows with different years do not match`() {
        val refused = torrent("A", "Doctor.Who.2005.S01", "l1" to "Doctor.Who.2005.S01E02.mkv")
        val classic = torrent("B", "Doctor Who (1963)", "l2" to "Doctor Who (1963) - S01E02.mkv")
        val sameShow = torrent("C", "Doctor Who S01", "l3" to "Doctor.Who.S01E02.720p.mkv")

        val found = CloudLibraryAlternates.find(listOf(refused, classic, sameShow), refused, refused.files.first())

        assertEquals(listOf("l3"), found.map { it.file.id })
    }

    @Test
    fun `daily shows named by date are not movies`() {
        val refused = torrent("A", "The.Daily.Show.2024.01.15", "l1" to "The.Daily.Show.2024.01.15.mkv")
        val other = torrent("B", "The.Daily.Show.2024.02.20", "l2" to "The.Daily.Show.2024.02.20.mkv")

        assertTrue(CloudLibraryAlternates.find(listOf(refused, other), refused, refused.files.first()).isEmpty())
    }

    @Test
    fun `much smaller copies are not the same video`() {
        val refused = CloudLibraryItem(
            providerId = "realdebrid", providerName = "Real-Debrid", id = "A", type = CloudLibraryItemType.Torrent,
            name = "Some.Movie.2010.1080p",
            files = listOf(CloudLibraryFile(id = "l1", name = "Some.Movie.2010.1080p.mkv", sizeBytes = 10_000)),
        )
        val tiny = CloudLibraryItem(
            providerId = "realdebrid", providerName = "Real-Debrid", id = "B", type = CloudLibraryItemType.Torrent,
            name = "Some.Movie.2010.720p",
            files = listOf(CloudLibraryFile(id = "l2", name = "Some.Movie.2010.720p.mkv", sizeBytes = 1_000)),
        )

        assertTrue(CloudLibraryAlternates.find(listOf(refused, tiny), refused, refused.files.first()).isEmpty())
    }
}
