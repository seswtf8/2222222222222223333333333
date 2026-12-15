package com.codm.assist

import android.graphics.Color
import android.graphics.RectF
import com.codm.assist.aim.Aimer
import com.codm.assist.aim.Calibrator
import com.codm.assist.detect.ColorGate
import com.codm.assist.detect.Detection
import com.codm.assist.detect.Detector
import com.codm.assist.track.Track
import com.codm.assist.track.Tracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PipelineUnitTest {

    @Test
    fun colorGateRejectsCyanOverlayAndAcceptsRedTarget() {
        val gate = ColorGate(minRedArea = 900)
        val width = 100
        val height = 100
        val cyanPixels = IntArray(width * height) { Color.parseColor("#00E5FF") }
        val cyanRes = gate.evaluatePixels(cyanPixels, width, height)
        assertFalse(cyanRes.passed)
        assertEquals(0, cyanRes.redArea)

        val redPixels = IntArray(width * height) { Color.BLACK }
        for (y in 10 until 50) {
            for (x in 10 until 50) {
                redPixels[y * width + x] = Color.rgb(220, 20, 20)
            }
        }
        val redRes = gate.evaluatePixels(redPixels, width, height)
        assertTrue(redRes.passed)
        assertEquals(1600, redRes.redArea)
    }

    @Test
    fun fallbackContoursFindsRedBoxInAreaRange() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val detector = Detector(context)
        val gate = ColorGate(minRedArea = 900)

        val w = 160
        val h = 120
        val pixels = IntArray(w * h) { Color.BLACK }
        for (y in 20 until 60) {
            for (x in 30 until 70) {
                pixels[y * w + x] = Color.rgb(230, 15, 15)
            }
        }
        val gateResult = gate.evaluatePixels(pixels, w, h)
        assertTrue(gateResult.passed)

        val boxes = detector.runFallbackContours(gateResult.mask, w, h)
        assertEquals(1, boxes.size)
        assertTrue(boxes[0].box.left in 29f..31f)
        assertTrue(boxes[0].box.top in 19f..21f)
        detector.release()
    }

    @Test
    fun trackerAssociatesByIouAndExpiresAfter400Ms() {
        val tracker = Tracker()
        val det1 = listOf(Detection(RectF(100f, 100f, 150f, 160f), 0.9f))
        val t1 = tracker.update(det1, 1_000_000_000L)
        assertEquals(1, t1.size)
        val trackId = t1[0].id

        // Move slightly after 33ms -> should keep same ID and positive vx
        val det2 = listOf(Detection(RectF(106f, 100f, 156f, 160f), 0.9f))
        val t2 = tracker.update(det2, 1_033_000_000L)
        assertEquals(1, t2.size)
        assertEquals(trackId, t2[0].id)
        assertTrue(t2[0].vx > 0f)

        // Unmatched for 450ms -> should drop track
        val t3 = tracker.update(emptyList(), 1_483_000_000L)
        assertTrue(t3.isEmpty())
    }

    @Test
    fun aimerConvergesUnder500MsWithoutOscillationAndTriggersOnTwoFrames() {
        val aimer = Aimer()
        val config = AssistConfig(
            gain = 0.2f,
            fov = 220f,
            smooth = 0.5f,
            triggerRadius = 12f,
            cooldownMs = 120L,
            aimEnabled = true,
            triggerEnabled = true
        )

        val cx = 960f
        val cy = 540f
        // Static target 120px away inside FOV (220px)
        var targetX = cx + 120f
        var err = 120f
        var frames = 0
        while (frames < 15) {
            val track = Track(
                id = 1,
                box = RectF(targetX - 20f, cy - 30f, targetX + 20f, cy + 30f),
                cx = targetX,
                cy = cy,
                vx = 0f,
                vy = 0f,
                lastSeenNs = frames * 33_333_333L,
                confidence = 0.9f
            )
            val out = aimer.step(listOf(track), cx, cy, config, frames * 33L)
            assertNotNull(out.stepX)
            // Simulate game camera moving proportionally to stepX (no overshoot)
            targetX -= out.stepX!!
            err = kotlin.math.abs(targetX - cx)
            assertTrue("Should never overshoot past center", targetX >= cx - 2f)
            frames++
        }
        // Within 15 frames (500ms at 30Hz), error must be well under 25px
        assertTrue("Final error $err px must be < 25px", err < 25f)

        // Test trigger: 2 consecutive frames inside triggerRadius=12px
        val nearTrack = Track(
            id = 2,
            box = RectF(cx - 10f, cy - 10f, cx + 20f, cy + 20f),
            cx = cx + 5f,
            cy = cy,
            vx = 0f,
            vy = 0f,
            lastSeenNs = 1_000_000_000L,
            confidence = 0.9f
        )
        aimer.resetSmoothAndTrigger()
        val f1 = aimer.step(listOf(nearTrack), cx, cy, config, 1000L)
        assertFalse(f1.shouldFire)
        val f2 = aimer.step(listOf(nearTrack), cx, cy, config, 1033L)
        assertTrue(f2.shouldFire)
        // Within 120ms cooldown -> must not fire
        val f3 = aimer.step(listOf(nearTrack), cx, cy, config, 1090L)
        assertFalse(f3.shouldFire)
        // After 120ms cooldown -> fires again
        val f4 = aimer.step(listOf(nearTrack), cx, cy, config, 1160L)
        assertTrue(f4.shouldFire)

        // Outside FOV -> returns null stepX/stepY
        val farTrack = nearTrack.copy(cx = cx + 300f)
        val farOut = aimer.step(listOf(farTrack), cx, cy, config, 1300L)
        assertNull(farOut.stepX)
        assertNull(farOut.stepY)
    }

    @Test
    fun calibratorComputesReasonableGain() {
        val calibrator = Calibrator()
        val gain = calibrator.computeGainFromDegrees(measuredDegrees = 45f, screenWidthPx = 2400)
        assertTrue(gain in 0.05f..0.85f)
    }

    @Test
    fun smartDetectorRejectsStaticWallsAndDoorsEvenDuringCameraPan() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val detector = Detector(context)
        val gate = ColorGate(minRedArea = 900)

        val w = 320
        val h = 200
        // Frame 1: Wall with a high-contrast dark doorway in center (x=130..180, y=40..150)
        val frame1 = IntArray(w * h) { Color.rgb(190, 190, 190) }
        for (y in 40 until 150) {
            for (x in 130 until 180) {
                frame1[y * w + x] = Color.rgb(35, 35, 35)
            }
        }
        // Frame 2: Same doorway shifted by camera pan dx=+4 (no independent enemy motion)
        val frame2 = IntArray(w * h) { Color.rgb(190, 190, 190) }
        for (y in 40 until 150) {
            for (x in 134 until 184) {
                frame2[y * w + x] = Color.rgb(35, 35, 35)
            }
        }

        val g1 = gate.evaluatePixels(frame1, w, h)
        val d1 = detector.runMultiColorOnPixels(frame1, w, h, g1)
        assertTrue("Static frame 1 doorway must be rejected", d1.isEmpty())

        val g2 = gate.evaluatePixels(frame2, w, h)
        val d2 = detector.runMultiColorOnPixels(frame2, w, h, g2)
        assertTrue("Camera-panned static doorway must be rejected", d2.isEmpty())

        detector.release()
    }

    @Test
    fun smartDetectorFindsMovingBlueTexturedEnemyAndIgnoresUnconfirmedFlickerInAimer() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val detector = Detector(context)
        val gate = ColorGate(minRedArea = 900)

        val w = 320
        val h = 200
        val frame1 = IntArray(w * h) { Color.rgb(175, 175, 175) }
        // Enemy at x=110..146 with textured gear/clothing
        for (y in 50 until 130) {
            for (x in 110 until 146) {
                val stripe = if ((x + y) % 4 < 2) 30 else 85
                frame1[y * w + x] = Color.rgb(stripe, stripe + 15, 120)
            }
        }

        // Frame 2: Enemy strafed right to x=138..174
        val frame2 = IntArray(w * h) { Color.rgb(175, 175, 175) }
        for (y in 50 until 130) {
            for (x in 138 until 174) {
                val stripe = if ((x + y) % 4 < 2) 30 else 85
                frame2[y * w + x] = Color.rgb(stripe, stripe + 15, 120)
            }
        }

        detector.runMultiColorOnPixels(frame1, w, h, gate.evaluatePixels(frame1, w, h))
        val d2 = detector.runMultiColorOnPixels(frame2, w, h, gate.evaluatePixels(frame2, w, h))
        assertTrue("Moving textured enemy should be detected", d2.isNotEmpty())

        // Verify Aimer ignores unconfirmed 1-hit and 2-hit motion tracks and locks on 3-hit confirmed track
        val tracker = Tracker()
        val aimer = Aimer()
        val cfg = AssistConfig(fov = 220f, gain = 0.2f, smooth = 0.5f)
        val t1 = tracker.update(d2, 1_000_000_000L)
        assertFalse(t1.first().confirmed)
        val aim1 = aimer.step(t1, 160f, 100f, cfg, 1000L)
        assertNull("Unconfirmed 1-frame motion track must not move aim", aim1.stepX)

        val t2 = tracker.update(d2, 1_033_000_000L)
        assertFalse(t2.first().confirmed)
        val aim2 = aimer.step(t2, 160f, 100f, cfg, 1033L)
        assertNull("Unconfirmed 2-frame motion track must not move aim", aim2.stepX)

        val t3 = tracker.update(d2, 1_066_000_000L)
        assertTrue(t3.first().confirmed)
        val aim3 = aimer.step(t3, 160f, 100f, cfg, 1066L)
        assertNotNull("Confirmed 3-frame track should engage aim", aim3.stepX)

        detector.release()
    }

    @Test
    fun stationaryHumanoidBodyFrameDetectedWithSkeleton() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val detector = Detector(context)
        val gate = ColorGate(minRedArea = 900)

        val w = 320
        val h = 200
        // Light gray background
        val frame = IntArray(w * h) { Color.rgb(185, 185, 185) }
        val skinColor = Color.rgb(45, 55, 70) // Non-red tactical dark skin

        // Draw a stationary humanoid silhouette around center (x=160, y=50..146):
        // Head: y=50..69, width 14px (x=153..167)
        for (y in 50 until 70) {
            for (x in 153 until 167) frame[y * w + x] = skinColor
        }
        // Shoulders & Torso: y=70..104, width 38px (x=141..179)
        for (y in 70 until 105) {
            for (x in 141 until 179) frame[y * w + x] = skinColor
        }
        // Two legs with center gap: y=105..146 (left x=145..156, right x=164..175)
        for (y in 105 until 146) {
            for (x in 145 until 156) frame[y * w + x] = skinColor
            for (x in 164 until 175) frame[y * w + x] = skinColor
        }

        val detections = detector.runMultiColorOnPixels(
            pixels = frame,
            w = w,
            h = h,
            gateResult = gate.evaluatePixels(frame, w, h),
            fovCaptureRadius = 120f,
            bodyFrameEnabled = true
        )

        val bodyDet = detections.firstOrNull { it.label == "enemy_body" }
        assertNotNull("Stationary humanoid skin should be detected by body-frame detector", bodyDet)
        val sk = bodyDet?.skeleton
        assertNotNull("Skeleton keypoints should be computed", sk)
        assertTrue(
            "Shoulders must be wider than head",
            (sk!!.shoulderRightX - sk.shoulderLeftX) > 20f
        )

        detector.release()
    }

    @Test
    fun customHueColorDetectorTargetsChosenHueAndIgnoresCyanHud() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val detector = Detector(context)

        val w = 180
        val h = 120
        val pixels = IntArray(w * h) { Color.rgb(30, 30, 30) }

        // Draw cyan HUD border pixels (#00E5FF) that must be ignored
        val cyan = Color.parseColor("#00E5FF")
        for (x in 10 until 80) {
            pixels[15 * w + x] = cyan
            pixels[16 * w + x] = cyan
        }

        // Draw yellow enemy target marker/uniform (hue ~ 60°) near center (x=80..98, y=45..70)
        val yellowEnemy = Color.rgb(240, 235, 25)
        for (y in 45 until 70) {
            for (x in 80 until 98) {
                pixels[y * w + x] = yellowEnemy
            }
        }

        val detections = detector.runCustomHueOnPixels(
            pixels = pixels,
            w = w,
            h = h,
            targetHueDeg = 55,
            fovCaptureRadius = 90f
        )
        assertEquals(1, detections.size)
        assertEquals("enemy_custom_color", detections[0].label)
        assertTrue(detections[0].box.centerX() in 78f..100f)

        // Searching for blue (220°) must NOT match the yellow target or #00E5FF cyan HUD
        val blueMiss = detector.runCustomHueOnPixels(
            pixels = pixels,
            w = w,
            h = h,
            targetHueDeg = 220,
            fovCaptureRadius = 90f
        )
        assertTrue(blueMiss.isEmpty())

        detector.release()
    }

    @Test
    fun perGameProfilesPersistAndSwitchTuning() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = Prefs(context)

        prefs.selectOrCreateGameProfile(
            packageName = "com.activision.callofduty.shooter",
            displayName = "CODM",
            preset = GamePreset.CODM,
            onlyInTargetGame = false
        )
        prefs.setGain(0.18f)

        prefs.selectOrCreateGameProfile(
            packageName = "com.indie.myshooter",
            displayName = "My Shooter",
            preset = GamePreset.CUSTOM_SKIN_COLOR,
            onlyInTargetGame = true
        )
        prefs.setCustomHueDeg(120)
        prefs.setGain(0.35f)

        assertEquals("com.indie.myshooter", prefs.current().targetPackage)
        assertEquals(TargetColorMode.CUSTOM_COLOR, prefs.current().targetColorMode)
        assertEquals(120, prefs.current().customHueDeg)
        assertTrue(prefs.current().onlyInTargetGame)
        assertEquals(0.35f, prefs.current().gain, 0.001f)

        // Switching back to CODM restores CODM's saved gain & color mode
        assertTrue(prefs.switchToSavedProfileIfPresent("com.activision.callofduty.shooter"))
        assertEquals("com.activision.callofduty.shooter", prefs.current().targetPackage)
        assertEquals(TargetColorMode.ALL_COLORS, prefs.current().targetColorMode)
        assertFalse(prefs.current().onlyInTargetGame)
        assertEquals(0.18f, prefs.current().gain, 0.001f)

        prefs.release()
    }

    @Test
    fun codmFrontAndBackEnemiesDetectedAndWeaponIgnored() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val detector = Detector(context)
        val gate = ColorGate(minRedArea = 900)

        // 1. Test against actual user-provided CODM front & back screenshots if present in workspace
        val backFile = java.io.File("../public/assets/aistudio/e0d0a065-3019-4f06-a803-98ae0e283f18_339bcff5.jpg")
        val frontFile = java.io.File("../public/assets/aistudio/f502774c-74f5-4526-b763-08e6840f8993_a0d721b9.jpg")
        if (backFile.exists() && frontFile.exists()) {
            val backBmp = android.graphics.BitmapFactory.decodeFile(backFile.absolutePath)
            val frontBmp = android.graphics.BitmapFactory.decodeFile(frontFile.absolutePath)
            assertNotNull(backBmp)
            assertNotNull(frontBmp)

            // Wide-FOV check (covers entire battlefield including red "01" wall stripes, red ground target disc,
            // red "Roll..." tank logo, yellow cranes, and player's right-hand mythic melee weapon)
            val backDefaultDet = detector.runMultiColorFallback(
                bitmap = backBmp!!,
                gateResult = gate.evaluate(backBmp),
                fovCaptureRadius = backBmp.width * 0.45f,
                bodyFrameEnabled = false
            )
            val frontDefaultDet = detector.runMultiColorFallback(
                bitmap = frontBmp!!,
                gateResult = gate.evaluate(frontBmp),
                fovCaptureRadius = frontBmp.width * 0.45f,
                bodyFrameEnabled = false
            )
            assertTrue(
                "Default MOTION+RED must detect only real enemy and emit 0 false scenery/weapon boxes (back=$backDefaultDet, front=$frontDefaultDet)",
                backDefaultDet.size == 1 && frontDefaultDet.size == 1 &&
                    backDefaultDet[0].centerX in (backBmp.width * 0.35f)..(backBmp.width * 0.56f) &&
                    frontDefaultDet[0].centerX in (frontBmp.width * 0.35f)..(frontBmp.width * 0.56f)
            )

            // RED_ONLY (FALLBACK-RED) mode must ALSO detect the small shoulder/visor LEDs on both front & back
            // without falling for red wall stripes or ground target discs
            val backRedOnly = detector.runRedOnlyEnemyDetection(
                bitmap = backBmp,
                gateResult = gate.evaluate(backBmp),
                fovCaptureRadius = backBmp.width * 0.45f
            )
            val frontRedOnly = detector.runRedOnlyEnemyDetection(
                bitmap = frontBmp,
                gateResult = gate.evaluate(frontBmp),
                fovCaptureRadius = frontBmp.width * 0.45f
            )
            assertTrue(
                "RED_ONLY mode must lock only onto real CODM soldier markers (back=$backRedOnly, front=$frontRedOnly)",
                backRedOnly.size == 1 && frontRedOnly.size == 1 &&
                    backRedOnly[0].centerX in (backBmp.width * 0.35f)..(backBmp.width * 0.56f) &&
                    frontRedOnly[0].centerX in (frontBmp.width * 0.35f)..(frontBmp.width * 0.56f)
            )

            // Pure static map scenery without enemy (left-side tank/crane/pole crop & right-side "01" barrier crop) -> strictly 0 boxes
            val leftScenery = android.graphics.Bitmap.createBitmap(backBmp, 0, 0, backBmp.width / 3, backBmp.height)
            val rightScenery = android.graphics.Bitmap.createBitmap(frontBmp, (frontBmp.width * 2) / 3, 0, frontBmp.width / 3, frontBmp.height)
            val leftDet = detector.runMultiColorFallback(leftScenery, gate.evaluate(leftScenery), leftScenery.width * 0.45f, bodyFrameEnabled = false)
            val rightDet = detector.runRedOnlyEnemyDetection(rightScenery, gate.evaluate(rightScenery), rightScenery.width * 0.45f)
            assertTrue("Left tank/wall scenery must produce 0 boxes, got: $leftDet", leftDet.isEmpty())
            assertTrue("Right '01' red barrier + ground target must produce 0 boxes, got: $rightDet", rightDet.isEmpty())

            val backDet = detector.runMultiColorFallback(
                bitmap = backBmp,
                gateResult = gate.evaluate(backBmp),
                fovCaptureRadius = backBmp.width * 0.25f,
                bodyFrameEnabled = true
            )
            val frontDet = detector.runMultiColorFallback(
                bitmap = frontBmp,
                gateResult = gate.evaluate(frontBmp),
                fovCaptureRadius = frontBmp.width * 0.25f,
                bodyFrameEnabled = true
            )
            assertTrue(
                "Expected <= 1 clean enemy box in back view & front view, back=${backDet.map { it.label to it.box }}, front=${frontDet.map { it.label to it.box }}",
                backDet.size == 1 && frontDet.size == 1 &&
                    backDet[0].centerX in (backBmp.width * 0.35f)..(backBmp.width * 0.56f) &&
                    frontDet[0].centerX in (frontBmp.width * 0.35f)..(frontBmp.width * 0.56f)
            )
        }

        // 2. Deterministic synthetic camo + horizon + first-person weapon exclusion check
        val w = 320
        val h = 180
        val frame = IntArray(w * h)
        for (y in 0 until h) {
            val bg = if (y < 75) Color.rgb(195, 210, 225) else Color.rgb(155, 145, 130)
            for (x in 0 until w) frame[y * w + x] = bg
        }
        // Camo soldier in center (x=140..176, y=58..146)
        for (y in 58 until 74) {
            for (x in 151 until 165) frame[y * w + x] = Color.rgb(45, 48, 52)
        }
        for (y in 74 until 110) {
            for (x in 140 until 176) {
                val camo = if ((x * 3 + y * 5) % 7 == 0) Color.rgb(120, 112, 96) else Color.rgb(42, 46, 52)
                frame[y * w + x] = camo
            }
        }
        for (y in 110 until 146) {
            for (x in 143 until 154) frame[y * w + x] = Color.rgb(44, 46, 50)
            for (x in 162 until 173) frame[y * w + x] = Color.rgb(44, 46, 50)
        }
        // First-person gloved arm/weapon in bottom-right (x=215..300, y=95..178)
        for (y in 95 until 178) {
            for (x in 215 until 300) frame[y * w + x] = Color.rgb(25, 25, 30)
        }

        val dets = detector.runMultiColorOnPixels(
            pixels = frame,
            w = w,
            h = h,
            gateResult = gate.evaluatePixels(frame, w, h),
            fovCaptureRadius = 110f,
            bodyFrameEnabled = true
        )
        assertTrue("Camo soldier on horizon must be detected (got: $dets)", dets.any { it.centerX in 135f..180f })
        assertFalse("First-person bottom-right weapon must be ignored", dets.any { it.centerX > 205f })

        detector.release()
    }

    @Test
    fun legacyPrefsMigrationDisablesBodyFrame() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val sp = context.getSharedPreferences("codm_assist_prefs", android.content.Context.MODE_PRIVATE)
        sp.edit()
            .clear()
            .putBoolean("body_frame_enabled", true)
            .putString("game_profiles_json", """[{"pkg":"com.activision.callofduty.shooter","name":"CODM","bf":true}]""")
            .commit()

        val prefs = Prefs(context)
        assertFalse("Legacy bodyFrameEnabled=true must be migrated to false", prefs.current().bodyFrameEnabled)
        assertTrue(prefs.current().savedProfiles.all { !it.bodyFrameEnabled })
        prefs.release()
    }

    @Test
    fun cameraParallaxPolesRejectedAndPulseDragAlwaysReleasesPointer() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val detector = Detector(context)
        val gate = ColorGate(minRedArea = 900)

        val w = 320
        val h = 200
        // Scene with vertical poles/pillars + horizon, panned unevenly (3D parallax: near pole moves 10px, far pole moves 2px)
        val frame1 = IntArray(w * h) { Color.rgb(190, 195, 200) }
        for (y in 20 until 170) {
            for (x in 90 until 106) frame1[y * w + x] = Color.rgb(40, 40, 45)
            for (x in 210 until 228) frame1[y * w + x] = Color.rgb(35, 38, 42)
        }
        val frame2 = IntArray(w * h) { Color.rgb(190, 195, 200) }
        for (y in 20 until 170) {
            for (x in 100 until 116) frame2[y * w + x] = Color.rgb(40, 40, 45) // +10px pan
            for (x in 212 until 230) frame2[y * w + x] = Color.rgb(35, 38, 42)  // +2px far parallax
        }

        detector.runMultiColorOnPixels(frame1, w, h, gate.evaluatePixels(frame1, w, h), fovCaptureRadius = 140f)
        val d2 = detector.runMultiColorOnPixels(frame2, w, h, gate.evaluatePixels(frame2, w, h), fovCaptureRadius = 140f)
        assertTrue("3D camera parallax on poles must produce 0 detections (got: $d2)", d2.isEmpty())
        detector.release()

        // Verify pulseDrag ends cleanly with UP so real touch input is never locked
        val events = mutableListOf<String>()
        val fakeInjector = object : com.codm.assist.inject.Injector {
            override fun down(id: Int, x: Float, y: Float) { events.add("DOWN:$id") }
            override fun move(id: Int, x: Float, y: Float) { events.add("MOVE:$id") }
            override fun up(id: Int) { events.add("UP:$id") }
            override fun isReady(): Boolean = true
            override fun backendName(): String = "Test"
            override fun release() {}
        }
        fakeInjector.pulseDrag(com.codm.assist.inject.Injector.SLOT_AIM, 1000f, 500f, 18f, -6f, 12L)
        assertEquals(listOf("DOWN:0", "MOVE:0", "UP:0"), events)
    }
}
