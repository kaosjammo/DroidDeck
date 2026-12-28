package com.droiddeck.launcher.stores

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.stores.download.DownloadQueue
import java.util.concurrent.Executors

object LibraryStoryTimes {
    private const val TAG = "LibraryStoryTimes"
    private const val PUBLISH_EVERY = 12
    private const val MAX_CONSECUTIVE_FAILURES = 3
    private const val OUTAGE_BACKOFF_INITIAL_MS = 5_000L
    private const val OUTAGE_BACKOFF_MAX_MS = 60_000L

    data class Want(val key: String, val title: String)
    private data class Published(val title: String, val main: Int)

    val mainStory = mutableStateMapOf<String, Int>()
    var settled by mutableIntStateOf(0)
        private set

    internal var peekLookup: (String) -> Lookup<GameFacts.Hltb>? = GameFacts::peekHltb
    internal var cachedLookup: (Context, String) -> Lookup<GameFacts.Hltb>? = GameFacts::cachedHltb
    internal var fetchLookup: (Context, String) -> GameFacts.Hltb? = GameFacts::hltb
    internal var backoffWait: (Long, Int) -> Unit = ::waitOutageBackoff

    private val worker = Executors.newSingleThreadExecutor(DownloadQueue.workerFactory("hltb"))
    private val lock = Any()
    private val published = HashMap<String, Published>()
    private val pendingRemoval = HashMap<String, Int>()
    private val seeded = HashSet<String>()
    private val demanded = LinkedHashMap<String, Want>()
    private val failed = LinkedHashSet<String>()
    private var generation = 0
    private var workerScheduled = false

    fun known(key: String, title: String? = null): Boolean = synchronized(lock) {
        if (!mainStory.containsKey(key)) return false
        val p = published[key] ?: return true
        title == null || p.title == title
    }

    fun request(context: Context, wants: List<Want>): Int {
        val updates = HashMap<String, Published>()
        val removals = HashSet<String>()
        val inMainStory = wants.filter { mainStory.containsKey(it.key) }.map { it.key }.toSet()
        var scheduleWorker = false
        var settleNow = false
        val token = synchronized(lock) {
            val t = ++generation
            demanded.clear()
            for (w in wants) demanded[w.key] = w
            for (w in wants) {
                val prev = published[w.key]
                val renamed = prev != null && prev.title != w.title
                if (renamed) {
                    published.remove(w.key)
                    seeded.remove(w.key)
                    failed.remove(w.key)
                    pendingRemoval[w.key] = t
                    removals += w.key
                }
                val peek = peekLookup(w.title)
                if (peek is Lookup.Found) {
                    val main = peek.value.main.coerceAtLeast(0)
                    if (prev == null || renamed || prev.main != main) {
                        val entry = Published(w.title, main)
                        published[w.key] = entry
                        seeded.remove(w.key)
                        pendingRemoval.remove(w.key)
                        failed.remove(w.key)
                        updates[w.key] = entry
                        removals.remove(w.key)
                    }
                } else if (prev == null && !renamed && w.key !in pendingRemoval && w.key in inMainStory && peek == null) {
                    seeded.add(w.key)
                }
            }
            val needsWork = wants.any { needsWorkerLocked(it) }
            if (needsWork && !workerScheduled) {
                workerScheduled = true
                scheduleWorker = true
            } else if (!needsWork && !workerScheduled) {
                settleNow = true
            }
            (lock as Object).notifyAll()
            t
        }
        if (removals.isNotEmpty() || updates.isNotEmpty()) {
            val removeSnap = removals.toSet()
            val updateSnap = updates.toMap()
            StoresState.post {
                val applyRemove = ArrayList<String>()
                val applyUpdate = HashMap<String, Int>()
                synchronized(lock) {
                    for (k in removeSnap) if (published[k] == null) applyRemove += k
                    for ((k, entry) in updateSnap) if (published[k] == entry) applyUpdate[k] = entry.main
                }
                for (k in applyRemove) mainStory.remove(k)
                mainStory.putAll(applyUpdate)
                if (applyRemove.isNotEmpty()) {
                    synchronized(lock) {
                        for (k in applyRemove) if (pendingRemoval[k] == token) pendingRemoval.remove(k)
                    }
                }
            }
        }
        if (settleNow) {
            StoresState.post { if (token > settled) settled = token }
        } else if (scheduleWorker) {
            val app = context.applicationContext
            worker.execute { drain(app) }
        }
        return token
    }

    fun release(token: Int) {
        synchronized(lock) {
            if (token == generation) {
                demanded.clear()
                (lock as Object).notifyAll()
            }
        }
    }

    private fun waitOutageBackoff(delayMs: Long, round: Int) {
        if (delayMs <= 0L) return
        val deadline = System.currentTimeMillis() + delayMs
        synchronized(lock) {
            while (demanded.isNotEmpty() && generation == round) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                runCatching { (lock as Object).wait(remaining) }
            }
        }
    }

    private fun needsWorkerLocked(w: Want): Boolean {
        val prev = published[w.key]
        val peek = peekLookup(w.title)
        if (prev == null) {
            // Directly seeded entries (e.g. Compose previews) stay known unless a real memory hit disagrees.
            return w.key !in seeded || peek != null
        }
        if (prev.title != w.title) return true
        return when (peek) {
            is Lookup.Found -> peek.value.main.coerceAtLeast(0) != prev.main
            else -> true
        }
    }

    private fun drain(context: Context) {
        var roundGen = 0
        var roundDemanded: Map<String, String> = emptyMap()
        val checkedInRound = HashSet<String>()
        try {
            while (true) {
                val batch = synchronized(lock) {
                    if (generation != roundGen) {
                        roundGen = generation
                        checkedInRound.clear()
                    }
                    roundDemanded = demanded.mapValues { it.value.title }
                    val todo = demanded.values.filter { it.key !in checkedInRound && needsWorkerLocked(it) }
                    if (todo.isEmpty()) {
                        workerScheduled = false
                        val doneToken = roundGen
                        StoresState.post { if (doneToken > settled) settled = doneToken }
                        return
                    }
                    todo
                }

                val found = HashMap<String, Published>()
                val later = ArrayList<Want>()
                for (w in batch) {
                    val active = synchronized(lock) { demanded[w.key]?.title == w.title }
                    if (!active) continue
                    when (val c = cachedLookup(context, w.title)) {
                        is Lookup.Found -> {
                            val main = c.value.main.coerceAtLeast(0)
                            synchronized(lock) {
                                checkedInRound.add(w.key)
                                if (demanded[w.key]?.title == w.title) {
                                    val prev = published[w.key]
                                    val entry = Published(w.title, main)
                                    published[w.key] = entry
                                    seeded.remove(w.key)
                                    pendingRemoval.remove(w.key)
                                    failed.remove(w.key)
                                    if (prev == null || prev.title != w.title || prev.main != main) found[w.key] = entry
                                }
                            }
                        }
                        Lookup.None -> {
                            synchronized(lock) {
                                checkedInRound.add(w.key)
                                if (demanded[w.key]?.title == w.title) {
                                    val prev = published[w.key]
                                    val entry = Published(w.title, 0)
                                    published[w.key] = entry
                                    seeded.remove(w.key)
                                    pendingRemoval.remove(w.key)
                                    failed.remove(w.key)
                                    if (prev == null || prev.title != w.title || prev.main != 0) found[w.key] = entry
                                }
                            }
                        }
                        else -> later += w
                    }
                }
                publish(found)
                found.clear()

                val ordered = synchronized(lock) {
                    later.filter { it.key !in failed } + later.filter { it.key in failed }
                }
                var consecutiveFailures = 0
                var outageBackoffMs = 0L
                var pendingBackoffMs = 0L
                var aborted = false
                for (w in ordered) {
                    val active = synchronized(lock) { demanded[w.key]?.title == w.title }
                    if (!active) continue
                    if (pendingBackoffMs > 0L) {
                        val waitMs = pendingBackoffMs
                        pendingBackoffMs = 0L
                        backoffWait(waitMs, roundGen)
                        val state = synchronized(lock) {
                            when {
                                generation != roundGen -> -1
                                demanded[w.key]?.title == w.title -> 1
                                else -> 0
                            }
                        }
                        if (state < 0) break
                        if (state == 0) continue
                    }
                    val hltb = runCatching { fetchLookup(context, w.title) }
                        .onFailure { Log.w(TAG, "story time lookup failed", it) }
                        .getOrNull()
                    val resolved: Int? = when {
                        hltb != null -> hltb.main.coerceAtLeast(0)
                        cachedLookup(context, w.title) == Lookup.None -> 0
                        else -> null
                    }
                    synchronized(lock) {
                        checkedInRound.add(w.key)
                        if (resolved != null) {
                            consecutiveFailures = 0
                            outageBackoffMs = 0L
                            pendingBackoffMs = 0L
                            failed.remove(w.key)
                            if (demanded[w.key]?.title == w.title) {
                                val entry = Published(w.title, resolved)
                                published[w.key] = entry
                                seeded.remove(w.key)
                                pendingRemoval.remove(w.key)
                                found[w.key] = entry
                            }
                        } else {
                            failed.add(w.key)
                            consecutiveFailures++
                            if (consecutiveFailures < MAX_CONSECUTIVE_FAILURES) {
                                outageBackoffMs = (outageBackoffMs * 2).coerceIn(OUTAGE_BACKOFF_INITIAL_MS, OUTAGE_BACKOFF_MAX_MS)
                                pendingBackoffMs = outageBackoffMs
                            }
                        }
                    }
                    if (found.size >= PUBLISH_EVERY) {
                        publish(found)
                        found.clear()
                    }
                    if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                        aborted = true
                        break
                    }
                }
                publish(found)
                synchronized(lock) {
                    if (aborted) {
                        val hasNewDemand = demanded.any { (k, w) -> roundDemanded[k] != w.title }
                        if (!hasNewDemand) {
                            workerScheduled = false
                            val doneToken = generation
                            StoresState.post { if (doneToken > settled) settled = doneToken }
                            return
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "story time drain failed", t)
            synchronized(lock) {
                workerScheduled = false
                val doneToken = generation
                StoresState.post { if (doneToken > settled) settled = doneToken }
            }
        }
    }

    private fun publish(found: Map<String, Published>) {
        if (found.isEmpty()) return
        val snapshot = found.toMap()
        StoresState.post {
            val current = HashMap<String, Int>()
            synchronized(lock) {
                for ((k, entry) in snapshot) {
                    if (published[k] == entry) current[k] = entry.main
                }
            }
            if (current.isNotEmpty()) mainStory.putAll(current)
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            published.clear()
            pendingRemoval.clear()
            seeded.clear()
            demanded.clear()
            failed.clear()
            generation = 0
            workerScheduled = false
        }
        mainStory.clear()
        settled = 0
        peekLookup = GameFacts::peekHltb
        cachedLookup = GameFacts::cachedHltb
        fetchLookup = GameFacts::hltb
        backoffWait = ::waitOutageBackoff
    }
}
