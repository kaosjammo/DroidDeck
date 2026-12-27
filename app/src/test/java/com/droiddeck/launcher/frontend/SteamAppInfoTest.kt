package com.droiddeck.launcher.frontend

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SteamAppInfoTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file() = File(tmp.newFolder(), "appinfo.vdf")

    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun writeV28(
        file: File, appId: Int, name: String, controller: String? = null, embedded: Int? = null,
        duplicate: Pair<String, Int>? = null, extra: ByteArray = byteArrayOf(),
    ) {
        val kv = ByteArrayOutputStream().apply {
            fun cstring(s: String) { write(s.toByteArray()); write(0) }
            write(0x00); cstring(if (controller == null) "appinfo" else "AppInfo")
            if (embedded != null) {
                write(0x02); cstring("AppID"); write(le(4).putInt(embedded).array())
            }
            if (duplicate != null) {
                write(0x01); cstring(duplicate.first); cstring(duplicate.second.toString())
            }
            write(0x00); cstring(if (controller == null) "common" else "Common")
            write(0x01); cstring("name"); cstring(name)
            if (controller != null) {
                write(0x01); cstring("Controller_Support"); cstring(controller)
            }
            write(0x08); write(extra); write(0x08); write(0x08)
        }.toByteArray()
        val body = ByteArray(60) + kv
        val out = le(8 + 8 + body.size + 4).putInt(0x07564428).putInt(1).putInt(appId).putInt(body.size).put(body).putInt(0)
        file.writeBytes(out.array())
    }

    @Test fun controllerSupportUsesOnlyExplicitValuesAndIgnoresKeyCase() {
        val file = file()
        assertNull(SteamAppInfo.controllerSupport(file, 42))
        for (support in SteamAppInfo.ControllerSupport.entries) {
            writeV28(file, 42, "Game", support.name.lowercase())
            assertEquals(support, SteamAppInfo.controllerSupport(file, 42))
            assertNull(SteamAppInfo.controllerSupport(file, 43))
        }
        writeV28(file, 42, "Game", "unknown")
        assertNull(SteamAppInfo.controllerSupport(file, 42))
        writeV28(file, 42, "Game")
        assertNull(SteamAppInfo.controllerSupport(file, 42))
        writeV28(file, 42, "Game", "none")
        val corrupt = file.readBytes()
        corrupt[corrupt.lastIndex - 4] = 17
        file.writeBytes(corrupt)
        assertNull(SteamAppInfo.controllerSupport(file, 42))
        file.writeBytes(corrupt.copyOf(25))
        assertNull(SteamAppInfo.controllerSupport(file, 42))
    }

    @Test fun trailingBytesAfterTheRootTerminatorInvalidateTheHint() {
        val file = file()
        writeV28(file, 42, "Game", "partial", extra = byteArrayOf(8, 8, 99, 0))
        assertNull(SteamAppInfo.controllerSupport(file, 42))
    }

    @Test fun binaryRecordMustAgreeWithItsEmbeddedAppId() {
        val file = file()
        writeV28(file, 42, "Other", "full", embedded = 43)
        assertNull(SteamAppInfo.controllerSupport(file, 42))
        assertNull(SteamAppInfo.controllerSupport(file, 43))
        writeV28(file, 42, "Matching", "full", embedded = 42)
        assertEquals(SteamAppInfo.ControllerSupport.FULL, SteamAppInfo.controllerSupport(file, 42))
    }

    @Test fun duplicateBinaryAppIdsCannotHideAConflictInEitherOrder() {
        for (key in listOf("AppID", "appid", "APPID")) {
            for ((first, second) in listOf(43 to 42, 42 to 43, 42 to 42)) {
                val file = file()
                writeV28(file, 42, "Game", "full", embedded = first, duplicate = key to second)
                assertNull(SteamAppInfo.controllerSupport(file, 42))
            }
        }
    }

    @Test fun duplicateRecordsAreAmbiguousRegardlessOfWhichGameIsOpenedFirst() {
        val file = file()
        fun record(id: Int, support: String): ByteArray {
            writeV28(file, id, "Game", support)
            return file.readBytes().let { it.copyOfRange(8, it.size - 4) }
        }
        val records = record(42, "none") + record(43, "partial") + record(42, "full")
        val bytes = file.readBytes().copyOf(8) + records + ByteArray(4)
        for (order in listOf(listOf(42, 43), listOf(43, 42))) {
            val vdf = file().apply { writeBytes(bytes) }
            for (id in order) {
                val expected = if (id == 42) null else SteamAppInfo.ControllerSupport.PARTIAL
                assertEquals(expected, SteamAppInfo.controllerSupport(vdf, id))
            }
        }
    }

    @Test fun skippedSectionsStillRespectRecordBoundariesDepthAndFieldBudget() {
        val depots = "\u0000depots\u0000".toByteArray()
        val end = byteArrayOf(8)
        val field = byteArrayOf(2, 0, 0, 0, 0, 0)
        fun read(extra: ByteArray) = SteamAppInfo.controllerSupport(file().apply {
            writeV28(this, 42, "Game", "partial", extra = depots + extra + end)
        }, 42)
        assertEquals(SteamAppInfo.ControllerSupport.PARTIAL, read(ByteArray(12_000 * 6) { field[it % 6] }))
        assertNull(read(byteArrayOf(99, 0)))
        assertNull(read(byteArrayOf(1, 0, 65)))
        assertNull(read(ByteArray(65 * 2) + ByteArray(65) { 8 }))
        assertNull(read(ByteArray(250_000 * 6) { field[it % 6] }))
    }

    @Test fun bogusStringTableCountRejectsControllerHintWithoutBreakingDirectRead() {
        val file = file()
        WinCompSourcesTest.writeAppinfo(file, 42)
        val bytes = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        bytes.putInt(bytes.getLong(8).toInt(), Int.MAX_VALUE)
        file.writeBytes(bytes.array())
        assertEquals(listOf("228986", "228990"), SteamAppInfo.read(file, 42)!!.sharedDepots)
        assertNull(SteamAppInfo.controllerSupport(file, 42))
        assertNull(SteamAppInfo.controllerSupport(file, 42))
    }

    @Test fun textKeyValuesRequireMatchingAppIdAndWellFormedBoundedInput() {
        val file = file()
        val common = """"Common" { "Controller_Support" "FuLL" }"""
        for (text in listOf(""" "AppInfo" { "AppID" "42" $common } """, "42 { $common }", "appinfo { 42 { $common } }")) {
            file.writeText(text)
            assertEquals(SteamAppInfo.ControllerSupport.FULL, SteamAppInfo.controllerSupport(file, 42))
            assertNull(SteamAppInfo.controllerSupport(file, 41))
        }
        for (text in listOf(
            "AppInfo { $common }", "42 { appid 43 $common }", "AppInfo { appid 43 $common }",
            "42 { appid 43 AppID 42 $common }", "42 { appid 42 appid 42 $common }",
            "42 { $common } 042 { \"common\" { \"controller_support\" \"none\" } }",
            "42 { $common", "42 { $common } }", "42 { $common } trailing \"",
            "42 { $common }" + " ".repeat(2 * 1024 * 1024), "a { ".repeat(100) + "}".repeat(100),
        )) {
            file.writeText(text)
            assertNull(SteamAppInfo.controllerSupport(file, 42))
        }
    }

    @Test fun truncatedV28TerminatorSuppressesControllerHintWhileKeepingDirectRead() {
        val file = file()
        writeV28(file, 17470, "Some Game", "partial")
        assertEquals(SteamAppInfo.ControllerSupport.PARTIAL, SteamAppInfo.controllerSupport(file, 17470))
        val withController = file.readBytes()
        file.writeBytes(withController.copyOf(withController.size - 3))
        assertNull(SteamAppInfo.controllerSupport(file, 17470))
        writeV28(file, 17470, "Some Game")
        val plain = file.readBytes()
        file.writeBytes(plain.copyOf(plain.size - 3))
        assertEquals("Some Game", SteamAppInfo.read(file, 17470)!!.name)
    }

    @Test fun anAppInTheClientsCacheIsToldApartFromOneMissingFromIt() {
        val file = file()
        WinCompSourcesTest.writeAppinfo(file, 17470)
        assertEquals(true, SteamAppInfo.cached(file, 17470))
        assertEquals(false, SteamAppInfo.cached(file, 1145360))
    }

    @Test fun theOlderFormatWithoutAStringTableIsReadToo() {
        val file = file()
        writeV28(file, 17470, "Some Game")
        assertTrue(SteamAppInfo.cached(file, 17470)!!)
        assertFalse(SteamAppInfo.cached(file, 22330)!!)
        assertEquals("Some Game", SteamAppInfo.read(file, 17470)!!.name)
        assertNull(SteamAppInfo.read(file, 22330))
    }

    @Test fun aMissingOrUnknownCacheIsNotTakenAsMissingTheApp() {
        val missing = file()
        assertNull(SteamAppInfo.cached(missing, 17470))
        val newer = file().apply { writeBytes(le(16).putInt(0x0756442A).putInt(1).array()) }
        assertNull(SteamAppInfo.cached(newer, 17470))
        val garbage = file().apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertNull(SteamAppInfo.cached(garbage, 17470))
    }

    @Test fun aCacheCutShortBeforeTheAppIsNotTakenAsMissingIt() {
        val truncated = file().apply { writeBytes(le(24).putInt(0x07564428).putInt(1).putInt(220).putInt(1000).putLong(0).array()) }
        assertNull(SteamAppInfo.cached(truncated, 17470))
    }

    @Test fun v29ControllerHintPersistsInAppInfoCacheAndInvalidatesOnChange() {
        val ctx = RuntimeEnvironment.getApplication()
        val cacheFile = File(ctx.filesDir, "steam-appinfo.json")
        cacheFile.delete()
        val file = file()
        fun writeV29(appId: Int, support: String, padKey: String = "unused") {
            val strings = listOf(padKey, "appinfo", "common", "name", "Controller_Support")
            fun key(s: String) = le(4).putInt(strings.indexOf(s)).array()
            val kv = ByteArrayOutputStream().apply {
                write(0x00); write(key("appinfo"))
                write(0x00); write(key("common"))
                write(0x01); write(key("name")); write("V29 Game".toByteArray()); write(0)
                write(0x01); write(key("Controller_Support")); write(support.toByteArray()); write(0)
                write(0x08); write(0x08); write(0x08)
            }.toByteArray()
            val body = ByteArray(60) + kv
            val table = ByteArrayOutputStream().apply {
                write(le(4).putInt(strings.size).array())
                for (s in strings) { write(s.toByteArray()); write(0) }
            }.toByteArray()
            val tableAt = 16L + 8L + body.size + 4L
            val out = le(tableAt.toInt() + table.size)
                .putInt(0x07564429).putInt(1).putLong(tableAt)
                .putInt(appId).putInt(body.size).put(body).putInt(0).put(table)
            file.writeBytes(out.array())
        }
        writeV29(42, "partial")
        assertEquals(SteamAppInfo.ControllerSupport.PARTIAL, SteamAppInfo.controllerSupport(ctx, 42, file))
        assertEquals("none", SteamAppInfo.state(ctx, 42))
        val cachedJson = JSONObject(cacheFile.readText()).getJSONObject("controllers")
        assertEquals("partial", cachedJson.getJSONObject("apps").getString("42"))
        assertEquals("V29 Game", SteamAppInfo.info(ctx, 42, file)!!.name)

        writeV29(42, "none", padKey = "longer_unused_key")
        file.setLastModified(file.lastModified() + 5_000L)
        assertEquals(SteamAppInfo.ControllerSupport.NONE, SteamAppInfo.controllerSupport(ctx, 42, file))

        val corrupt = file.readBytes()
        file.writeBytes(corrupt.copyOf(corrupt.size - 3))
        file.setLastModified(file.lastModified() + 5_000L)
        assertNull(SteamAppInfo.controllerSupport(ctx, 42, file))
        assertTrue(JSONObject(cacheFile.readText()).getJSONObject("controllers").optBoolean("failed"))

        writeV29(42, "full", padKey = "recovered_unused_key")
        file.setLastModified(file.lastModified() + 5_000L)
        assertEquals(SteamAppInfo.ControllerSupport.FULL, SteamAppInfo.controllerSupport(ctx, 42, file))

        val savedMtime = file.lastModified()
        val replacement = File(file.parentFile, "appinfo.new")
        val prev = file
        writeV29(42, "none", padKey = "recovered_unused_key")
        val newBytes = prev.readBytes()
        replacement.writeBytes(newBytes)
        replacement.setLastModified(savedMtime)
        assertTrue(replacement.renameTo(prev))
        assertEquals(SteamAppInfo.ControllerSupport.NONE, SteamAppInfo.controllerSupport(ctx, 42, prev))

        val unreadable = file()
        writeV28(unreadable, 42, "Locked", "partial")
        assertTrue(unreadable.setReadable(false))
        try {
            if (!unreadable.canRead()) {
                assertNull(SteamAppInfo.controllerSupport(ctx, 42, unreadable))
                assertTrue(unreadable.setReadable(true))
                assertEquals(SteamAppInfo.ControllerSupport.PARTIAL, SteamAppInfo.controllerSupport(ctx, 42, unreadable))
            }
        } finally {
            unreadable.setReadable(true)
        }
    }
}
