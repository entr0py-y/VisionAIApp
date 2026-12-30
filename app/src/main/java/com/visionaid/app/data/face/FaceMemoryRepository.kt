package com.visionaid.app.data.face

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.util.Base64
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

data class FaceMatchResult(
    val profile: FaceProfile,
    val score: Float,
    val confidencePercent: Int,
    val isHunch: Boolean = false,
    /** Score of the runner-up profile for the same face (0 if none). */
    val runnerUpScore: Float = 0f
) {
    // Backwards compatibility for callers using .first / .second
    val first: FaceProfile get() = profile
    val second: Float get() = score
}

/** Limits a face must meet before it is used for enrollment or recognition. */
data class FaceQualityPolicy(
    val minEyeDistancePx: Float,
    val maxYawDegrees: Float,
    val maxPitchDegrees: Float,
    val minSharpness: Float,
    val minBrightness: Float,
    val maxBrightness: Float
) {
    companion object {
        /** Live recognition: lenient enough for ESP32-CAM frames, strict enough to drop junk. */
        val RECOGNITION = FaceQualityPolicy(
            minEyeDistancePx = 28f,
            maxYawDegrees = 75f,
            maxPitchDegrees = 35f,
            minSharpness = 20f,
            minBrightness = 35f,
            maxBrightness = 225f
        )

        /** Enrollment: stricter on image quality, but accepts profile views so they can be stored. */
        val ENROLLMENT = FaceQualityPolicy(
            minEyeDistancePx = 40f,
            maxYawDegrees = 75f,
            maxPitchDegrees = 30f,
            minSharpness = 35f,
            minBrightness = 45f,
            maxBrightness = 220f
        )

        /** Single gallery photo: may be small, but must still be clear and frontal. */
        val GALLERY_PHOTO = ENROLLMENT.copy(minEyeDistancePx = 30f, maxYawDegrees = 25f, maxPitchDegrees = 22f)
    }
}

/** One usable, aligned face with its embedding. */
data class FaceSample(
    val embedding: FloatArray,
    val aligned: Bitmap,
    val yaw: Float,
    val pitch: Float,
    val eyeDistancePx: Float,
    val stats: AlignedFaceStats
)

sealed class FaceSampleResult {
    data class Ok(val sample: FaceSample) : FaceSampleResult()

    /** [reason] is for logs; [guidance] is short enough to show or speak to the user. */
    data class Rejected(val reason: String, val guidance: String) : FaceSampleResult()
}

class FaceMemoryRepository(
    context: Context,
    private val recognitionManager: FaceRecognitionManager
) {
    private val tag = "FaceMemoryRepo"
    private val calibTag = "FaceCalib"
    private val prefs = context.getSharedPreferences("visionaid_face_memory", Context.MODE_PRIVATE)
    private val gson = Gson()

    private val _profiles = MutableStateFlow<List<FaceProfile>>(emptyList())
    val profiles: StateFlow<List<FaceProfile>> = _profiles.asStateFlow()

    /** Pipeline id of embeddings produced right now; profiles with a different id need a re-scan. */
    val currentPipelineId: String get() = recognitionManager.pipelineId

    companion object {
        const val MAX_PROFILES = 5

        /**
         * Baseline cosine threshold for one flip-fused probe vs one enrolled pose; set per model.
         * The effective threshold can be raised automatically (see [matchThreshold]).
         */
        val BASE_MATCH_THRESHOLD = FaceRecognitionManager.MODEL.baseThreshold

        /** Upper bound for the automatically raised threshold. */
        val MAX_MATCH_THRESHOLD = FaceRecognitionManager.MODEL.maxThreshold

        /** Safety gap kept above the most similar pair of *different* enrolled people. */
        const val IMPOSTOR_SAFETY_GAP = 0.08f

        /** Best person must beat the runner-up by at least this much. */
        const val MIN_MATCH_MARGIN = 0.08f

        /** Frontal enrollment samples this far from the frontal average are discarded as outliers. */
        val MIN_SAMPLE_CONSISTENCY = FaceRecognitionManager.MODEL.minSampleConsistency

        /** Profile-view samples naturally look less alike, so they get a looser outlier check. */
        const val MIN_PROFILE_CONSISTENCY = 0.15f

        /** Yaw (degrees) from which a face counts as a profile/angled view. */
        const val PROFILE_YAW_DEG = 25f

        /** A probe is only compared with stored poses within this many degrees of its own yaw. */
        const val POSE_MATCH_WINDOW_DEG = 20f

        /** Probe yaw below this uses every stored pose: frontal faces need no pose filtering. */
        const val FRONTAL_YAW_DEG = 25f

        /** Backwards-compatible name used elsewhere in the app. */
        val CONFIDENT_MATCH_THRESHOLD = BASE_MATCH_THRESHOLD
    }

    /**
     * Effective match threshold. Starts at [BASE_MATCH_THRESHOLD] and is raised when two
     * enrolled people look alike to the model, so they cannot be mistaken for each other.
     */
    @Volatile
    var matchThreshold: Float = BASE_MATCH_THRESHOLD
        private set

    private val detector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setMinFaceSize(0.04f)
            .build()
    )

    init {
        loadProfiles()
    }

    // ---------------------------------------------------------------------------------------
    // Persistence
    // ---------------------------------------------------------------------------------------

    private fun loadProfiles() {
        val json = prefs.getString("saved_profiles", null)
        if (!json.isNullOrBlank()) {
            try {
                val type = object : TypeToken<List<FaceProfile>>() {}.type
                val list: List<FaceProfile> = gson.fromJson(json, type) ?: emptyList()
                val sanitized = list.map { profile ->
                    if (profile.multiAngleEmbeddings == null && profile.embedding != null) {
                        profile.copy(multiAngleEmbeddings = listOf(profile.embedding))
                    } else {
                        profile
                    }
                }
                _profiles.value = sanitized
                val stale = sanitized.count { it.needsRescan(currentPipelineId) }
                Log.i(tag, "Loaded ${sanitized.size} face profiles ($stale need a re-scan).")
            } catch (e: Exception) {
                Log.e(tag, "Failed to parse profiles: ${e.message}")
            }
        }
        recomputeThreshold()
    }

    private fun saveProfiles(list: List<FaceProfile>) {
        _profiles.value = list
        prefs.edit().putString("saved_profiles", gson.toJson(list)).apply()
        recomputeThreshold()
    }

    fun deleteProfile(id: String) {
        val updated = _profiles.value.filter { it.id != id }
        saveProfiles(updated)
        Log.i(tag, "Deleted profile ID: $id (Remaining: ${updated.size})")
    }

    /** Removes every profile enrolled with an older model/pipeline. Returns how many were removed. */
    fun removeStaleProfiles(): Int {
        val (stale, current) = _profiles.value.partition { it.needsRescan(currentPipelineId) }
        if (stale.isNotEmpty()) saveProfiles(current)
        Log.i(tag, "Removed ${stale.size} old-scan profiles.")
        return stale.size
    }

    fun clearAllProfiles() {
        saveProfiles(emptyList())
        Log.i(tag, "Cleared all face profiles from memory.")
    }

    // ---------------------------------------------------------------------------------------
    // Threshold calibration
    // ---------------------------------------------------------------------------------------

    /**
     * Embeddings of a profile that can be compared with what the current pipeline produces.
     * Profiles from an older pipeline only contribute their first (eye-aligned) embedding,
     * since their extra embeddings came from a different crop and inflate false matches.
     */
    private fun comparableEmbeddings(profile: FaceProfile): List<FloatArray> {
        val all = profile.getAllEmbeddings()
            .map { it.toFloatArray() }
            .filter { it.size == recognitionManager.embeddingSize }
        return if (profile.needsRescan(currentPipelineId)) all.take(1) else all
    }

    /** Stored embeddings paired with their head yaw (NaN when unknown, e.g. older profiles). */
    private fun comparablePoses(profile: FaceProfile): List<Pair<FloatArray, Float>> {
        val embs = comparableEmbeddings(profile)
        val yaws = profile.poseYaw
        return embs.mapIndexed { i, e -> e to (yaws?.getOrNull(i) ?: Float.NaN) }
    }

    /**
     * Whether a stored pose is a fair comparison for a probe. Frontal probes use every pose;
     * angled probes use only poses at a similar angle (a profile should be compared with profiles).
     */
    private fun isPoseCompatible(poseYaw: Float, probeYaw: Float): Boolean {
        if (poseYaw.isNaN()) return true
        if (abs(probeYaw) < FRONTAL_YAW_DEG) return true
        return abs(abs(poseYaw) - abs(probeYaw)) <= POSE_MATCH_WINDOW_DEG
    }

    /**
     * Raises the threshold above the similarity of the two most alike *different* enrolled
     * people, so the model's own confusion between them cannot produce a match.
     */
    private fun recomputeThreshold() {
        val list = _profiles.value
        var maxImpostor = -1f
        var pair = ""
        for (i in list.indices) {
            val a = comparableEmbeddings(list[i])
            for (j in i + 1 until list.size) {
                val b = comparableEmbeddings(list[j])
                for (ea in a) for (eb in b) {
                    val s = recognitionManager.cosineSimilarity(ea, eb)
                    if (s > maxImpostor) {
                        maxImpostor = s
                        pair = "${list[i].name}~${list[j].name}"
                    }
                }
            }
        }
        matchThreshold = if (maxImpostor > 0f) {
            (maxImpostor + IMPOSTOR_SAFETY_GAP).coerceIn(BASE_MATCH_THRESHOLD, MAX_MATCH_THRESHOLD)
        } else {
            BASE_MATCH_THRESHOLD
        }
        Log.i(calibTag, "threshold=${"%.3f".format(matchThreshold)} maxImpostor=${"%.3f".format(maxImpostor)} ($pair)")
    }

    /**
     * Maps a raw score to a user-facing percentage: the threshold maps to 60%,
     * threshold + 0.30 and above to 99%.
     */
    fun calculateConfidencePercent(score: Float): Int {
        val t = matchThreshold
        val ratio = ((score - t) / 0.30f).coerceIn(0f, 1f)
        return (60 + ratio * 39f).roundToInt()
    }

    // ---------------------------------------------------------------------------------------
    // Detection, alignment and quality gate
    // ---------------------------------------------------------------------------------------

    suspend fun detectFaces(bitmap: Bitmap): List<Face> = suspendCancellableCoroutine { cont ->
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            detector.process(image)
                .addOnSuccessListener { faces -> if (cont.isActive) cont.resume(faces) }
                .addOnFailureListener { e ->
                    Log.w(tag, "MLKit face detection error: ${e.message}")
                    if (cont.isActive) cont.resume(emptyList())
                }
        } catch (e: Exception) {
            Log.e(tag, "Error processing image for face detection: ${e.message}")
            if (cont.isActive) cont.resume(emptyList())
        }
    }

    /** Detects faces; if none are found, retries at 90/180/270 degrees (for unrotated photos). */
    private suspend fun detectWithRotationFallback(bitmap: Bitmap): Pair<List<Face>, Bitmap> {
        val faces = detectFaces(bitmap)
        if (faces.isNotEmpty()) return faces to bitmap
        for (angle in listOf(90f, 180f, 270f)) {
            val rotated = rotateBitmap(bitmap, angle)
            val detected = detectFaces(rotated)
            if (detected.isNotEmpty()) {
                Log.d(tag, "Detected ${detected.size} faces after rotating $angle degrees")
                return detected to rotated
            }
        }
        return emptyList<Face>() to bitmap
    }

    private fun landmarksOf(face: Face): FaceLandmarks5? {
        val e1 = face.getLandmark(FaceLandmark.LEFT_EYE)?.position ?: return null
        val e2 = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position ?: return null
        val m1 = face.getLandmark(FaceLandmark.MOUTH_LEFT)?.position
        val m2 = face.getLandmark(FaceLandmark.MOUTH_RIGHT)?.position
        val nose = face.getLandmark(FaceLandmark.NOSE_BASE)?.position

        // Order by x so the result is right for both normal and mirrored (front camera) images.
        val (leftEye, rightEye) = if (e1.x <= e2.x) e1 to e2 else e2 to e1
        val (mouthLeft, mouthRight) = when {
            m1 != null && m2 != null -> if (m1.x <= m2.x) m1 to m2 else m2 to m1
            else -> null to null // one mouth corner alone could be matched to the wrong template point
        }
        return FaceLandmarks5(
            PointF(leftEye.x, leftEye.y),
            PointF(rightEye.x, rightEye.y),
            nose?.let { PointF(it.x, it.y) },
            mouthLeft?.let { PointF(it.x, it.y) },
            mouthRight?.let { PointF(it.x, it.y) }
        )
    }

    /**
     * Aligns one detected face, checks it against [policy], and extracts its embedding.
     * Cheap checks (size, pose) run before the warp and the model.
     */
    fun buildSample(bitmap: Bitmap, face: Face, policy: FaceQualityPolicy): FaceSampleResult {
        val landmarks = landmarksOf(face)
            ?: return FaceSampleResult.Rejected("no eye landmarks", "Face the camera")

        val eyeDist = landmarks.eyeDistance
        if (eyeDist < policy.minEyeDistancePx) {
            return FaceSampleResult.Rejected("face too small (eyes ${eyeDist.roundToInt()}px)", "Move closer")
        }
        val yaw = face.headEulerAngleY
        val pitch = face.headEulerAngleX
        if (abs(yaw) > policy.maxYawDegrees) {
            return FaceSampleResult.Rejected("head turned (yaw ${yaw.roundToInt()})", "Look at the camera")
        }
        if (abs(pitch) > policy.maxPitchDegrees) {
            return FaceSampleResult.Rejected("head tilted (pitch ${pitch.roundToInt()})", "Keep the head level")
        }

        val aligned = recognitionManager.alignFace(bitmap, landmarks)
            ?: return FaceSampleResult.Rejected("degenerate landmarks", "Face the camera")

        val stats = recognitionManager.measureAlignedFace(aligned)
        if (stats.brightness < policy.minBrightness) {
            return FaceSampleResult.Rejected("too dark (${stats.brightness.roundToInt()})", "Too dark, add more light")
        }
        if (stats.brightness > policy.maxBrightness) {
            return FaceSampleResult.Rejected("overexposed (${stats.brightness.roundToInt()})", "Too bright, avoid direct light")
        }
        if (stats.sharpness < policy.minSharpness) {
            return FaceSampleResult.Rejected("blurry (sharpness ${stats.sharpness.roundToInt()})", "Hold still")
        }

        val embedding = recognitionManager.extractFusedEmbedding(aligned)
            ?: return FaceSampleResult.Rejected("embedding failed", "Try again")

        return FaceSampleResult.Ok(FaceSample(embedding, aligned, yaw, pitch, eyeDist, stats))
    }

    // ---------------------------------------------------------------------------------------
    // Enrollment
    // ---------------------------------------------------------------------------------------

    /**
     * Saves a person from several samples (ideally different head angles).
     * Outlier samples are dropped, and the person is refused if they already match
     * someone who is saved.
     */
    suspend fun enrollFromSamples(name: String, samples: List<FaceSample>): Pair<Boolean, String> =
        withContext(Dispatchers.Default) {
            val trimmedName = name.trim()
            if (_profiles.value.size >= MAX_PROFILES) {
                return@withContext false to "Memory full. Maximum $MAX_PROFILES people allowed."
            }
            if (samples.isEmpty()) {
                return@withContext false to "No usable face samples were captured."
            }

            // Drop samples that disagree with the person (e.g. someone else stepped in).
            // Anchor = average of the frontal samples, so profile views are judged against
            // the frontal face rather than being pulled toward each other.
            val frontal = samples.filter { abs(it.yaw) < PROFILE_YAW_DEG }
            val anchorSource = if (frontal.isNotEmpty()) frontal else samples
            val anchor = recognitionManager.computeCentroidEmbedding(anchorSource.map { it.embedding })!!
            val consistent = samples.filter {
                val s = recognitionManager.cosineSimilarity(it.embedding, anchor)
                val minOk = if (abs(it.yaw) < PROFILE_YAW_DEG) MIN_SAMPLE_CONSISTENCY else MIN_PROFILE_CONSISTENCY
                Log.i(calibTag, "enroll '$trimmedName' sample vs anchor=${"%.3f".format(s)} need>=$minOk yaw=${it.yaw.roundToInt()} pitch=${it.pitch.roundToInt()} sharp=${it.stats.sharpness.roundToInt()}")
                s >= minOk
            }
            if (consistent.isEmpty() || consistent.none { abs(it.yaw) < PROFILE_YAW_DEG }) {
                return@withContext false to "The captured frames did not look like the same person. Please try again."
            }

            val centroid = recognitionManager.computeCentroidEmbedding(consistent.map { it.embedding })!!

            // Refuse duplicates: this face already matches someone saved.
            for (profile in _profiles.value) {
                val best = comparableEmbeddings(profile)
                    .maxOfOrNull { recognitionManager.cosineSimilarity(it, centroid) } ?: continue
                Log.i(calibTag, "enroll '$trimmedName' vs existing '${profile.name}'=${"%.3f".format(best)}")
                if (best >= matchThreshold + 0.10f && !profile.needsRescan(currentPipelineId)) {
                    return@withContext false to "This face looks like ${profile.name}, who is already saved."
                }
            }

            // Thumbnail: the most frontal sample.
            val thumbnailSource = consistent.minByOrNull { abs(it.yaw) + abs(it.pitch) }!!.aligned
            val base64Thumb = try {
                val thumb = Bitmap.createScaledBitmap(thumbnailSource, 120, 120, true)
                val out = ByteArrayOutputStream()
                thumb.compress(Bitmap.CompressFormat.JPEG, 85, out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            } catch (e: Exception) {
                null
            }

            val poseEmbeddings = consistent.map { it.embedding.toList() } + listOf(centroid.toList())
            val poseYaws = consistent.map { it.yaw } + listOf(0f)
            val profile = FaceProfile(
                name = trimmedName,
                embedding = centroid.toList(),
                photoBase64 = base64Thumb,
                multiAngleEmbeddings = poseEmbeddings,
                pipelineId = currentPipelineId,
                poseYaw = poseYaws
            )
            saveProfiles(_profiles.value + profile)
            Log.i(tag, "Enrolled '$trimmedName' with ${consistent.size}/${samples.size} samples (Total: ${_profiles.value.size}/$MAX_PROFILES)")
            true to "Successfully enrolled $trimmedName!"
        }

    /** Enrollment from a single photo (gallery or camera). */
    suspend fun enrollFaceFromBitmap(name: String, sourceBitmap: Bitmap): Pair<Boolean, String> =
        withContext(Dispatchers.Default) {
            if (_profiles.value.size >= MAX_PROFILES) {
                return@withContext false to "Memory full. Maximum $MAX_PROFILES people allowed."
            }
            val (faces, workingBitmap) = detectWithRotationFallback(sourceBitmap)
            if (faces.isEmpty()) {
                return@withContext false to "No face detected in the photo. Please use a clear front-facing portrait."
            }
            val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }!!
            when (val result = buildSample(workingBitmap, face, FaceQualityPolicy.GALLERY_PHOTO)) {
                is FaceSampleResult.Rejected -> {
                    Log.i(tag, "Photo enrollment rejected: ${result.reason}")
                    false to "Photo not usable: ${result.guidance.lowercase()}. Please use a clear, well-lit, front-facing photo."
                }
                is FaceSampleResult.Ok -> enrollFromSamples(name, listOf(result.sample))
            }
        }

    // ---------------------------------------------------------------------------------------
    // Recognition
    // ---------------------------------------------------------------------------------------

    /**
     * Detects every face in the frame and returns the confident matches.
     * Per face: one quality-checked, flip-fused embedding is compared with each person's
     * enrolled poses. A person is accepted only if their score clears [matchThreshold]
     * and beats the runner-up by [MIN_MATCH_MARGIN]. Each person is assigned to at most one face.
     */
    suspend fun recognizeAllFacesInBitmap(bitmap: Bitmap): List<FaceMatchResult> = withContext(Dispatchers.Default) {
        val saved = _profiles.value
        if (saved.isEmpty() || !recognitionManager.isReady) return@withContext emptyList()

        val (faces, workingBitmap) = detectWithRotationFallback(bitmap)
        if (faces.isEmpty()) {
            Log.d(tag, "No faces detected in ${bitmap.width}x${bitmap.height} frame.")
            return@withContext emptyList()
        }

        val profileEmbeddings = saved.associateWith { comparablePoses(it) }.filterValues { it.isNotEmpty() }
        val threshold = matchThreshold

        data class Candidate(val faceIndex: Int, val profile: FaceProfile, val score: Float, val runnerUp: Float)
        val candidates = mutableListOf<Candidate>()

        val sortedFaces = faces.sortedByDescending { it.boundingBox.width() * it.boundingBox.height() }
        for ((index, face) in sortedFaces.withIndex()) {
            val sample = when (val r = buildSample(workingBitmap, face, FaceQualityPolicy.RECOGNITION)) {
                is FaceSampleResult.Rejected -> {
                    Log.d(calibTag, "face#$index skipped: ${r.reason}")
                    continue
                }
                is FaceSampleResult.Ok -> r.sample
            }

            val scores = profileEmbeddings.map { (profile, poses) ->
                val compatible = poses.filter { isPoseCompatible(it.second, sample.yaw) }.ifEmpty { poses }
                profile to compatible.maxOf { recognitionManager.cosineSimilarity(sample.embedding, it.first) }
            }.sortedByDescending { it.second }

            val (bestProfile, best) = scores.first()
            val runnerUp = scores.getOrNull(1)?.second ?: 0f
            val accepted = best >= threshold && best - runnerUp >= MIN_MATCH_MARGIN

            Log.i(
                calibTag,
                "face#$index best=${bestProfile.name}:${"%.3f".format(best)} runnerUp=${"%.3f".format(runnerUp)} " +
                    "thr=${"%.3f".format(threshold)} eyes=${sample.eyeDistancePx.roundToInt()}px " +
                    "sharp=${sample.stats.sharpness.roundToInt()} light=${sample.stats.brightness.roundToInt()} " +
                    "-> ${if (accepted) "MATCH" else "reject"}"
            )
            if (accepted) candidates.add(Candidate(index, bestProfile, best, runnerUp))
        }

        // Each person and each face at most once, strongest matches first.
        val usedProfiles = mutableSetOf<String>()
        val usedFaces = mutableSetOf<Int>()
        val results = mutableListOf<FaceMatchResult>()
        for (c in candidates.sortedByDescending { it.score }) {
            if (c.profile.id in usedProfiles || c.faceIndex in usedFaces) continue
            usedProfiles.add(c.profile.id)
            usedFaces.add(c.faceIndex)
            results.add(
                FaceMatchResult(c.profile, c.score, calculateConfidencePercent(c.score), isHunch = false, runnerUpScore = c.runnerUp)
            )
        }
        results
    }

    suspend fun recognizeFaceInBitmap(bitmap: Bitmap): FaceMatchResult? =
        recognizeAllFacesInBitmap(bitmap).maxByOrNull { it.score }

    private fun rotateBitmap(source: Bitmap, angle: Float): Bitmap {
        val matrix = Matrix().apply { postRotate(angle, source.width / 2f, source.height / 2f) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }
}
