package com.droiddeck.launcher.core

import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.session.SelectedGameProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationEngineTest {
    @Test fun defaultsToFexAndPinsHexToV2() {
        assertEquals(TranslationEngine.FEX, TranslationEngine.DEFAULT)
        assertEquals(TranslationEngine.FEX, TranslationEngine.fromId(null))
        assertEquals(TranslationEngine.FEX, TranslationEngine.fromId(""))
        assertEquals(TranslationEngine.FEX, TranslationEngine.fromId("unknown"))
        assertEquals(TranslationEngine.HEX, TranslationEngine.fromId("HEX"))
        assertNull(TranslationEngine.fromIdOrNull("box64"))
        assertEquals("v2", TranslationEngine.HEX_DEFAULT_ENV["HEX_ENGINE"])
        assertEquals("1", TranslationEngine.HEX_DEFAULT_ENV["HEX_CACHE"])
        assertEquals("64", TranslationEngine.HEX_DEFAULT_ENV["HEX_CODE_CACHE_MB"])
    }

    @Test fun detectsActiveEngineFromProcMapsBeforeEnviron() {
        val hexMaps = "7f80000000-7f801b0000 r-xp 00000000 fd:01 123 /pfx/drive_c/windows/system32/hex.dll\n"
        val fexMaps = "7f80000000-7f80500000 r-xp 00000000 fd:01 456 /usr/lib/wine/aarch64-windows/libarm64ecfex.dll\n"
        val hexEnv = "DROIDDECK_TRANSLATOR=hex\u0000HODLL64=hex.dll\u0000HEX_ENGINE=v2\u0000"
        val fexEnv = "DROIDDECK_TRANSLATOR=fex\u0000FEX_TSOENABLED=1\u0000"

        assertEquals(TranslationEngine.HEX, TranslationEngine.detectFromProc(hexMaps, fexEnv))
        assertEquals(TranslationEngine.FEX, TranslationEngine.detectFromProc(fexMaps, hexEnv))
        assertEquals(TranslationEngine.HEX, TranslationEngine.detectFromProc("", hexEnv))
        assertEquals(TranslationEngine.FEX, TranslationEngine.detectFromProc("", fexEnv))
        assertNull(TranslationEngine.detectFromProc("", "PATH=/usr/bin\u0000"))
    }

    @Test fun switchingGameTranslatorPreservesAllOtherSettingsAndIsolation() {
        var config = GameEnvironment.Config()
        config = GameEnvironment.withGameFexPreset(config, "42", "STABILITY")
        config = GameEnvironment.withGameSync(config, "42", "esync")
        config = GameEnvironment.withGameNoSteam(config, "42", true)
        config = GameEnvironment.withScopeValue(config, "42", "DXVK_HUD", "fps")
        config = GameEnvironment.withScopeValue(config, "99", "DXVK_HUD", "compiler")

        val withHex = GameEnvironment.withGameTranslator(config, "42", TranslationEngine.HEX.id)
        assertEquals("hex", GameEnvironment.gameTranslator(withHex, "42"))
        assertNull(GameEnvironment.gameTranslator(withHex, "99"))
        assertEquals("STABILITY", GameEnvironment.gameFexPreset(withHex, "42"))
        assertEquals("esync", GameEnvironment.gameSync(withHex, "42"))
        assertTrue(GameEnvironment.gameNoSteam(withHex, "42"))
        assertEquals("fps", withHex.games["42"]?.get("DXVK_HUD"))
        assertEquals("compiler", withHex.games["99"]?.get("DXVK_HUD"))

        val backToFex = GameEnvironment.withGameTranslator(withHex, "42", TranslationEngine.FEX.id)
        assertEquals("fex", GameEnvironment.gameTranslator(backToFex, "42"))
        assertEquals("STABILITY", GameEnvironment.gameFexPreset(backToFex, "42"))
        assertEquals("esync", GameEnvironment.gameSync(backToFex, "42"))
        assertTrue(GameEnvironment.gameNoSteam(backToFex, "42"))

        val inherited = GameEnvironment.withGameTranslator(backToFex, "42", null)
        assertNull(GameEnvironment.gameTranslator(inherited, "42"))
        assertEquals("STABILITY", GameEnvironment.gameFexPreset(inherited, "42"))
    }

    @Test fun globalHexDefaultCanBeOverriddenPerGameBackToFex() {
        val hexDefaults = GameEnvironment.defaults("PERFORMANCE_TSO", translator = TranslationEngine.HEX.id)
        assertEquals("hex", hexDefaults[GameEnvironment.TRANSLATOR])
        assertEquals("v2", hexDefaults["HEX_ENGINE"])

        val fexDefaults = GameEnvironment.defaults("PERFORMANCE_TSO")
        assertFalse(fexDefaults.containsKey(GameEnvironment.TRANSLATOR))

        val config = GameEnvironment.withGameTranslator(GameEnvironment.Config(), "42", TranslationEngine.FEX.id)
        val game42 = GameEnvironment.effective(config, "PERFORMANCE_TSO", "42", translator = TranslationEngine.HEX.id)
        val game43 = GameEnvironment.effective(config, "PERFORMANCE_TSO", "43", translator = TranslationEngine.HEX.id)
        assertEquals("fex", game42[GameEnvironment.TRANSLATOR])
        assertEquals("hex", game43[GameEnvironment.TRANSLATOR])
    }

    @Test fun selectedGameProfileTracksTranslatorInheritanceWithoutCountingAsCustomEnv() {
        val game = Library.SteamGame(42, "OpenTTD", null, "internal")
        val snapshot = ComponentsManager.Snapshot(emptyList(), emptyList())

        val inherited = SelectedGameProfile.resolve(
            selectedAppId = 42L,
            games = listOf(game),
            generalFexPreset = "PERFORMANCE_TSO",
            environment = GameEnvironment.Config(),
            snapshot = snapshot,
            generalProtonId = null,
            gameProtonChoice = null,
            gameProtonId = null,
            gameComponents = emptyMap(),
            gameWindowsComponents = emptyList(),
            generalTranslator = TranslationEngine.HEX.id,
        )!!
        assertEquals("hex", inherited.translator.value)
        assertTrue(inherited.translator.inherited)
        assertFalse(inherited.hasOverrides)
        assertEquals(0, inherited.environmentOverrides)

        val overridden = SelectedGameProfile.resolve(
            selectedAppId = 42L,
            games = listOf(game),
            generalFexPreset = "PERFORMANCE_TSO",
            environment = GameEnvironment.withGameTranslator(GameEnvironment.Config(), "42", TranslationEngine.HEX.id),
            snapshot = snapshot,
            generalProtonId = null,
            gameProtonChoice = null,
            gameProtonId = null,
            gameComponents = emptyMap(),
            gameWindowsComponents = emptyList(),
            generalTranslator = TranslationEngine.FEX.id,
        )!!
        assertEquals("hex", overridden.translator.value)
        assertFalse(overridden.translator.inherited)
        assertTrue(overridden.hasOverrides)
        assertEquals(0, overridden.environmentOverrides)
    }
}
