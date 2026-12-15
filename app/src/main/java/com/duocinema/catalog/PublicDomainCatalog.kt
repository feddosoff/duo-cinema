package com.duocinema.catalog

import com.duocinema.domain.model.MovieItem
import com.duocinema.domain.model.TorrentCandidate

/**
 * 100% legal built-in Open-License / Public-Domain demo catalog so first-time users from GitHub,
 * Reddit, or Hacker News can immediately test dual subtitles and DLNA GPU burn-in casting in 1 tap
 * without installing any third-party add-ons!
 */
object PublicDomainCatalog {

    val DEMO_MOVIES: List<MovieItem> = listOf(
        MovieItem(
            id = "tt1727587",
            title = "Sintel (Blender Open Movie)",
            year = 2010,
            imdbId = "tt1727587",
            posterUrl = "https://upload.wikimedia.org/wikipedia/commons/thumb/8/8f/Sintel_poster.jpg/512px-Sintel_poster.jpg",
            candidates = listOf(
                TorrentCandidate(
                    id = "pd_sintel_1080p",
                    title = "Sintel (2010) 1080p • Creative Commons Direct HTTPS",
                    magnetUri = "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/Sintel.mp4",
                    infoHash = "pd_sintel_1080p",
                    source = "Open License",
                    seeders = 999,
                    leechers = 0,
                    sizeBytes = 192L * 1024L * 1024L,
                    quality = "1080p"
                )
            )
        ).let { it.copy(bestCandidate = it.candidates.first()) },
        MovieItem(
            id = "tt2285752",
            title = "Tears of Steel (Blender Open Movie)",
            year = 2012,
            imdbId = "tt2285752",
            posterUrl = "https://upload.wikimedia.org/wikipedia/commons/thumb/7/70/Tos-poster.png/512px-Tos-poster.png",
            candidates = listOf(
                TorrentCandidate(
                    id = "pd_tos_1080p",
                    title = "Tears of Steel (2012) 1080p • Creative Commons Direct HTTPS",
                    magnetUri = "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/TearsOfSteel.mp4",
                    infoHash = "pd_tos_1080p",
                    source = "Open License",
                    seeders = 999,
                    leechers = 0,
                    sizeBytes = 185L * 1024L * 1024L,
                    quality = "1080p"
                )
            )
        ).let { it.copy(bestCandidate = it.candidates.first()) },
        MovieItem(
            id = "tt1254207",
            title = "Big Buck Bunny (Blender Open Movie)",
            year = 2008,
            imdbId = "tt1254207",
            posterUrl = "https://upload.wikimedia.org/wikipedia/commons/thumb/c/c5/Big_buck_bunny_poster_big.jpg/512px-Big_buck_bunny_poster_big.jpg",
            candidates = listOf(
                TorrentCandidate(
                    id = "pd_bbb_1080p",
                    title = "Big Buck Bunny (2008) 1080p • Creative Commons Direct HTTPS",
                    magnetUri = "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4",
                    infoHash = "pd_bbb_1080p",
                    source = "Open License",
                    seeders = 999,
                    leechers = 0,
                    sizeBytes = 158L * 1024L * 1024L,
                    quality = "1080p"
                )
            )
        ).let { it.copy(bestCandidate = it.candidates.first()) },
        MovieItem(
            id = "tt0063350",
            title = "Night of the Living Dead (Public Domain)",
            year = 1968,
            imdbId = "tt0063350",
            posterUrl = "https://upload.wikimedia.org/wikipedia/commons/thumb/1/14/Night_of_the_Living_Dead_%281968%29_theatrical_poster.jpg/512px-Night_of_the_Living_Dead_%281968%29_theatrical_poster.jpg",
            candidates = listOf(
                TorrentCandidate(
                    id = "pd_notld_1968",
                    title = "Night of the Living Dead (1968) • Internet Archive Public Domain",
                    magnetUri = "https://archive.org/download/night_of_the_living_dead/night_of_the_living_dead_512kb.mp4",
                    infoHash = "pd_notld_1968",
                    source = "Internet Archive",
                    seeders = 999,
                    leechers = 0,
                    sizeBytes = 420L * 1024L * 1024L,
                    quality = "HD"
                )
            )
        ).let { it.copy(bestCandidate = it.candidates.first()) }
    )

    fun search(query: String): List<MovieItem> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return DEMO_MOVIES
        return DEMO_MOVIES.filter { movie ->
            movie.title.lowercase().contains(q) ||
                movie.imdbId?.lowercase() == q ||
                movie.year?.toString() == q
        }
    }
}
