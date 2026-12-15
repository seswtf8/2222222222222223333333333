package com.codm.assist.track

import android.graphics.RectF
import com.codm.assist.detect.Detection
import com.codm.assist.detect.Detector
import com.codm.assist.detect.SkeletonInfo

data class Track(
    val id: Int,
    val box: RectF,
    val cx: Float,
    val cy: Float,
    val vx: Float,
    val vy: Float,
    val lastSeenNs: Long,
    val confidence: Float,
    val hitCount: Int = 1,
    val confirmed: Boolean = true,
    val skeleton: SkeletonInfo? = null
) {
    fun predictedX(leadSeconds: Float = Tracker.DEFAULT_LEAD_SEC): Float = cx + vx * leadSeconds
    fun predictedY(leadSeconds: Float = Tracker.DEFAULT_LEAD_SEC): Float = cy + vy * leadSeconds
}

/**
 * Multi-target IoU tracker with EMA velocity smoothing, lead prediction, and confirmation count.
 * - Association threshold: IoU > 0.3
 * - Velocity EMA alpha: 0.6
 * - Lead time: 0.05s
 * - Unmatched track expiration: 0.4s
 * - Tracks from motion/silhouette cues require >= 2 matched hits to filter 1-frame glitches.
 */
class Tracker(
    private val iouThreshold: Float = DEFAULT_IOU_THRESHOLD,
    private val emaAlpha: Float = DEFAULT_EMA_ALPHA,
    private val maxUnmatchedNs: Long = DEFAULT_MAX_UNMATCHED_NS
) {
    private val tracks = ArrayList<Track>()
    private var nextId = 1

    fun update(detections: List<Detection>, nowNs: Long): List<Track> {
        val matchedTrackIndices = BooleanArray(tracks.size)
        val matchedDetIndices = BooleanArray(detections.size)
        val updatedTracks = ArrayList<Track>(tracks.size + detections.size)

        while (true) {
            var bestIoU = iouThreshold
            var bestTrackIdx = -1
            var bestDetIdx = -1

            for (tIdx in tracks.indices) {
                if (matchedTrackIndices[tIdx]) continue
                for (dIdx in detections.indices) {
                    if (matchedDetIndices[dIdx]) continue
                    val iou = Detector.computeIoU(tracks[tIdx].box, detections[dIdx].box)
                    if (iou > bestIoU) {
                        val oldArea = (tracks[tIdx].box.width() * tracks[tIdx].box.height()).coerceAtLeast(1f)
                        val newArea = (detections[dIdx].box.width() * detections[dIdx].box.height()).coerceAtLeast(1f)
                        val areaRatio = newArea / oldArea
                        if (areaRatio in 0.33f..3.0f) {
                            bestIoU = iou
                            bestTrackIdx = tIdx
                            bestDetIdx = dIdx
                        }
                    }
                }
            }

            if (bestTrackIdx == -1 || bestDetIdx == -1) break

            matchedTrackIndices[bestTrackIdx] = true
            matchedDetIndices[bestDetIdx] = true

            val old = tracks[bestTrackIdx]
            val det = detections[bestDetIdx]
            val newCx = det.centerX
            val newCy = det.centerY
            val dtSec = ((nowNs - old.lastSeenNs).coerceAtLeast(1_000_000L)) / 1_000_000_000f
            val instVx = (newCx - old.cx) / dtSec
            val instVy = (newCy - old.cy) / dtSec

            val smoothVx = emaAlpha * instVx + (1f - emaAlpha) * old.vx
            val smoothVy = emaAlpha * instVy + (1f - emaAlpha) * old.vy
            val newHits = old.hitCount + 1

            updatedTracks.add(
                Track(
                    id = old.id,
                    box = RectF(det.box),
                    cx = newCx,
                    cy = newCy,
                    vx = smoothVx,
                    vy = smoothVy,
                    lastSeenNs = nowNs,
                    confidence = det.confidence,
                    hitCount = newHits,
                    confirmed = det.highConfidenceCue || old.confirmed || newHits >= MIN_MOTION_CONFIRM_HITS,
                    skeleton = det.skeleton ?: old.skeleton
                )
            )
        }

        for (tIdx in tracks.indices) {
            if (matchedTrackIndices[tIdx]) continue
            val t = tracks[tIdx]
            val maxGap = if (t.confirmed) maxUnmatchedNs else MAX_UNCONFIRMED_GAP_NS
            if (nowNs - t.lastSeenNs <= maxGap) {
                updatedTracks.add(t)
            }
        }

        for (dIdx in detections.indices) {
            if (matchedDetIndices[dIdx]) continue
            val det = detections[dIdx]
            updatedTracks.add(
                Track(
                    id = nextId++,
                    box = RectF(det.box),
                    cx = det.centerX,
                    cy = det.centerY,
                    vx = 0f,
                    vy = 0f,
                    lastSeenNs = nowNs,
                    confidence = det.confidence,
                    hitCount = 1,
                    confirmed = det.highConfidenceCue,
                    skeleton = det.skeleton
                )
            )
        }

        tracks.clear()
        tracks.addAll(updatedTracks)
        return tracks.toList()
    }

    fun reset() {
        tracks.clear()
    }

    companion object {
        const val DEFAULT_IOU_THRESHOLD = 0.3f
        const val DEFAULT_EMA_ALPHA = 0.6f
        const val DEFAULT_LEAD_SEC = 0.05f
        const val DEFAULT_MAX_UNMATCHED_NS = 400_000_000L // 0.4s for confirmed tracks
        const val MAX_UNCONFIRMED_GAP_NS = 50_000_000L // Unconfirmed glitches drop immediately after 1 missed frame
        const val MIN_MOTION_CONFIRM_HITS = 3
    }
}
