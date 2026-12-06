package com.aistudio.mediatool.core.spatial.environment

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Architectural room dimensions in meters:
 * - [widthX]: left (-X) to right (+X)
 * - [lengthY]: back (-Y) to front (+Y)
 * - [heightZ]: floor (0) to ceiling (+Z)
 */
data class RoomDimensions(
    val widthX: Float = 6.0f,
    val lengthY: Float = 8.0f,
    val heightZ: Float = 3.2f,
) {
    val volumeCubicMeters: Float
        get() = sanitized().let { it.widthX * it.lengthY * it.heightZ }

    fun sanitized(): RoomDimensions = RoomDimensions(
        widthX = widthX.coerceIn(MIN_SPAN_M, MAX_SPAN_M),
        lengthY = lengthY.coerceIn(MIN_SPAN_M, MAX_SPAN_M),
        heightZ = heightZ.coerceIn(MIN_HEIGHT_M, MAX_HEIGHT_M),
    )

    companion object {
        const val MIN_SPAN_M = 1.5f
        const val MAX_SPAN_M = 80.0f
        const val MIN_HEIGHT_M = 2.0f
        const val MAX_HEIGHT_M = 30.0f
    }
}

/**
 * Independent acoustic materials for the 6 enclosing room boundaries.
 */
data class RoomSurfaceMaterials(
    val floor: AcousticMaterial = AcousticMaterialPreset.WOOD.toMaterial(),
    val ceiling: AcousticMaterial = AcousticMaterialPreset.PLASTER.toMaterial(),
    val frontWall: AcousticMaterial = AcousticMaterialPreset.PLASTER.toMaterial(),
    val backWall: AcousticMaterial = AcousticMaterialPreset.PLASTER.toMaterial(),
    val leftWall: AcousticMaterial = AcousticMaterialPreset.PLASTER.toMaterial(),
    val rightWall: AcousticMaterial = AcousticMaterialPreset.PLASTER.toMaterial(),
) {
    fun toPackedFloatArray(): FloatArray {
        val out = FloatArray(42)
        floor.packInto(out, 0)
        ceiling.packInto(out, 7)
        frontWall.packInto(out, 14)
        backWall.packInto(out, 21)
        leftWall.packInto(out, 28)
        rightWall.packInto(out, 35)
        return out
    }
}

/**
 * Calibrated real-world room templates with physical (X, Y, Z) dimensions and surface materials.
 */
enum class AcousticRoomPreset(
    val displayNameVi: String,
    val dimensions: RoomDimensions,
    val surfaces: RoomSurfaceMaterials,
) {
    MASTERING_STUDIO(
        displayNameVi = "Phòng thu Mastering (4.5 × 5.5 × 2.8 m)",
        dimensions = RoomDimensions(widthX = 4.5f, lengthY = 5.5f, heightZ = 2.8f),
        surfaces = RoomSurfaceMaterials(
            floor = AcousticMaterialPreset.WOOD.toMaterial(),
            ceiling = AcousticMaterialPreset.ACOUSTIC_FOAM.toMaterial(),
            frontWall = AcousticMaterialPreset.ACOUSTIC_FOAM.toMaterial(),
            backWall = AcousticMaterialPreset.HEAVY_CURTAIN.toMaterial(),
            leftWall = AcousticMaterialPreset.ACOUSTIC_FOAM.toMaterial(),
            rightWall = AcousticMaterialPreset.ACOUSTIC_FOAM.toMaterial(),
        ),
    ),
    LIVING_ROOM(
        displayNameVi = "Phòng khách gia đình (5.0 × 6.5 × 3.0 m)",
        dimensions = RoomDimensions(widthX = 5.0f, lengthY = 6.5f, heightZ = 3.0f),
        surfaces = RoomSurfaceMaterials(
            floor = AcousticMaterialPreset.CARPET.toMaterial(),
            ceiling = AcousticMaterialPreset.PLASTER.toMaterial(),
            frontWall = AcousticMaterialPreset.PLASTER.toMaterial(),
            backWall = AcousticMaterialPreset.HEAVY_CURTAIN.toMaterial(),
            leftWall = AcousticMaterialPreset.GLASS.toMaterial(),
            rightWall = AcousticMaterialPreset.PLASTER.toMaterial(),
        ),
    ),
    RECITAL_HALL(
        displayNameVi = "Phòng hòa nhạc vừa (10 × 14 × 6 m)",
        dimensions = RoomDimensions(widthX = 10.0f, lengthY = 14.0f, heightZ = 6.0f),
        surfaces = RoomSurfaceMaterials(
            floor = AcousticMaterialPreset.WOOD.toMaterial(),
            ceiling = AcousticMaterialPreset.WOOD.toMaterial(),
            frontWall = AcousticMaterialPreset.WOOD.toMaterial(),
            backWall = AcousticMaterialPreset.HEAVY_CURTAIN.toMaterial(),
            leftWall = AcousticMaterialPreset.PLASTER.toMaterial(),
            rightWall = AcousticMaterialPreset.PLASTER.toMaterial(),
        ),
    ),
    CONCERT_HALL(
        displayNameVi = "Nhà hát lớn (18 × 26 × 12 m)",
        dimensions = RoomDimensions(widthX = 18.0f, lengthY = 26.0f, heightZ = 12.0f),
        surfaces = RoomSurfaceMaterials(
            floor = AcousticMaterialPreset.WOOD.toMaterial(),
            ceiling = AcousticMaterialPreset.PLASTER.toMaterial(),
            frontWall = AcousticMaterialPreset.WOOD.toMaterial(),
            backWall = AcousticMaterialPreset.CARPET.toMaterial(),
            leftWall = AcousticMaterialPreset.PLASTER.toMaterial(),
            rightWall = AcousticMaterialPreset.PLASTER.toMaterial(),
        ),
    ),
    CONCRETE_GARAGE(
        displayNameVi = "Phòng bê tông dội mạnh (7 × 9 × 3.2 m)",
        dimensions = RoomDimensions(widthX = 7.0f, lengthY = 9.0f, heightZ = 3.2f),
        surfaces = RoomSurfaceMaterials(
            floor = AcousticMaterialPreset.CONCRETE.toMaterial(),
            ceiling = AcousticMaterialPreset.CONCRETE.toMaterial(),
            frontWall = AcousticMaterialPreset.CONCRETE.toMaterial(),
            backWall = AcousticMaterialPreset.CONCRETE.toMaterial(),
            leftWall = AcousticMaterialPreset.BRICK.toMaterial(),
            rightWall = AcousticMaterialPreset.BRICK.toMaterial(),
        ),
    ),
    OUTDOOR_OPEN(
        displayNameVi = "Ngoài trời mở (30 × 30 × 15 m)",
        dimensions = RoomDimensions(widthX = 30.0f, lengthY = 30.0f, heightZ = 15.0f),
        surfaces = RoomSurfaceMaterials(
            floor = AcousticMaterialPreset.GENERIC.toMaterial(),
            ceiling = AcousticMaterialPreset.OPEN_AIR.toMaterial(),
            frontWall = AcousticMaterialPreset.OPEN_AIR.toMaterial(),
            backWall = AcousticMaterialPreset.OPEN_AIR.toMaterial(),
            leftWall = AcousticMaterialPreset.OPEN_AIR.toMaterial(),
            rightWall = AcousticMaterialPreset.OPEN_AIR.toMaterial(),
        ),
    );

    fun toDefaultConfig(): AcousticEnvironmentConfig = AcousticEnvironmentConfig(
        room = dimensions,
        surfaces = surfaces,
        listener = ListenerPose(x = 0.0f, y = -dimensions.lengthY * 0.15f, z = 1.65f).clampedTo(dimensions),
        sources = AcousticEnvironmentConfig.defaultStereoSources(dimensions),
    )
}

/**
 * A 3D interior wall, acoustic panel, or divider placed inside the room.
 * Steam Audio ray traces volumetric occlusion, 3-band transmission, and reflections against it.
 */
data class WallObstacle(
    val id: String,
    val label: String = "Vách ngăn",
    val centerX: Float = 0.0f,
    val centerY: Float = 0.0f,
    val centerZ: Float = 1.5f,
    val width: Float = 2.0f,
    val height: Float = 3.0f,
    val thickness: Float = 0.2f,
    val yawDeg: Float = 0.0f,
    val material: AcousticMaterial = AcousticMaterialPreset.CONCRETE.toMaterial(),
) {
    fun clampedTo(room: RoomDimensions): WallObstacle {
        val r = room.sanitized()
        val w = width.coerceIn(0.2f, maxOf(r.widthX, r.lengthY))
        val h = height.coerceIn(0.2f, r.heightZ)
        val t = thickness.coerceIn(0.05f, 2.0f)
        return copy(
            centerX = centerX.coerceIn(-r.widthX * 0.49f, r.widthX * 0.49f),
            centerY = centerY.coerceIn(-r.lengthY * 0.49f, r.lengthY * 0.49f),
            centerZ = centerZ.coerceIn(h * 0.5f, r.heightZ - h * 0.5f),
            width = w,
            height = h,
            thickness = t,
            yawDeg = ((yawDeg % 360f) + 540f) % 360f - 180f,
            material = material.sanitized(),
        )
    }

    companion object {
        const val FLOATS_PER_WALL = 14

        fun packAll(walls: List<WallObstacle>, room: RoomDimensions): FloatArray {
            if (walls.isEmpty()) return FloatArray(0)
            val limited = walls.take(32)
            val out = FloatArray(limited.size * FLOATS_PER_WALL)
            limited.forEachIndexed { idx, raw ->
                val w = raw.clampedTo(room)
                val b = idx * FLOATS_PER_WALL
                out[b + 0] = w.centerX
                out[b + 1] = w.centerY
                out[b + 2] = w.centerZ
                out[b + 3] = w.width
                out[b + 4] = w.height
                out[b + 5] = w.thickness
                out[b + 6] = w.yawDeg
                w.material.packInto(out, b + 7)
            }
            return out
        }
    }
}

/**
 * 6DoF listener position and head orientation inside the room (architectural coordinates).
 */
data class ListenerPose(
    val x: Float = 0.0f,
    val y: Float = -1.2f,
    val z: Float = 1.65f,
    val yawDeg: Float = 0.0f,
    val pitchDeg: Float = 0.0f,
    val rollDeg: Float = 0.0f,
) {
    fun clampedTo(room: RoomDimensions): ListenerPose {
        val r = room.sanitized()
        return ListenerPose(
            x = x.coerceIn(-r.widthX * 0.48f, r.widthX * 0.48f),
            y = y.coerceIn(-r.lengthY * 0.48f, r.lengthY * 0.48f),
            z = z.coerceIn(0.25f, r.heightZ - 0.15f),
            yawDeg = ((yawDeg % 360f) + 540f) % 360f - 180f,
            pitchDeg = pitchDeg.coerceIn(-85f, 85f),
            rollDeg = rollDeg.coerceIn(-60f, 60f),
        )
    }
}

/**
 * A 3D sound source (speaker or instrument) placed at an architectural coordinate inside the room.
 */
data class EnvironmentSource(
    val index: Int,
    val label: String,
    val x: Float,
    val y: Float,
    val z: Float = 1.4f,
    val radiusM: Float = 0.25f,
    val gain: Float = 1.0f,
    val directivityWeight: Float = 0.0f,
    val directivityPower: Float = 1.0f,
    val yawDeg: Float = 180.0f,
    val pitchDeg: Float = 0.0f,
    val active: Boolean = true,
) {
    fun clampedTo(room: RoomDimensions): EnvironmentSource {
        val r = room.sanitized()
        return copy(
            x = x.coerceIn(-r.widthX * 0.48f, r.widthX * 0.48f),
            y = y.coerceIn(-r.lengthY * 0.48f, r.lengthY * 0.48f),
            z = z.coerceIn(0.15f, r.heightZ - 0.15f),
            radiusM = radiusM.coerceIn(0.05f, 2.0f),
            gain = gain.coerceIn(0.0f, 2.0f),
            directivityWeight = directivityWeight.coerceIn(0.0f, 1.0f),
            directivityPower = directivityPower.coerceIn(0.5f, 8.0f),
        )
    }
}

enum class EnvironmentQualityTier(
    val numRays: Int,
    val numBounces: Int,
    val durationSec: Float,
    val ambisonicsOrder: Int,
    val occlusionSamples: Int,
    val numTransmissionRays: Int,
    val hybridTransitionSec: Float,
    val hybridOverlap: Float,
    val fullConvolution: Boolean = false,
) {
    MOBILE_BALANCED(
        numRays = 1024,
        numBounces = 5,
        durationSec = 1.5f,
        ambisonicsOrder = 1,
        occlusionSamples = 16,
        numTransmissionRays = 2,
        hybridTransitionSec = 0.5f,
        hybridOverlap = 0.25f,
    ),
    HIGH_FIDELITY(
        numRays = 2048,
        numBounces = 8,
        durationSec = 2.0f,
        ambisonicsOrder = 2,
        occlusionSamples = 32,
        numTransmissionRays = 3,
        hybridTransitionSec = 0.8f,
        hybridOverlap = 0.25f,
    ),
    // Retain the enum key for compatibility; Ultra now works live as well.
    ULTRA_OFFLINE(
        numRays = 4096,
        numBounces = 12,
        durationSec = 2.5f,
        ambisonicsOrder = 3,
        occlusionSamples = 64,
        numTransmissionRays = 4,
        hybridTransitionSec = 1.2f,
        hybridOverlap = 0.25f,
        fullConvolution = true,
    );

    val ambisonicsChannels: Int get() = (ambisonicsOrder + 1) * (ambisonicsOrder + 1)

    /** Balanced/High share the existing capacity; only Ultra allocates order 3. */
    val reflectionCapacityOrder: Int get() = maxOf(2, ambisonicsOrder)
    val reflectionCapacityChannels: Int get() = (reflectionCapacityOrder + 1) * (reflectionCapacityOrder + 1)

    companion object {
        // Steam Audio 4.8.1's binaural HRTF decoder supports at most third order.
        const val MAX_AMBISONICS_ORDER = 3
    }
}

data class EnvironmentSimulationOptions(
    val qualityTier: EnvironmentQualityTier = EnvironmentQualityTier.MOBILE_BALANCED,
    val directMix: Float = 1.0f,
    val reflectionsMix: Float = 1.0f,
    val enableOcclusion: Boolean = true,
    val enableTransmission: Boolean = true,
    val enableAirAbsorption: Boolean = true,
    val enableReflections: Boolean = true,
    // Physical time-of-flight is always active; optional pitch change on motion.
    val enableDoppler: Boolean = false,
    // Ultra always uses a room-derived IR; other tiers can opt in.
    val longRoomIr: Boolean = false,
)

/**
 * Full configuration snapshot of an acoustic room environment.
 */
data class AcousticEnvironmentConfig(
    val room: RoomDimensions = RoomDimensions(),
    val surfaces: RoomSurfaceMaterials = RoomSurfaceMaterials(),
    val walls: List<WallObstacle> = emptyList(),
    val listener: ListenerPose = ListenerPose(),
    val sources: List<EnvironmentSource> = defaultStereoSources(room),
    val options: EnvironmentSimulationOptions = EnvironmentSimulationOptions(),
    val sofaHrtfPath: String? = null,
) {
    companion object {
        fun defaultStereoSources(room: RoomDimensions = RoomDimensions()): List<EnvironmentSource> {
            val r = room.sanitized()
            val halfSpan = (r.widthX * 0.22f).coerceIn(0.6f, 3.0f)
            val frontY = (r.lengthY * 0.25f).coerceIn(0.6f, r.lengthY * 0.42f)
            val z = 1.4f.coerceIn(0.3f, r.heightZ - 0.3f)
            return listOf(
                EnvironmentSource(index = 0, label = "Loa trái (L)", x = -halfSpan, y = frontY, z = z),
                EnvironmentSource(index = 1, label = "Loa phải (R)", x = halfSpan, y = frontY, z = z),
            )
        }
    }
}

/**
 * Physics telemetry computed by Steam Audio's ray tracer at the listener's current position.
 */
data class SourceAcousticTelemetry(
    val sourceIndex: Int,
    val distanceMeters: Float,
    val distanceAttenuation: Float,
    val occlusionFactor: Float,
    val transmissionLow: Float,
    val transmissionMid: Float,
    val transmissionHigh: Float,
    val airAbsorptionLow: Float,
    val airAbsorptionMid: Float,
    val airAbsorptionHigh: Float,
    val rt60LowSeconds: Float,
    val rt60MidSeconds: Float,
    val rt60HighSeconds: Float,
) {
    val averageRt60Seconds: Float
        get() = (rt60LowSeconds + rt60MidSeconds + rt60HighSeconds) / 3.0f

    val isOccluded: Boolean
        get() = occlusionFactor < 0.99f
}

/**
 * Result of a 3D movement segment colliding with an interior [WallObstacle].
 */
data class WallCollisionHit(
    val wall: WallObstacle,
    val impactX: Float,
    val impactY: Float,
    val impactZ: Float,
)

/**
 * Checks whether the 3D movement segment from `(fromX, fromY, fromZ)` to `(toX, toY, toZ)`
 * intersects any interior [WallObstacle] expanded by [listenerRadiusM] horizontally and 0.10m vertically.
 *
 * Uses the Slab Method in each wall's local rotated frame so large steps (e.g. 1.0 m) cannot tunnel
 * through thin walls (e.g. 0.2 m). If the listener starts already inside a wall and steps out into
 * free space, movement is allowed so they never get permanently stuck.
 */
fun findCollidingWallObstacleSegment(
    walls: List<WallObstacle>,
    fromX: Float,
    fromY: Float,
    fromZ: Float,
    toX: Float,
    toY: Float,
    toZ: Float,
    listenerRadiusM: Float = 0.22f,
): WallCollisionHit? {
    var bestHit: WallCollisionHit? = null
    var bestT = Float.POSITIVE_INFINITY

    for (wall in walls) {
        val rad = Math.toRadians(wall.yawDeg.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()

        val dx0 = fromX - wall.centerX
        val dy0 = fromY - wall.centerY
        val p0x = dx0 * c + dy0 * s
        val p0y = -dx0 * s + dy0 * c
        val p0z = fromZ - wall.centerZ

        val dx1 = toX - wall.centerX
        val dy1 = toY - wall.centerY
        val p1x = dx1 * c + dy1 * s
        val p1y = -dx1 * s + dy1 * c
        val p1z = toZ - wall.centerZ

        val halfW = wall.width * 0.5f + listenerRadiusM
        val halfT = wall.thickness * 0.5f + listenerRadiusM
        val halfH = wall.height * 0.5f + 0.10f

        val startInside = abs(p0x) <= halfW && abs(p0y) <= halfT && abs(p0z) <= halfH
        val endInside = abs(p1x) <= halfW && abs(p1y) <= halfT && abs(p1z) <= halfH
        if (startInside && !endInside) {
            continue
        }

        var tMin = 0f
        var tMax = 1f
        var hit = true

        val p0Arr = floatArrayOf(p0x, p0y, p0z)
        val p1Arr = floatArrayOf(p1x, p1y, p1z)
        val extArr = floatArrayOf(halfW, halfT, halfH)
        for (axis in 0 until 3) {
            val d = p1Arr[axis] - p0Arr[axis]
            val ext = extArr[axis]
            if (abs(d) < 1e-6f) {
                if (p0Arr[axis] < -ext || p0Arr[axis] > ext) {
                    hit = false
                    break
                }
            } else {
                val invD = 1f / d
                var t1 = (-ext - p0Arr[axis]) * invD
                var t2 = (ext - p0Arr[axis]) * invD
                if (t1 > t2) {
                    val tmp = t1
                    t1 = t2
                    t2 = tmp
                }
                if (t1 > tMin) tMin = t1
                if (t2 < tMax) tMax = t2
                if (tMin > tMax) {
                    hit = false
                    break
                }
            }
        }

        if (hit && tMin < bestT) {
            bestT = tMin
            bestHit = WallCollisionHit(
                wall = wall,
                impactX = fromX + (toX - fromX) * tMin,
                impactY = fromY + (toY - fromY) * tMin,
                impactZ = fromZ + (toZ - fromZ) * tMin,
            )
        }
    }
    return bestHit
}

fun findSafeListenerSpawnPose(
    room: RoomDimensions,
    walls: List<WallObstacle>,
    preferredZ: Float = 1.65f,
    listenerRadiusM: Float = 0.22f,
): ListenerPose {
    val r = room.sanitized()
    val z = preferredZ.coerceIn(0.4f, (r.heightZ - 0.25f).coerceAtLeast(0.4f))
    if (walls.isEmpty()) {
        return ListenerPose(x = 0f, y = 0f, z = z, yawDeg = 0f).clampedTo(r)
    }

    fun isFree(x: Float, y: Float): Boolean =
        findCollidingWallObstacleSegment(
            walls = walls,
            fromX = x,
            fromY = y,
            fromZ = z,
            toX = x,
            toY = y,
            toZ = z,
            listenerRadiusM = listenerRadiusM,
        ) == null

    val candidates = listOf(
        0f to 0f,
        0f to (-r.lengthY * 0.15f),
        0f to (-r.lengthY * 0.28f),
        0f to (r.lengthY * 0.15f),
        (-r.widthX * 0.22f) to (-r.lengthY * 0.15f),
        (r.widthX * 0.22f) to (-r.lengthY * 0.15f),
        (-r.widthX * 0.22f) to (r.lengthY * 0.15f),
        (r.widthX * 0.22f) to (r.lengthY * 0.15f),
    )
    for ((cx, cy) in candidates) {
        val clamped = ListenerPose(x = cx, y = cy, z = z, yawDeg = 0f).clampedTo(r)
        if (isFree(clamped.x, clamped.y)) return clamped
    }

    var bestPose: ListenerPose? = null
    var bestDistSq = Float.POSITIVE_INFINITY
    val steps = 8
    val maxX = r.widthX * 0.42f
    val maxY = r.lengthY * 0.42f
    for (ix in -steps..steps) {
        val gx = (ix.toFloat() / steps.toFloat()) * maxX
        for (iy in -steps..steps) {
            val gy = (iy.toFloat() / steps.toFloat()) * maxY
            if (isFree(gx, gy)) {
                val dSq = gx * gx + gy * gy
                if (dSq < bestDistSq) {
                    bestDistSq = dSq
                    bestPose = ListenerPose(x = gx, y = gy, z = z, yawDeg = 0f).clampedTo(r)
                }
            }
        }
    }
    return bestPose ?: ListenerPose(x = 0f, y = 0f, z = z, yawDeg = 0f).clampedTo(r)
}

/**
 * Computes a comfortable listening pose at [standDistanceM] from a sound source at
 * `(sourceX, sourceY, sourceZ)`, facing directly toward the source so teleporting to a speaker
 * never collapses the listener onto `0 m` (undefined HRTF direction) or inside a wall obstacle.
 */
fun findSafeStandPoseNearSource(
    room: RoomDimensions,
    walls: List<WallObstacle>,
    sourceX: Float,
    sourceY: Float,
    sourceZ: Float,
    fromPose: ListenerPose,
    standDistanceM: Float = 0.55f,
    listenerRadiusM: Float = 0.22f,
): ListenerPose {
    val r = room.sanitized()
    val halfX = r.widthX * 0.48f
    val halfY = r.lengthY * 0.48f
    val z = sourceZ.coerceIn(0.25f, (r.heightZ - 0.15f).coerceAtLeast(0.25f))
    val dist = standDistanceM.coerceIn(0.35f, 1.5f)

    val dirs = ArrayList<Pair<Float, Float>>(9)
    val toFromX = fromPose.x - sourceX
    val toFromY = fromPose.y - sourceY
    val toFromLen = hypot(toFromX.toDouble(), toFromY.toDouble()).toFloat()
    if (toFromLen > 0.05f) {
        dirs.add((toFromX / toFromLen) to (toFromY / toFromLen))
    }
    // Cardinal and diagonal fallback offsets around the speaker
    val diag = 0.70710677f
    dirs.add(0f to -1f)
    dirs.add(0f to 1f)
    dirs.add(-1f to 0f)
    dirs.add(1f to 0f)
    dirs.add(-diag to -diag)
    dirs.add(diag to -diag)
    dirs.add(-diag to diag)
    dirs.add(diag to diag)

    for ((dx, dy) in dirs) {
        val cx = sourceX + dx * dist
        val cy = sourceY + dy * dist
        if (cx < -halfX || cx > halfX || cy < -halfY || cy > halfY) continue
        val blockedPoint = findCollidingWallObstacleSegment(
            walls = walls,
            fromX = cx,
            fromY = cy,
            fromZ = z,
            toX = cx,
            toY = cy,
            toZ = z,
            listenerRadiusM = listenerRadiusM,
        )
        if (blockedPoint != null) continue
        val blockedSight = findCollidingWallObstacleSegment(
            walls = walls,
            fromX = sourceX,
            fromY = sourceY,
            fromZ = z,
            toX = cx,
            toY = cy,
            toZ = z,
            listenerRadiusM = 0.08f,
        )
        if (blockedSight != null) continue

        val yawToSource = (atan2((sourceX - cx).toDouble(), (sourceY - cy).toDouble()) * 180.0 / PI).toFloat()
        return ListenerPose(x = cx, y = cy, z = z, yawDeg = yawToSource).clampedTo(r)
    }

    return fromPose.copy(x = sourceX, y = sourceY, z = z).clampedTo(r)
}
