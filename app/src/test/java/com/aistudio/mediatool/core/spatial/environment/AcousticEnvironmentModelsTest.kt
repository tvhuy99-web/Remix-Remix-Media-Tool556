package com.aistudio.mediatool.core.spatial.environment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AcousticEnvironmentModelsTest {

    @Test
    fun roomDimensionsClampAndComputeVolume() {
        val small = RoomDimensions(widthX = 0.2f, lengthY = 0.5f, heightZ = 1.0f).sanitized()
        assertEquals(RoomDimensions.MIN_SPAN_M, small.widthX, 1e-4f)
        assertEquals(RoomDimensions.MIN_SPAN_M, small.lengthY, 1e-4f)
        assertEquals(RoomDimensions.MIN_HEIGHT_M, small.heightZ, 1e-4f)

        val studio = RoomDimensions(widthX = 5.0f, lengthY = 7.0f, heightZ = 3.0f)
        assertEquals(105.0f, studio.volumeCubicMeters, 1e-3f)
    }

    @Test
    fun allMaterialPresetsHaveValidPhysicsBoundsAndPackCleanly() {
        for (preset in AcousticMaterialPreset.entries) {
            val mat = preset.toMaterial().sanitized()
            assertTrue(mat.absorptionLow in 0.005f..0.995f)
            assertTrue(mat.absorptionMid in 0.005f..0.995f)
            assertTrue(mat.absorptionHigh in 0.005f..0.995f)
            assertTrue(mat.scattering in 0.0f..1.0f)
            assertTrue(mat.transmissionLow in 0.0f..1.0f)
            assertTrue(mat.transmissionMid in 0.0f..1.0f)
            assertTrue(mat.transmissionHigh in 0.0f..1.0f)
        }

        val packed = RoomSurfaceMaterials().toPackedFloatArray()
        assertEquals(42, packed.size)
        assertEquals(AcousticMaterialPreset.WOOD.absorptionLow, packed[0], 1e-5f)
        assertEquals(AcousticMaterialPreset.PLASTER.absorptionLow, packed[7], 1e-5f)
    }

    @Test
    fun allRoomPresetsProduceValidInBoundsConfigs() {
        for (preset in AcousticRoomPreset.entries) {
            val cfg = preset.toDefaultConfig()
            val r = cfg.room.sanitized()
            assertTrue(cfg.room.volumeCubicMeters > 10f)
            assertTrue(cfg.listener.x in -r.widthX * 0.5f..r.widthX * 0.5f)
            assertTrue(cfg.listener.y in -r.lengthY * 0.5f..r.lengthY * 0.5f)
            assertTrue(cfg.listener.z in 0.2f..r.heightZ)
            assertEquals(2, cfg.sources.size)
            cfg.sources.forEach { s ->
                assertTrue(s.x in -r.widthX * 0.5f..r.widthX * 0.5f)
                assertTrue(s.y in -r.lengthY * 0.5f..r.lengthY * 0.5f)
                assertTrue(s.z in 0.15f..r.heightZ)
            }
        }
    }

    @Test
    fun listenerAndSourcesStayInsideRoomBoundaries() {
        val room = RoomDimensions(widthX = 6.0f, lengthY = 8.0f, heightZ = 3.0f)
        val outsideListener = ListenerPose(x = 50f, y = -50f, z = 10f, yawDeg = 270f, pitchDeg = 120f)
        val clamped = outsideListener.clampedTo(room)
        assertTrue(clamped.x < room.widthX * 0.5f)
        assertTrue(clamped.y > -room.lengthY * 0.5f)
        assertTrue(clamped.z < room.heightZ)
        assertEquals(-90f, clamped.yawDeg, 1e-3f)
        assertEquals(85f, clamped.pitchDeg, 1e-3f)

        val src = EnvironmentSource(index = 0, label = "L", x = -20f, y = 20f, z = 0.0f).clampedTo(room)
        assertTrue(src.x > -room.widthX * 0.5f)
        assertTrue(src.y < room.lengthY * 0.5f)
        assertTrue(src.z >= 0.15f)
    }

    @Test
    fun wallObstaclesPackAll14FloatsPerWallAndClamp() {
        val room = RoomDimensions(widthX = 6.0f, lengthY = 8.0f, heightZ = 3.2f)
        val wall = WallObstacle(
            id = "w1",
            centerX = 0.0f,
            centerY = 0.5f,
            centerZ = 1.5f,
            width = 2.5f,
            height = 2.8f,
            thickness = 0.25f,
            yawDeg = 30f,
            material = AcousticMaterialPreset.BRICK.toMaterial(),
        )
        val packed = WallObstacle.packAll(listOf(wall), room)
        assertEquals(WallObstacle.FLOATS_PER_WALL, packed.size)
        assertEquals(2.5f, packed[3], 1e-4f)
        assertEquals(AcousticMaterialPreset.BRICK.absorptionLow, packed[7], 1e-5f)
    }

    @Test
    fun telemetryComputesAverageRt60AndOcclusionFlag() {
        val clear = SourceAcousticTelemetry(
            sourceIndex = 0,
            distanceMeters = 2.5f,
            distanceAttenuation = 0.4f,
            occlusionFactor = 1.0f,
            transmissionLow = 1f, transmissionMid = 1f, transmissionHigh = 1f,
            airAbsorptionLow = 1f, airAbsorptionMid = 0.99f, airAbsorptionHigh = 0.96f,
            rt60LowSeconds = 0.9f, rt60MidSeconds = 0.6f, rt60HighSeconds = 0.3f,
        )
        assertFalse(clear.isOccluded)
        assertEquals(0.6f, clear.averageRt60Seconds, 1e-4f)

        val blocked = clear.copy(occlusionFactor = 0.15f)
        assertTrue(blocked.isOccluded)
    }

    @Test
    fun verticalWallObstacleUsesMaxRoomSpanNotJustWidthX() {
        val narrowLongRoom = RoomDimensions(widthX = 4.0f, lengthY = 12.0f, heightZ = 3.2f)
        val verticalWall = WallObstacle(
            id = "w_vert",
            centerX = 0f,
            centerY = 0f,
            centerZ = 1.6f,
            width = 9.0f,
            height = 3.2f,
            thickness = 0.15f,
            yawDeg = 90f,
        ).clampedTo(narrowLongRoom)
        assertEquals(9.0f, verticalWall.width, 1e-4f)
    }

    @Test
    fun segmentCollisionPreventsTunnelingThroughThinWallOnLargeStep() {
        val thinWall = WallObstacle(
            id = "w_thin",
            label = "Vách bê tông",
            centerX = 0f,
            centerY = 0.5f,
            centerZ = 1.5f,
            width = 4.0f,
            height = 3.0f,
            thickness = 0.2f,
            yawDeg = 0f,
        )
        // 1.0m step from Y=0.0 to Y=1.0 completely jumps over Y=0.5 wall, must still collide
        val hit = findCollidingWallObstacleSegment(
            walls = listOf(thinWall),
            fromX = 0f, fromY = 0.0f, fromZ = 1.6f,
            toX = 0f, toY = 1.0f, toZ = 1.6f,
        )
        assertNotNull(hit)
        assertEquals("w_thin", hit!!.wall.id)
        // Expanded half-thickness is 0.1 + 0.22 = 0.32 -> impact at Y = 0.5 - 0.32 = 0.18
        assertEquals(0.18f, hit.impactY, 1e-3f)

        // Rotated 90-degree vertical wall at X=0.5: 1.0m step from X=0 to X=1 must collide
        val vertWall = thinWall.copy(id = "w_vert", centerX = 0.5f, centerY = 0f, yawDeg = 90f)
        val hitVert = findCollidingWallObstacleSegment(
            walls = listOf(vertWall),
            fromX = 0.0f, fromY = 0f, fromZ = 1.6f,
            toX = 1.0f, toY = 0f, toZ = 1.6f,
        )
        assertNotNull(hitVert)
        assertEquals(0.18f, hitVert!!.impactX, 1e-3f)

        // Stepping out when already starting inside a wall is allowed so user cannot get stuck
        val escape = findCollidingWallObstacleSegment(
            walls = listOf(thinWall),
            fromX = 0f, fromY = 0.5f, fromZ = 1.6f,
            toX = 0f, toY = 1.5f, toZ = 1.6f,
        )
        assertNull(escape)
    }

    @Test
    fun safeListenerSpawnAvoidsCenterWallObstacles() {
        val room = RoomDimensions(widthX = 6.0f, lengthY = 8.0f, heightZ = 3.2f)
        val openSpawn = findSafeListenerSpawnPose(room, emptyList())
        assertEquals(0f, openSpawn.x, 1e-4f)
        assertEquals(0f, openSpawn.y, 1e-4f)

        val centerWall = WallObstacle(
            id = "w_center",
            centerX = 0f,
            centerY = 0f,
            centerZ = 1.6f,
            width = 4.5f,
            height = 3.2f,
            thickness = 0.2f,
            yawDeg = 0f,
        )
        val shifted = findSafeListenerSpawnPose(room, listOf(centerWall))
        assertNull(
            findCollidingWallObstacleSegment(
                walls = listOf(centerWall),
                fromX = shifted.x, fromY = shifted.y, fromZ = shifted.z,
                toX = shifted.x, toY = shifted.y, toZ = shifted.z,
            ),
        )
        assertTrue(shifted.x in -room.widthX * 0.5f..room.widthX * 0.5f)
        assertTrue(shifted.y in -room.lengthY * 0.5f..room.lengthY * 0.5f)
    }

    @Test
    fun safeStandPoseNearSourceAvoidsZeroDistanceOverlapAndFacesSpeaker() {
        val room = RoomDimensions(widthX = 6.0f, lengthY = 8.0f, heightZ = 3.2f)
        val fromPose = ListenerPose(x = 0f, y = -2.0f, z = 1.65f, yawDeg = 0f)
        val stand = findSafeStandPoseNearSource(
            room = room,
            walls = emptyList(),
            sourceX = 0f,
            sourceY = 1.5f,
            sourceZ = 1.4f,
            fromPose = fromPose,
            standDistanceM = 0.55f,
        )
        // Should stand 0.55m south of speaker (Y = 0.95m), facing North (yaw = 0 deg)
        assertEquals(0f, stand.x, 1e-3f)
        assertEquals(0.95f, stand.y, 1e-3f)
        assertEquals(0f, stand.yawDeg, 1e-2f)

        // When a wall blocks the south side of the speaker, stand pose must pick a clear side
        val blockingWall = WallObstacle(
            id = "w_south",
            centerX = 0f,
            centerY = 1.0f,
            centerZ = 1.5f,
            width = 3.0f,
            height = 3.0f,
            thickness = 0.2f,
            yawDeg = 0f,
        )
        val clearStand = findSafeStandPoseNearSource(
            room = room,
            walls = listOf(blockingWall),
            sourceX = 0f,
            sourceY = 1.5f,
            sourceZ = 1.4f,
            fromPose = fromPose,
            standDistanceM = 0.55f,
        )
        assertNull(
            findCollidingWallObstacleSegment(
                walls = listOf(blockingWall),
                fromX = clearStand.x, fromY = clearStand.y, fromZ = clearStand.z,
                toX = clearStand.x, toY = clearStand.y, toZ = clearStand.z,
            ),
        )
        val distToSpeaker = kotlin.math.hypot((clearStand.x - 0f).toDouble(), (clearStand.y - 1.5f).toDouble())
        assertTrue(distToSpeaker >= 0.50)
    }
}
