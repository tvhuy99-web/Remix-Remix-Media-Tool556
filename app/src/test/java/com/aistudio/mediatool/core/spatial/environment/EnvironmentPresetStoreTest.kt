package com.aistudio.mediatool.core.spatial.environment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvironmentPresetStoreTest {

    @Test
    fun uncheckedWallsAndCeilingMapToOpenAirMaterial() {
        val openSky = SavedEnvironmentPreset(
            id = "test_open",
            name = "Sân thượng",
            widthX = 10f,
            lengthY = 12f,
            heightZ = 5f,
            hasNorthWall = true,
            hasSouthWall = false,
            hasEastWall = false,
            hasWestWall = true,
            hasCeiling = false,
            hasFloor = true,
            defaultMaterial = AcousticMaterialPreset.CONCRETE,
        )

        assertEquals(3, openSky.builtSurfaceCount)
        val cfg = openSky.toEnvironmentConfig()
        assertEquals(AcousticMaterialPreset.CONCRETE, cfg.surfaces.frontWall.preset)
        assertEquals(AcousticMaterialPreset.OPEN_AIR, cfg.surfaces.backWall.preset)
        assertEquals(AcousticMaterialPreset.OPEN_AIR, cfg.surfaces.rightWall.preset)
        assertEquals(AcousticMaterialPreset.CONCRETE, cfg.surfaces.leftWall.preset)
        assertEquals(AcousticMaterialPreset.OPEN_AIR, cfg.surfaces.ceiling.preset)
        assertEquals(AcousticMaterialPreset.CONCRETE, cfg.surfaces.floor.preset)
        assertTrue(openSky.summaryText().contains("Trần"))
    }

    @Test
    fun exportAndImportJsonRoundTripPreservesDimensionsAndBoundaries() {
        val original = SavedEnvironmentPreset(
            id = "env_custom_1",
            name = "Phòng thử nghiệm",
            widthX = 7.5f,
            lengthY = 9.0f,
            heightZ = 3.6f,
            hasNorthWall = true,
            hasSouthWall = true,
            hasEastWall = false,
            hasWestWall = true,
            hasCeiling = false,
            hasFloor = true,
            defaultMaterial = AcousticMaterialPreset.WOOD,
        )

        val json = EnvironmentPresetStore.exportToJson(original)
        val imported = EnvironmentPresetStore.parseImportedPreset(json)

        assertEquals(original.name, imported.name)
        assertEquals(original.widthX, imported.widthX, 1e-4f)
        assertEquals(original.lengthY, imported.lengthY, 1e-4f)
        assertEquals(original.heightZ, imported.heightZ, 1e-4f)
        assertTrue(imported.hasNorthWall)
        assertTrue(imported.hasSouthWall)
        assertFalse(imported.hasEastWall)
        assertTrue(imported.hasWestWall)
        assertFalse(imported.hasCeiling)
        assertTrue(imported.hasFloor)
        assertEquals(AcousticMaterialPreset.WOOD, imported.defaultMaterial)
    }
}
