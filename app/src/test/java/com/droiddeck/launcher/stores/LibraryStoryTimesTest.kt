package com.droiddeck.launcher.stores

import android.content.Context
import android.os.Looper
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LibraryStoryTimesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        LibraryStoryTimes.resetForTest()
        LibraryStoryTimes.backoffWait = { _, _ -> }
        File(context.filesDir, "game-facts/hltb").deleteRecursively()
    }

    @After fun tearDown() {
        LibraryStoryTimes.resetForTest()
    }

    private fun writeHltbCache(title: String, json: JSONObject) {
        val name = TitleMatch.normalize(title).take(80).ifEmpty { "_" + title.hashCode().toUInt() }
        val file = File(context.filesDir, "game-facts/hltb/$name.json")
        file.parentFile?.mkdirs()
        file.writeText(json.toString())
    }

    private fun awaitSettled(token: Int) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (LibraryStoryTimes.settled < token && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Expected settled >= $token, was ${LibraryStoryTimes.settled}", LibraryStoryTimes.settled >= token)
    }

    @Test fun cachedHltbReadsHitsAndFreshMissesWithoutNetwork() {
        val now = System.currentTimeMillis()
        val staleAt = now - 30L * 24 * 60 * 60 * 1000
        writeHltbCache(
            "Story Cache Hit Game",
            JSONObject().put("at", staleAt).put("main", 23_400).put("extras", 36_000).put("completionist", 54_000).put("url", "https://howlongtobeat.com/game/1"),
        )
        writeHltbCache("Story Cache Fresh Miss Game", JSONObject().put("at", now).put("none", true))
        writeHltbCache("Story Cache Stale Miss Game", JSONObject().put("at", staleAt).put("none", true))

        val hit = GameFacts.cachedHltb(context, "Story Cache Hit Game")
        assertTrue(hit is Lookup.Found && hit.value.main == 23_400)
        assertEquals(Lookup.None, GameFacts.cachedHltb(context, "Story Cache Fresh Miss Game"))
        assertNull(GameFacts.cachedHltb(context, "Story Cache Stale Miss Game"))
        assertNull(GameFacts.cachedHltb(context, "Story Cache Absent Game"))
    }

    @Test fun requestLoadsCachedMainStoryTimesAndMapsMissingToZero() {
        val now = System.currentTimeMillis()
        writeHltbCache(
            "Story Req Short",
            JSONObject().put("at", now).put("main", 18_000).put("extras", 0).put("completionist", 0).put("url", "https://howlongtobeat.com/game/10"),
        )
        writeHltbCache(
            "Story Req Extras Only",
            JSONObject().put("at", now).put("main", 0).put("extras", 14_400).put("completionist", 0).put("url", "https://howlongtobeat.com/game/11"),
        )
        writeHltbCache("Story Req None", JSONObject().put("at", now).put("none", true))

        val wants = listOf(
            LibraryStoryTimes.Want("app:10", "Story Req Short"),
            LibraryStoryTimes.Want("app:11", "Story Req Extras Only"),
            LibraryStoryTimes.Want("app:12", "Story Req None"),
        )
        val token = LibraryStoryTimes.request(context, wants)
        awaitSettled(token)

        assertEquals(18_000, LibraryStoryTimes.mainStory["app:10"])
        assertEquals(0, LibraryStoryTimes.mainStory["app:11"])
        assertEquals(0, LibraryStoryTimes.mainStory["app:12"])
        assertTrue(wants.all { LibraryStoryTimes.known(it.key, it.title) })
        LibraryStoryTimes.release(token)
    }

    @Test fun detailRefreshAndTitleRenameUpdatePublishedStoryTimes() {
        val memory = ConcurrentHashMap<String, Lookup<GameFacts.Hltb>>()
        memory["Zero Then Found"] = Lookup.None
        memory["Updated Length"] = Lookup.Found(GameFacts.Hltb(18_000, 0, 0, "https://howlongtobeat.com/game/20"))
        memory["Old Title"] = Lookup.Found(GameFacts.Hltb(10_800, 0, 0, "https://howlongtobeat.com/game/21"))
        LibraryStoryTimes.peekLookup = { title -> memory[title] }
        LibraryStoryTimes.cachedLookup = { _, title -> memory[title] }
        LibraryStoryTimes.fetchLookup = { _, title ->
            when (title) {
                "New Title" -> GameFacts.Hltb(43_200, 0, 0, "https://howlongtobeat.com/game/22").also { memory[title] = Lookup.Found(it) }
                else -> null
            }
        }

        val initial = listOf(
            LibraryStoryTimes.Want("app:20", "Zero Then Found"),
            LibraryStoryTimes.Want("app:21", "Updated Length"),
            LibraryStoryTimes.Want("app:22", "Old Title"),
        )
        awaitSettled(LibraryStoryTimes.request(context, initial))
        assertEquals(0, LibraryStoryTimes.mainStory["app:20"])
        assertEquals(18_000, LibraryStoryTimes.mainStory["app:21"])
        assertEquals(10_800, LibraryStoryTimes.mainStory["app:22"])

        // Detail page refreshes HLTB memory for app:20 and app:21, and app:22 is renamed.
        memory["Zero Then Found"] = Lookup.Found(GameFacts.Hltb(28_800, 0, 0, "https://howlongtobeat.com/game/20"))
        memory["Updated Length"] = Lookup.Found(GameFacts.Hltb(36_000, 0, 0, "https://howlongtobeat.com/game/21"))
        assertFalse(LibraryStoryTimes.known("app:22", "New Title"))

        val updated = listOf(
            LibraryStoryTimes.Want("app:20", "Zero Then Found"),
            LibraryStoryTimes.Want("app:21", "Updated Length"),
            LibraryStoryTimes.Want("app:22", "New Title"),
        )
        awaitSettled(LibraryStoryTimes.request(context, updated))
        assertEquals(28_800, LibraryStoryTimes.mainStory["app:20"])
        assertEquals(36_000, LibraryStoryTimes.mainStory["app:21"])
        assertEquals(43_200, LibraryStoryTimes.mainStory["app:22"])
        assertTrue(LibraryStoryTimes.known("app:22", "New Title"))
    }

    @Test fun filterToggleMidBatchDoesNotLoseOrPrematurelySettleReDemandedGame() {
        val memory = ConcurrentHashMap<String, Lookup<GameFacts.Hltb>>()
        val inA = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val inC = CountDownLatch(1)
        val releaseC = CountDownLatch(1)

        LibraryStoryTimes.peekLookup = { title -> memory[title] }
        LibraryStoryTimes.cachedLookup = { _, title -> memory[title] }
        LibraryStoryTimes.fetchLookup = { _, title ->
            when (title) {
                "Game A" -> {
                    inA.countDown()
                    assertTrue(releaseA.await(5, TimeUnit.SECONDS))
                    GameFacts.Hltb(7_200, 0, 0, "https://howlongtobeat.com/game/1").also { memory[title] = Lookup.Found(it) }
                }
                "Game B" -> GameFacts.Hltb(14_400, 0, 0, "https://howlongtobeat.com/game/2").also { memory[title] = Lookup.Found(it) }
                "Game C" -> {
                    inC.countDown()
                    assertTrue(releaseC.await(5, TimeUnit.SECONDS))
                    GameFacts.Hltb(21_600, 0, 0, "https://howlongtobeat.com/game/3").also { memory[title] = Lookup.Found(it) }
                }
                else -> null
            }
        }

        val a = LibraryStoryTimes.Want("app:1", "Game A")
        val b = LibraryStoryTimes.Want("app:2", "Game B")
        val c = LibraryStoryTimes.Want("app:3", "Game C")

        LibraryStoryTimes.request(context, listOf(a, b, c))
        assertTrue(inA.await(5, TimeUnit.SECONDS))

        // Drop B while A is in flight so the running batch skips B and advances to C.
        LibraryStoryTimes.request(context, listOf(a, c))
        releaseA.countDown()
        assertTrue(inC.await(5, TimeUnit.SECONDS))

        // Re-demand B while C is still running; B must resolve before token3 settles.
        val token3 = LibraryStoryTimes.request(context, listOf(a, b, c))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(LibraryStoryTimes.settled < token3)

        releaseC.countDown()
        awaitSettled(token3)
        assertEquals(7_200, LibraryStoryTimes.mainStory["app:1"])
        assertEquals(14_400, LibraryStoryTimes.mainStory["app:2"])
        assertEquals(21_600, LibraryStoryTimes.mainStory["app:3"])
    }

    @Test fun singleFailureDoesNotStarveOtherTitlesWhileConsecutiveFailuresStopTheRound() {
        val memory = ConcurrentHashMap<String, Lookup<GameFacts.Hltb>>()
        val attempted = Collections.synchronizedList(ArrayList<String>())
        LibraryStoryTimes.peekLookup = { title -> memory[title] }
        LibraryStoryTimes.cachedLookup = { _, title -> memory[title] }
        LibraryStoryTimes.fetchLookup = { _, title ->
            attempted += title
            when (title) {
                "Broken Title" -> null
                "Healthy One" -> GameFacts.Hltb(10_800, 0, 0, "https://howlongtobeat.com/game/31").also { memory[title] = Lookup.Found(it) }
                "Healthy Two" -> GameFacts.Hltb(25_200, 0, 0, "https://howlongtobeat.com/game/32").also { memory[title] = Lookup.Found(it) }
                "Fresh Retry Title" -> GameFacts.Hltb(32_400, 0, 0, "https://howlongtobeat.com/game/33").also { memory[title] = Lookup.Found(it) }
                else -> null
            }
        }

        val broken = LibraryStoryTimes.Want("app:30", "Broken Title")
        val healthy1 = LibraryStoryTimes.Want("app:31", "Healthy One")
        val healthy2 = LibraryStoryTimes.Want("app:32", "Healthy Two")

        awaitSettled(LibraryStoryTimes.request(context, listOf(broken, healthy1, healthy2)))
        assertNull(LibraryStoryTimes.mainStory["app:30"])
        assertEquals(10_800, LibraryStoryTimes.mainStory["app:31"])
        assertEquals(25_200, LibraryStoryTimes.mainStory["app:32"])

        // On retry, a newly added healthy title runs before the previously failed title.
        attempted.clear()
        val fresh = LibraryStoryTimes.Want("app:33", "Fresh Retry Title")
        awaitSettled(LibraryStoryTimes.request(context, listOf(broken, fresh)))
        assertEquals(listOf("Fresh Retry Title", "Broken Title"), attempted)
        assertEquals(32_400, LibraryStoryTimes.mainStory["app:33"])

        // Consecutive failures (offline/outage) stop the round after 3 attempts instead of scanning the rest.
        attempted.clear()
        val offline = (1..6).map { LibraryStoryTimes.Want("app:4$it", "Offline $it") }
        awaitSettled(LibraryStoryTimes.request(context, offline))
        assertEquals(listOf("Offline 1", "Offline 2", "Offline 3"), attempted)
    }

    @Test
    fun staleBatchDoesNotOverwriteRenamedTitle() {
        val firstBatchHit = CountDownLatch(1)
        val allowSecondTitle = CountDownLatch(1)
        val memory = java.util.concurrent.ConcurrentHashMap<String, Lookup<GameFacts.Hltb>>()
        LibraryStoryTimes.peekLookup = { title -> memory[title] }
        LibraryStoryTimes.cachedLookup = { _, title -> memory[title] }
        LibraryStoryTimes.fetchLookup = { _, title ->
            when (title) {
                "Old Name" -> GameFacts.Hltb(100, 0, 0, "https://howlongtobeat.com/game/1")
                "Sibling" -> {
                    firstBatchHit.countDown()
                    allowSecondTitle.await(5, TimeUnit.SECONDS)
                    GameFacts.Hltb(300, 0, 0, "https://howlongtobeat.com/game/2")
                }
                else -> null
            }
        }

        LibraryStoryTimes.request(
            context,
            listOf(
                LibraryStoryTimes.Want("app:50", "Old Name"),
                LibraryStoryTimes.Want("app:51", "Sibling"),
            ),
        )
        assertTrue(firstBatchHit.await(5, TimeUnit.SECONDS))

        memory["New Name"] = Lookup.Found(GameFacts.Hltb(200, 0, 0, "https://howlongtobeat.com/game/3"))
        val second = LibraryStoryTimes.request(context, listOf(LibraryStoryTimes.Want("app:50", "New Name")))
        allowSecondTitle.countDown()
        awaitSettled(second)

        assertEquals(200, LibraryStoryTimes.mainStory["app:50"])
        assertTrue(LibraryStoryTimes.known("app:50", "New Name"))
    }

    @Test
    fun revertingFailedRenameRestoresOriginalDuration() {
        val memory = java.util.concurrent.ConcurrentHashMap<String, Lookup<GameFacts.Hltb>>()
        memory["Original"] = Lookup.Found(GameFacts.Hltb(100, 0, 0, "https://howlongtobeat.com/game/1"))
        LibraryStoryTimes.peekLookup = { title -> memory[title] }
        LibraryStoryTimes.cachedLookup = { _, title -> memory[title] }
        LibraryStoryTimes.fetchLookup = { _, _ -> null }

        awaitSettled(LibraryStoryTimes.request(context, listOf(LibraryStoryTimes.Want("app:60", "Original"))))
        assertEquals(100, LibraryStoryTimes.mainStory["app:60"])

        awaitSettled(LibraryStoryTimes.request(context, listOf(LibraryStoryTimes.Want("app:60", "Uncached Rename"))))
        assertEquals(null, LibraryStoryTimes.mainStory["app:60"])

        awaitSettled(LibraryStoryTimes.request(context, listOf(LibraryStoryTimes.Want("app:60", "Original"))))
        assertEquals(100, LibraryStoryTimes.mainStory["app:60"])
    }

    @Test
    fun identicalPeriodicRetryDuringOutageStillStopsAfterThreeFailures() {
        val attempted = CopyOnWriteArrayList<String>()
        val offline = (1..6).map { LibraryStoryTimes.Want("app:7$it", "Outage $it") }
        var retryToken = 0
        LibraryStoryTimes.peekLookup = { null }
        LibraryStoryTimes.cachedLookup = { _, _ -> null }
        LibraryStoryTimes.fetchLookup = { _, title ->
            attempted += title
            if (attempted.size == 3) {
                retryToken = LibraryStoryTimes.request(context, offline)
            }
            null
        }

        val firstToken = LibraryStoryTimes.request(context, offline)
        awaitSettled(maxOf(firstToken, retryToken))
        if (retryToken > firstToken) awaitSettled(retryToken)
        assertEquals(listOf("Outage 1", "Outage 2", "Outage 3"), attempted)
    }

    @Test
    fun outageBackoffEscalatesOnConsecutiveFailuresAndResetsOnSuccess() {
        val waits = CopyOnWriteArrayList<Long>()
        val memory = ConcurrentHashMap<String, Lookup<GameFacts.Hltb>>()
        LibraryStoryTimes.peekLookup = { title -> memory[title] }
        LibraryStoryTimes.cachedLookup = { _, title -> memory[title] }
        LibraryStoryTimes.backoffWait = { ms, _ -> waits += ms }
        LibraryStoryTimes.fetchLookup = { _, title ->
            if (title == "Recover") {
                GameFacts.Hltb(7_200, 0, 0, "https://howlongtobeat.com/game/90").also { memory[title] = Lookup.Found(it) }
            } else {
                null
            }
        }

        val wants = listOf(
            LibraryStoryTimes.Want("app:80", "Fail 1"),
            LibraryStoryTimes.Want("app:81", "Fail 2"),
            LibraryStoryTimes.Want("app:82", "Recover"),
            LibraryStoryTimes.Want("app:83", "Fail 3"),
            LibraryStoryTimes.Want("app:84", "Fail 4"),
            LibraryStoryTimes.Want("app:85", "Fail 5"),
        )
        awaitSettled(LibraryStoryTimes.request(context, wants))
        assertEquals(listOf(5_000L, 10_000L, 5_000L, 10_000L), waits)
        assertEquals(7_200, LibraryStoryTimes.mainStory["app:82"])
    }

    @Test
    fun singleTerminalFailureDoesNotWaitForBackoff() {
        val waits = CopyOnWriteArrayList<Long>()
        LibraryStoryTimes.peekLookup = { null }
        LibraryStoryTimes.cachedLookup = { _, _ -> null }
        LibraryStoryTimes.fetchLookup = { _, _ -> null }
        LibraryStoryTimes.backoffWait = { ms, _ -> waits += ms }

        awaitSettled(LibraryStoryTimes.request(context, listOf(LibraryStoryTimes.Want("app:88", "Only One"))))
        assertEquals(emptyList<Long>(), waits)
    }

    @Test
    fun demandReplacedDuringFailedLookupSkipsBackoff() {
        LibraryStoryTimes.resetForTest()
        val inFirstFetch = CountDownLatch(1)
        val allowFirstFinish = CountDownLatch(1)
        val disk = ConcurrentHashMap<String, Lookup<GameFacts.Hltb>>()
        disk["Cached Replacement"] = Lookup.Found(GameFacts.Hltb(14_400, 0, 0, "https://howlongtobeat.com/game/89"))
        LibraryStoryTimes.peekLookup = { null }
        LibraryStoryTimes.cachedLookup = { _, title -> disk[title] }
        LibraryStoryTimes.fetchLookup = { _, title ->
            if (title == "Slow Fail") {
                inFirstFetch.countDown()
                assertTrue(allowFirstFinish.await(5, TimeUnit.SECONDS))
            }
            null
        }

        LibraryStoryTimes.request(
            context,
            listOf(
                LibraryStoryTimes.Want("app:89a", "Slow Fail"),
                LibraryStoryTimes.Want("app:89b", "Queued Second"),
            ),
        )
        assertTrue(inFirstFetch.await(5, TimeUnit.SECONDS))

        val replacement = LibraryStoryTimes.request(
            context,
            listOf(
                LibraryStoryTimes.Want("app:89b", "Queued Second"),
                LibraryStoryTimes.Want("app:89c", "Cached Replacement"),
            ),
        )
        val startedAt = System.nanoTime()
        allowFirstFinish.countDown()
        awaitSettled(replacement)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        assertTrue("Expected replacement demand to skip backoff, took ${elapsedMs}ms", elapsedMs < 2_000L)
        assertEquals(14_400, LibraryStoryTimes.mainStory["app:89c"])
    }

    @Test
    fun releaseInterruptsOutageBackoffPromptly() {
        LibraryStoryTimes.resetForTest()
        val realWait = LibraryStoryTimes.backoffWait
        val enteredBackoff = CountDownLatch(1)
        val waiter = AtomicReference<Thread>()
        val attempted = CopyOnWriteArrayList<String>()
        LibraryStoryTimes.peekLookup = { null }
        LibraryStoryTimes.cachedLookup = { _, _ -> null }
        LibraryStoryTimes.fetchLookup = { _, title ->
            attempted += title
            null
        }
        LibraryStoryTimes.backoffWait = { ms, round ->
            waiter.set(Thread.currentThread())
            enteredBackoff.countDown()
            realWait(ms, round)
        }

        val token = LibraryStoryTimes.request(
            context,
            listOf(
                LibraryStoryTimes.Want("app:90", "Outage A"),
                LibraryStoryTimes.Want("app:91", "Outage B"),
            ),
        )
        assertTrue(enteredBackoff.await(5, TimeUnit.SECONDS))
        val parkDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (waiter.get()?.state != Thread.State.TIMED_WAITING && System.nanoTime() < parkDeadline) {
            Thread.sleep(5)
        }
        assertEquals(Thread.State.TIMED_WAITING, waiter.get()?.state)
        val releasedAt = System.nanoTime()
        LibraryStoryTimes.release(token)
        awaitSettled(token)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - releasedAt)
        assertTrue("Expected backoff wait to wake promptly, took ${elapsedMs}ms", elapsedMs < 2_000L)
        assertEquals(listOf("Outage A"), attempted)
    }
}
