package ru.charikov.ytmcar.player

import ru.charikov.ytmcar.ytm.YtmTrack

enum class TrackRating {
    LIKED,
    DISLIKED,
    INDIFFERENT
}

/**
 * In-memory rating state for tracks, synchronized with loaded Liked Music and optimistic UI updates.
 */
class TrackRatingStore {
    private val ratings = HashMap<String, TrackRating>()

    fun syncLikedTracks(liked: List<YtmTrack>) {
        val likedIds = liked.mapNotNull { it.videoId.takeIf { id -> id.isNotBlank() } }.toHashSet()
        val it = ratings.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value == TrackRating.LIKED && e.key !in likedIds) {
                it.remove()
            }
        }
        for (id in likedIds) {
            if (ratings[id] != TrackRating.DISLIKED) {
                ratings[id] = TrackRating.LIKED
            }
        }
    }

    fun ratingOf(videoId: String?): TrackRating {
        if (videoId.isNullOrBlank()) return TrackRating.INDIFFERENT
        return ratings[videoId] ?: TrackRating.INDIFFERENT
    }

    fun isLiked(videoId: String?): Boolean = ratingOf(videoId) == TrackRating.LIKED

    fun isDisliked(videoId: String?): Boolean = ratingOf(videoId) == TrackRating.DISLIKED

    fun toggleLike(videoId: String): Pair<TrackRating, TrackRating> {
        val prev = ratingOf(videoId)
        val next = if (prev == TrackRating.LIKED) TrackRating.INDIFFERENT else TrackRating.LIKED
        setRating(videoId, next)
        return prev to next
    }

    fun markDisliked(videoId: String): Pair<TrackRating, TrackRating> {
        val prev = ratingOf(videoId)
        setRating(videoId, TrackRating.DISLIKED)
        return prev to TrackRating.DISLIKED
    }

    fun setRating(videoId: String, rating: TrackRating) {
        if (videoId.isBlank()) return
        if (rating == TrackRating.INDIFFERENT) ratings.remove(videoId) else ratings[videoId] = rating
    }

    fun clear() {
        ratings.clear()
    }
}
