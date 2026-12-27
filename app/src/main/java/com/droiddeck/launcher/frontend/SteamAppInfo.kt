package com.droiddeck.launcher.frontend

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

object SteamAppInfo {
    private const val TAG = "SteamAppInfo"
    private const val CACHE = "steam-appinfo.json"
    private const val CONTROLLERS_KEY = "controllers"
    private const val RETRY_AFTER_MS = 7L * 24 * 3600 * 1000
    private const val SCAN_BUFFER_BYTES = 64 * 1024
    private const val MAX_ENTRY_BYTES = 64L * 1024 * 1024
    private const val MAX_STRING_TABLE_BYTES = 128L * 1024 * 1024
    private const val MAX_CONTROLLER_TABLE_BYTES = 32L * 1024 * 1024
    const val SHARED_APP = "228980"

    enum class ControllerSupport { FULL, PARTIAL, NONE }

    class Info(val name: String, val sharedDepots: List<String>)

    private data class FileStamp(
        val path: String,
        val exists: Boolean,
        val mtime: FileTime?,
        val fallbackMtime: Long,
        val length: Long,
        val fileKey: Any?,
    )

    private class CacheSnapshot(val stamp: FileStamp, val json: JSONObject)

    private class LoadedCache(val json: JSONObject, val writable: Boolean)

    private class ScanResult(val infos: Map<Int, Info>, val complete: Boolean, val present: Set<Int>? = null)

    private val cacheLock = Any()
    private val picsLock = Any()
    private var cached: CacheSnapshot? = null

    fun appinfoFile(context: Context) = File(com.droiddeck.launcher.session.SessionPrefs.activeSteamRoot(context), "appcache/appinfo.vdf")

    fun info(context: Context, appId: Int, appinfo: File = appinfoFile(context)): Info? =
        infos(context, listOf(appId), appinfo)[appId]

    fun infos(context: Context, appIds: Collection<Int>, appinfo: File = appinfoFile(context)): Map<Int, Info> =
        synchronized(cacheLock) {
            if (appIds.isEmpty()) return emptyMap()
            val loaded = loadCache(context)
            val cache = loaded.json
            val now = System.currentTimeMillis()
            val mtime = appinfo.lastModified()
            val result = LinkedHashMap<Int, Info>()
            val seen = HashSet<Int>(appIds.size)
            val toRead = LinkedHashSet<Int>()
            val previousEntries = HashMap<Int, JSONObject>()
            for (appId in appIds) {
                if (!seen.add(appId)) continue
                val known = cache.optJSONObject(appId.toString())
                if (known != null) {
                    if (!known.optBoolean("miss")) {
                        result[appId] = Info(known.optString("name"), known.optJSONArray("depots").strings())
                        continue
                    }
                    if (now - known.optLong("at") < RETRY_AFTER_MS && known.optLong("mtime") == mtime) continue
                    previousEntries[appId] = known
                }
                toRead.add(appId)
            }
            if (toRead.isEmpty()) return result
            val scan = scanAll(appinfo, toRead)
            var cacheChanged = false
            for (appId in toRead) {
                val info = scan.infos[appId]
                if (info != null) result[appId] = info
                if (!loaded.writable) continue
                if (info == null && !scan.complete) continue
                val entry = JSONObject().put("at", now).put("mtime", mtime)
                previousEntries[appId]?.optLong("picsAt")?.takeIf { it > 0 }?.let { entry.put("picsAt", it) }
                if (info == null) {
                    entry.put("miss", true)
                } else {
                    entry.put("name", info.name).put("depots", JSONArray(info.sharedDepots))
                }
                cache.put(appId.toString(), entry)
                cacheChanged = true
            }
            if (cacheChanged) writeCache(context, cache)
            result
        }

    @androidx.annotation.VisibleForTesting
    internal var pics: (List<Int>) -> Map<Int, Info?>? = { SteamPics.lookup(it) }

    fun needLookup(context: Context, appIds: List<Int>): List<Int> = synchronized(cacheLock) {
        val distinct = appIds.distinct().filter { it > 0 }
        if (distinct.isEmpty()) return emptyList()
        val resolved = infos(context, distinct)
        val wanted = distinct.filter { it !in resolved }
        if (wanted.isEmpty()) return emptyList()
        val cache = loadCache(context).json
        val now = System.currentTimeMillis()
        wanted.filter { now - (cache.optJSONObject(it.toString())?.optLong("picsAt") ?: 0L) >= RETRY_AFTER_MS }
    }

    fun lookup(context: Context, appIds: List<Int>): Boolean = synchronized(picsLock) {
        val need = needLookup(context, appIds)
        if (need.isEmpty()) return false
        val answers = pics(need) ?: return false
        synchronized(cacheLock) {
            val loaded = loadCache(context)
            if (!loaded.writable) return false
            val cache = loaded.json
            val now = System.currentTimeMillis()
            val mtime = appinfoFile(context).lastModified()
            var changed = false
            for (id in need) {
                val existing = cache.optJSONObject(id.toString())
                if (existing != null && !existing.optBoolean("miss")) continue
                val info = answers[id]
                val entry = JSONObject().put("at", now).put("mtime", mtime).put("picsAt", now)
                if (info == null) entry.put("miss", true) else entry.put("name", info.name).put("depots", JSONArray(info.sharedDepots)).put("source", "pics")
                cache.put(id.toString(), entry)
                changed = true
            }
            if (!changed) false else writeCache(context, cache)
        }
    }

    fun state(context: Context, appId: Int): String = synchronized(cacheLock) {
        loadCache(context).json.optJSONObject(appId.toString())?.let { if (it.optBoolean("miss")) "miss" else "hit" } ?: "none"
    }

    private fun fileStamp(file: File): FileStamp? {
        if (File(file.path + ".bak").exists()) return null
        val path = file.absolutePath
        if (!file.exists()) return FileStamp(path, exists = false, mtime = null, fallbackMtime = 0L, length = 0L, fileKey = null)
        val attrs = runCatching { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java) }.getOrNull()
        return FileStamp(
            path = path,
            exists = true,
            mtime = attrs?.lastModifiedTime(),
            fallbackMtime = if (attrs == null) file.lastModified() else 0L,
            length = attrs?.size() ?: file.length(),
            fileKey = attrs?.fileKey(),
        )
    }

    private fun loadCache(context: Context): LoadedCache {
        val file = File(context.filesDir, CACHE)
        val stamp = fileStamp(file)
        val current = cached
        if (stamp != null && current != null && current.stamp == stamp) return LoadedCache(current.json, writable = true)
        if (stamp != null && !stamp.exists) {
            val empty = JSONObject()
            cached = CacheSnapshot(stamp, empty)
            return LoadedCache(empty, writable = true)
        }
        val raw = try {
            AtomicFile(file).readFully().toString(Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "cache read: ${e.javaClass.simpleName}")
            cached = null
            return LoadedCache(JSONObject(), writable = false)
        }
        val parsed = try {
            JSONObject(raw)
        } catch (e: Exception) {
            Log.w(TAG, "cache parse: ${e.javaClass.simpleName}")
            cached = null
            return LoadedCache(JSONObject(), writable = true)
        }
        val after = stamp ?: fileStamp(file)
        cached = if (after != null) CacheSnapshot(after, parsed) else null
        return LoadedCache(parsed, writable = true)
    }

    private fun writeCache(context: Context, cache: JSONObject): Boolean {
        val file = File(context.filesDir, CACHE)
        cached = null
        val atomic = AtomicFile(file)
        var out: FileOutputStream? = null
        return try {
            out = atomic.startWrite()
            out.write(cache.toString().toByteArray())
            atomic.finishWrite(out)
            true
        } catch (e: Exception) {
            Log.w(TAG, "cache write: ${e.javaClass.simpleName}")
            out?.let { atomic.failWrite(it) }
            cached = null
            false
        }
    }

    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }

    private class ControllerScan(val value: ControllerSupport?, val complete: Boolean, val ioError: Boolean = false)

    private class ControllerKeys(val count: Int, val keys: Map<Int, String>) {
        operator fun get(index: Int): String? {
            require(index in 0 until count)
            return keys[index]
        }
    }

    private fun parseController(value: String?): ControllerSupport? =
        value?.takeIf { it.isNotEmpty() }?.let { raw -> ControllerSupport.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } }

    fun controllerSupport(context: Context, appId: Int, file: File = appinfoFile(context)): ControllerSupport? {
        if (appId <= 0) return null
        val stamp = fileStamp(file)?.takeIf { it.exists } ?: return null
        val mtime = stamp.mtime?.toMillis() ?: stamp.fallbackMtime
        val path = stamp.path
        val length = stamp.length
        val fileKey = stamp.fileKey?.toString() ?: ""
        synchronized(cacheLock) {
            val group = loadCache(context).json.optJSONObject(CONTROLLERS_KEY)
            if (group != null &&
                group.optString("path") == path &&
                group.optLong("mtime") == mtime &&
                group.optLong("length") == length &&
                group.optString("fileKey") == fileKey
            ) {
                if (group.optBoolean("failed")) return null
                val apps = group.optJSONObject("apps")
                if (apps != null && apps.has(appId.toString())) {
                    return parseController(apps.optString(appId.toString()))
                }
            }
        }
        val scan = scanController(file, appId)
        if (scan.ioError || fileStamp(file) != stamp) return null
        synchronized(cacheLock) {
            val loaded = loadCache(context)
            if (!loaded.writable) return if (scan.complete) scan.value else null
            val cache = loaded.json
            val existing = cache.optJSONObject(CONTROLLERS_KEY)
            val group = if (existing != null &&
                existing.optString("path") == path &&
                existing.optLong("mtime") == mtime &&
                existing.optLong("length") == length &&
                existing.optString("fileKey") == fileKey
            ) existing else JSONObject()
                .put("path", path).put("mtime", mtime).put("length", length).put("fileKey", fileKey)
                .put("apps", JSONObject())
            if (!scan.complete) {
                group.put("failed", true).put("apps", JSONObject())
            } else {
                val apps = group.optJSONObject("apps") ?: JSONObject().also { group.put("apps", it) }
                apps.put(appId.toString(), scan.value?.name?.lowercase() ?: "")
            }
            cache.put(CONTROLLERS_KEY, group)
            writeCache(context, cache)
        }
        return if (scan.complete) scan.value else null
    }

    internal fun controllerSupport(file: File, appId: Int): ControllerSupport? {
        if (appId <= 0) return null
        val stamp = fileStamp(file)?.takeIf { it.exists } ?: return null
        val scan = scanController(file, appId)
        return if (scan.complete && fileStamp(file) == stamp) scan.value else null
    }

    private fun controllerOf(app: Map<*, *>, id: Int): ControllerSupport? {
        if ("appid" in app && app["appid"] != id.toString()) return null
        val common = app["common"] as? Map<*, *> ?: return null
        return parseController(common["controller_support"] as? String)
    }

    private fun readTextController(channel: FileChannel, length: Long, appId: Int): ControllerSupport? {
        if (length > 2 * 1024 * 1024) return null
        channel.position(0)
        val bytes = ByteBuffer.allocate(length.toInt())
        while (bytes.hasRemaining()) if (channel.read(bytes) < 0) throw EOFException()
        bytes.flip()
        val text = Charsets.UTF_8.newDecoder().decode(bytes).toString().removePrefix("\uFEFF")
        require('\u0000' !in text)
        val tree = SteamPics.KeyValues(text, strict = true).read()
        val root = tree["appinfo"] as? Map<*, *> ?: tree
        if ("appid" in root) {
            val id = (root["appid"] as? String)?.toIntOrNull() ?: return null
            return if (id == appId) controllerOf(root, id) else null
        }
        var found: ControllerSupport? = null
        var matches = 0
        for ((key, value) in root) {
            val id = (key as? String)?.toIntOrNull() ?: continue
            if (id != appId) continue
            val app = value as? Map<*, *> ?: continue
            if (++matches > 1) return null
            found = controllerOf(app, id)
        }
        return if (matches == 1) found else null
    }

    private fun scanController(file: File, appId: Int): ControllerScan {
        if (appId <= 0 || !file.isFile) return ControllerScan(null, complete = true)
        return try {
            FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
                val fileLen = channel.size()
                if (fileLen < 8L) return ControllerScan(null, complete = true)
                val reader = ChannelReader(channel)
                val magic = reader.readInt()
                val version = magic and 0xFF
                if (magic ushr 8 != 0x075644 || version !in 0x27..0x29) {
                    return ControllerScan(readTextController(channel, fileLen, appId), complete = true)
                }
                reader.skip(4L)
                val tableAt = if (version >= 0x29) {
                    if (fileLen < 16L) return ControllerScan(null, complete = true)
                    reader.readLong()
                } else -1L
                if (version >= 0x29 && (tableAt < 16L || tableAt + 4L > fileLen)) return ControllerScan(null, complete = false)
                val recordsEnd = if (version >= 0x29) tableAt else fileLen
                val fixed = if (version >= 0x28) 4 + 4 + 8 + 20 + 4 + 20 else 4 + 4 + 8 + 20 + 4
                var targetOffset = -1L
                var targetLength = -1
                var matches = 0
                var records = 0
                var terminated = false
                while (reader.pos + 4L <= recordsEnd) {
                    val id = reader.readInt()
                    if (id == 0) {
                        terminated = true
                        break
                    }
                    if (reader.pos + 4L > recordsEnd) return ControllerScan(null, complete = false)
                    val size = reader.readInt().toLong() and 0xFFFFFFFFL
                    if (size > recordsEnd - reader.pos) return ControllerScan(null, complete = false)
                    if (++records > 250_000) return ControllerScan(null, complete = false)
                    if (id == appId) {
                        matches++
                        if (matches == 1 && size in fixed.toLong()..MAX_ENTRY_BYTES) {
                            targetOffset = reader.pos + fixed
                            targetLength = (size - fixed).toInt()
                        } else {
                            targetOffset = -1L
                        }
                    }
                    reader.skip(size)
                }
                if (!terminated) return ControllerScan(null, complete = false)
                if (matches != 1 || targetOffset < 0L) return ControllerScan(null, complete = true)
                val keys = if (version < 0x29) null else readControllerKeys(channel, fileLen, tableAt)
                    ?: return ControllerScan(null, complete = false)
                channel.position(targetOffset)
                val support = runCatching { readController(ChannelReader(channel), targetLength, keys, appId) }.getOrNull()
                ControllerScan(support, complete = true)
            }
        } catch (e: EOFException) {
            Log.w(TAG, "appinfo: ${e.javaClass.simpleName}")
            ControllerScan(null, complete = false)
        } catch (e: CharacterCodingException) {
            Log.w(TAG, "appinfo: ${e.javaClass.simpleName}")
            ControllerScan(null, complete = false)
        } catch (e: IOException) {
            Log.w(TAG, "appinfo: ${e.javaClass.simpleName}")
            ControllerScan(null, complete = false, ioError = true)
        } catch (e: Exception) {
            Log.w(TAG, "appinfo: ${e.javaClass.simpleName}")
            ControllerScan(null, complete = false)
        }
    }

    private fun readControllerKeys(channel: FileChannel, fileLen: Long, at: Long): ControllerKeys? {
        channel.position(at)
        val reader = ChannelReader(channel)
        val restLen = fileLen - at - 4L
        val count = reader.readInt()
        if (count !in 0..1_000_000 || restLen !in count.toLong()..MAX_CONTROLLER_TABLE_BYTES) return null
        if (count == 0) return ControllerKeys(0, emptyMap())
        val end = at + 4L + restLen
        val scratch = ByteArray(20)
        val matched = HashMap<Int, String>(4)
        var found = 0
        while (found < count && reader.pos < end) {
            var len = 0
            var terminated = false
            while (reader.pos < end) {
                val b = reader.readByte()
                if (b == 0) {
                    terminated = true
                    break
                }
                if (len < scratch.size) scratch[len] = b.toByte()
                len++
            }
            if (!terminated) return null
            if (len <= scratch.size) {
                controllerField(scratch, 0, len)?.let { matched[found] = it }
            }
            found++
        }
        return if (found == count) ControllerKeys(count, matched) else null
    }

    internal fun read(file: File, appId: Int): Info? = readAll(file, setOf(appId))[appId]

    internal fun readAll(file: File, appIds: Set<Int>): Map<Int, Info> = scanAll(file, appIds).infos

    fun cached(file: File, appId: Int): Boolean? {
        val scan = scanAll(file, setOf(appId), bodies = false)
        val present = scan.present ?: return null
        return when {
            appId in present -> true
            scan.complete -> false
            else -> null
        }
    }

    private fun scanAll(file: File, appIds: Set<Int>, bodies: Boolean = true): ScanResult {
        val wanted = appIds.filterTo(HashSet(appIds.size)) { it > 0 }
        if (wanted.isEmpty() || !file.isFile) return ScanResult(emptyMap(), complete = true)
        return try {
            FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
                val fileLen = channel.size()
                if (fileLen < 8L) return ScanResult(emptyMap(), complete = true)
                val reader = ChannelReader(channel)
                val magic = reader.readInt()
                val version = magic and 0xFF
                if (magic ushr 8 != 0x075644 || version !in 0x27..0x29) return ScanResult(emptyMap(), complete = true)
                reader.skip(4L)
                val tableAt = if (version >= 0x29) {
                    if (fileLen < 16L) return ScanResult(emptyMap(), complete = true)
                    reader.readLong()
                } else -1L
                if (version >= 0x29 && (tableAt < 16L || tableAt + 4L > fileLen)) return ScanResult(emptyMap(), complete = false)
                val recordsEnd = if (version >= 0x29) tableAt else fileLen
                val fixed = if (version >= 0x28) 4 + 4 + 8 + 20 + 4 + 20 else 4 + 4 + 8 + 20 + 4
                val seen = HashSet<Int>(wanted.size)
                val rawBodies = LinkedHashMap<Int, ByteArray>()
                var complete = true
                try {
                    while (seen.size < wanted.size && reader.pos + 4L <= recordsEnd) {
                        val id = reader.readInt()
                        if (id == 0) break
                        if (reader.pos + 4L > recordsEnd) {
                            complete = false
                            break
                        }
                        val size = reader.readInt().toLong() and 0xFFFFFFFFL
                        if (size > recordsEnd - reader.pos) {
                            complete = false
                            break
                        }
                        if (id in wanted && seen.add(id)) {
                            if (bodies && size in fixed.toLong()..MAX_ENTRY_BYTES) {
                                reader.skip(fixed.toLong())
                                rawBodies[id] = reader.readBytes((size - fixed).toInt())
                            } else {
                                reader.skip(size)
                            }
                        } else {
                            reader.skip(size)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "appinfo: ${e.javaClass.simpleName}")
                    complete = false
                }
                if (rawBodies.isEmpty()) return ScanResult(emptyMap(), complete = complete, present = seen)
                val keyAt: ((Int) -> String)? = if (version >= 0x29) {
                    val table = runCatching { readStringTable(channel, fileLen, tableAt) }
                        .onFailure { Log.w(TAG, "appinfo: ${it.javaClass.simpleName}") }
                        .getOrNull()
                        ?: return ScanResult(emptyMap(), complete = false)
                    table::get
                } else null
                val out = LinkedHashMap<Int, Info>(rawBodies.size)
                for ((id, kvBytes) in rawBodies) {
                    runCatching {
                        val kv = ByteBuffer.wrap(kvBytes).order(ByteOrder.LITTLE_ENDIAN)
                        val tree = readMapWithKeys(kv, keyAt)
                        @Suppress("UNCHECKED_CAST")
                        val app = (tree["appinfo"] as? Map<String, Any>) ?: tree
                        out[id] = infoOf(app)
                    }.onFailure { Log.w(TAG, "appinfo: ${it.javaClass.simpleName}") }
                }
                ScanResult(out, complete = complete, present = seen)
            }
        } catch (e: Exception) {
            Log.w(TAG, "appinfo: ${e.javaClass.simpleName}")
            ScanResult(emptyMap(), complete = false)
        }
    }

    private class ChannelReader(private val channel: FileChannel, bufferSize: Int = SCAN_BUFFER_BYTES) {
        private val buf: ByteBuffer = ByteBuffer.allocate(bufferSize).order(ByteOrder.LITTLE_ENDIAN).apply { limit(0) }
        var pos: Long = channel.position()
            private set

        private fun ensure(need: Int) {
            if (buf.remaining() >= need) return
            buf.compact()
            while (buf.position() < need) {
                val n = channel.read(buf)
                if (n < 0) throw EOFException()
            }
            buf.flip()
        }

        fun readByte(): Int {
            ensure(1)
            pos++
            return buf.get().toInt() and 0xff
        }

        fun readInt(): Int {
            ensure(4)
            val v = buf.int
            pos += 4L
            return v
        }

        fun readLong(): Long {
            ensure(8)
            val v = buf.long
            pos += 8L
            return v
        }

        fun skip(n: Long) {
            if (n <= 0L) return
            val rem = buf.remaining().toLong()
            if (n <= rem) {
                buf.position(buf.position() + n.toInt())
            } else {
                val target = pos + n
                buf.position(0)
                buf.limit(0)
                channel.position(target)
            }
            pos += n
        }

        fun readBytes(len: Int): ByteArray {
            val out = ByteArray(len)
            var off = 0
            val take = minOf(len, buf.remaining())
            if (take > 0) {
                buf.get(out, 0, take)
                off += take
                pos += take.toLong()
            }
            if (off < len) {
                val dst = ByteBuffer.wrap(out, off, len - off)
                while (dst.hasRemaining()) {
                    val n = channel.read(dst)
                    if (n < 0) throw EOFException()
                    pos += n.toLong()
                }
            }
            return out
        }
    }

    private val controllerFields = arrayOf("appinfo", "appid", "common", "controller_support")

    private fun controllerField(bytes: ByteArray, start: Int, length: Int): String? = controllerFields.firstOrNull { key ->
        key.length == length && key.indices.all { bytes[start + it].toInt().toChar().lowercaseChar() == key[it] }
    }

    private fun readController(reader: ChannelReader, length: Int, keys: ControllerKeys?, id: Int): ControllerSupport? {
        val end = reader.pos + length
        val scratch = ByteArray(20)
        var fields = 0
        var hasId = false
        var support: ControllerSupport? = null
        var hasController = false
        fun byte(): Int {
            require(reader.pos < end)
            return reader.readByte()
        }
        fun token(): Int {
            var n = 0
            while (true) {
                val c = byte()
                if (c == 0) return n
                if (n < scratch.size) scratch[n] = c.toByte()
                n++
            }
        }
        fun map(section: String?, depth: Int) {
            require(depth <= 64)
            while (true) {
                val type = byte()
                if (type == 8) return
                require(++fields <= 250_000)
                val key = if (keys != null) keys[reader.readInt()] else controllerField(scratch, 0, token())
                val app = section == "appinfo"
                val appId = app && key == "appid"
                val controller = section == "common" && key == "controller_support"
                if (appId) {
                    require(!hasId && type in 1..2)
                    hasId = true
                }
                if (controller) {
                    require(!hasController && type == 1)
                    hasController = true
                }
                when (type) {
                    0 -> {
                        val relevant = (depth == 0 && key == "appinfo") || (app && key == "common")
                        map(if (relevant) key else null, depth + 1)
                    }
                    1 -> {
                        val size = token()
                        if (appId || controller) {
                            require(size <= scratch.size)
                            val value = String(scratch, 0, size, Charsets.UTF_8)
                            if (appId) require(value == id.toString())
                            else support = ControllerSupport.entries.firstOrNull { it.name.equals(value, true) }
                        }
                    }
                    2, 3 -> if (appId) require(reader.readInt() == id) else reader.skip(4)
                    7, 10 -> reader.skip(8)
                    else -> error("Unknown VDF type")
                }
            }
        }
        map("appinfo", 0)
        require(reader.pos == end)
        return support
    }

    private class StringTable(private val bytes: ByteArray, private val offsets: IntArray, private val count: Int) {
        private val decoded = HashMap<Int, String>()

        operator fun get(index: Int): String {
            if (index !in 0 until count) return ""
            return decoded.getOrPut(index) {
                val start = offsets[index]
                String(bytes, start, offsets[index + 1] - start - 1, Charsets.UTF_8)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    internal fun infoOf(app: Map<String, Any>): Info {
        val name = (app["common"] as? Map<String, Any>)?.get("name") as? String ?: ""
        val depots = (app["depots"] as? Map<String, Any>).orEmpty()
        val shared = depots.mapNotNull { (key, value) ->
            val depot = value as? Map<String, Any> ?: return@mapNotNull null
            key.takeIf { (depot["depotfromapp"] as? String) == SHARED_APP || (key in SteamRedists.DEPOTS && depot["sharedinstall"] != null) }
        }
        return Info(name, shared)
    }

    private fun readStringTable(channel: FileChannel, fileLen: Long, at: Long): StringTable? {
        channel.position(at)
        val countBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        while (countBuf.hasRemaining()) {
            if (channel.read(countBuf) < 0) throw EOFException()
        }
        countBuf.flip()
        val count = countBuf.int
        val restLen = fileLen - at - 4L
        if (count < 0 || restLen < 0L || restLen > MAX_STRING_TABLE_BYTES || (count > 0 && restLen == 0L)) {
            return null
        }
        if (count == 0) return StringTable(ByteArray(0), IntArray(1), 0)
        val rest = ByteArray(restLen.toInt())
        val restBuf = ByteBuffer.wrap(rest)
        while (restBuf.hasRemaining()) {
            if (channel.read(restBuf) < 0) throw EOFException()
        }
        val maxCount = minOf(count, rest.size)
        val offsets = IntArray(maxCount + 1)
        var found = 0
        offsets[0] = 0
        for (i in rest.indices) {
            if (found == maxCount) break
            if (rest[i] == 0.toByte()) {
                found++
                offsets[found] = i + 1
            }
        }
        return StringTable(rest, offsets, found)
    }

    private fun cstring(b: ByteBuffer): String {
        val start = b.position()
        while (b.get() != 0.toByte()) { }
        val bytes = ByteArray(b.position() - start - 1)
        b.position(start); b.get(bytes); b.get()
        return String(bytes, Charsets.UTF_8)
    }

    /** With [strict], a map that runs out of bytes or holds an unknown type throws instead of returning what was read. */
    internal fun readMap(b: ByteBuffer, strings: List<String>?, strict: Boolean = false): Map<String, Any> =
        readMapWithKeys(b, if (strings != null) { i -> strings.getOrElse(i) { "" } } else null, strict)

    private fun readMapWithKeys(b: ByteBuffer, keyAt: ((Int) -> String)?, strict: Boolean = false): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        while (b.hasRemaining()) {
            val type = b.get().toInt() and 0xFF
            if (type == 0x08) return out
            val key = if (keyAt != null) keyAt(b.int) else cstring(b)
            when (type) {
                0x00 -> out[key] = readMapWithKeys(b, keyAt, strict)
                0x01 -> out[key] = cstring(b)
                0x02 -> out[key] = b.int.toString()
                0x03 -> out[key] = b.float.toString()
                0x07, 0x0A -> out[key] = b.long.toString()
                else -> if (strict) throw IllegalArgumentException("unknown VDF type $type") else return out
            }
        }
        if (strict) throw IllegalArgumentException("unterminated VDF map")
        return out
    }
}
