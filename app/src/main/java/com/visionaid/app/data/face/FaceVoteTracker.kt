package com.visionaid.app.data.face

/**
 * Smooths live recognition over several frames: a person is only reported once they
 * have been matched in at least [requiredVotes] of the last [windowSize] analyzed frames.
 * This stops a single bad frame from announcing the wrong name.
 */
class FaceVoteTracker(
    private val windowSize: Int = 5,
    private val requiredVotes: Int = 3
) {
    private val history = ArrayDeque<List<FaceMatchResult>>()

    /** Adds one frame's matches (empty list = nobody matched) and returns the confirmed matches. */
    fun addFrame(matches: List<FaceMatchResult>): List<FaceMatchResult> {
        history.addLast(matches)
        while (history.size > windowSize) history.removeFirst()

        val byProfile = history.flatten().groupBy { it.profile.id }
        return byProfile.values
            .filter { it.size >= requiredVotes }
            .map { votes ->
                // Report the most recent result for that person, with the average score.
                val latest = votes.last()
                val avgScore = votes.map { it.score }.average().toFloat()
                latest.copy(score = avgScore)
            }
            .sortedByDescending { it.score }
    }

    fun reset() = history.clear()
}
