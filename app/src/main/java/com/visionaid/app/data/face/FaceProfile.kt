package com.visionaid.app.data.face

import java.util.UUID

data class FaceProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val embedding: List<Float>? = null,
    val photoBase64: String? = null,
    val enrolledAt: Long = System.currentTimeMillis(),
    val multiAngleEmbeddings: List<List<Float>>? = null,
    /**
     * Identifies the model + preprocessing pipeline that produced the embeddings
     * (see [FaceRecognitionManager.pipelineId]). Null for profiles enrolled before
     * versioning existed. Embeddings from different pipelines are not comparable.
     */
    val pipelineId: String? = null,
    /**
     * Head yaw (degrees) for each entry of [multiAngleEmbeddings], same order.
     * The final centroid entry uses 0. Null for profiles saved before pose tracking.
     */
    val poseYaw: List<Float>? = null
) {
    /**
     * Returns all registered embeddings for this profile (one per captured pose),
     * with null-safe fallback to the primary embedding for backwards compatibility.
     */
    fun getAllEmbeddings(): List<List<Float>> {
        val multi = multiAngleEmbeddings
        if (!multi.isNullOrEmpty()) {
            return multi
        }
        val single = embedding
        if (!single.isNullOrEmpty()) {
            return listOf(single)
        }
        return emptyList()
    }

    /** True when this profile was made by an older pipeline and should be scanned again. */
    fun needsRescan(currentPipelineId: String): Boolean = pipelineId != currentPipelineId
}
