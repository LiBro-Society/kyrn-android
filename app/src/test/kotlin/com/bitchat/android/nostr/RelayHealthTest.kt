package com.bitchat.android.nostr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RelayHealthTest {

    private val testPool = listOf(
        "wss://relay-a.example",
        "wss://relay-b.example",
        "wss://relay-c.example",
        "wss://relay-d.example"
    )

    @Test
    fun `scoring rewards higher success rate and lower latency with smoothing`() {
        val health = RelayHealth(poolProvider = { testPool })

        health.recordResult("wss://relay-a.example", RelayHealth.ProbeResult.Success(200L), RelayHealth.Route.DIRECT, 1_000L)
        health.recordResult("wss://relay-b.example", RelayHealth.ProbeResult.Success(1_200L), RelayHealth.Route.DIRECT, 1_000L)
        health.recordResult("wss://relay-c.example", RelayHealth.ProbeResult.Failure, RelayHealth.Route.DIRECT, 1_000L)

        val fastScore = health.score("wss://relay-a.example", RelayHealth.Route.DIRECT)!!
        val slowScore = health.score("wss://relay-b.example", RelayHealth.Route.DIRECT)!!
        val failedScore = health.score("wss://relay-c.example", RelayHealth.Route.DIRECT)!!

        assertTrue("faster reliable relay must outscore slower one", fastScore > slowScore)
        assertTrue("working relay must outscore failed relay", slowScore > failedScore)
        assertEquals(0.0, failedScore, 1e-9)

        // Smoothing: one slow sample pulls latency up smoothly rather than replacing history
        health.recordResult("wss://relay-a.example", RelayHealth.ProbeResult.Success(2_000L), RelayHealth.Route.DIRECT, 400_000L)
        val smoothedLat = health.recordFor("wss://relay-a.example", RelayHealth.Route.DIRECT)!!.smoothedLatencyMs!!
        val expectedLat = RelayHealth.SCORE_SMOOTHING_ALPHA * 2_000.0 +
            (1.0 - RelayHealth.SCORE_SMOOTHING_ALPHA) * 200.0
        assertEquals(expectedLat, smoothedLat, 1e-6)

        // Smoothing: a single failure reduces a reliable relay's success rate gradually
        health.recordResult("wss://relay-b.example", RelayHealth.ProbeResult.Failure, RelayHealth.Route.DIRECT, 400_000L)
        val recB = health.recordFor("wss://relay-b.example", RelayHealth.Route.DIRECT)!!
        assertEquals(1.0 - RelayHealth.SCORE_SMOOTHING_ALPHA, recB.successRate, 1e-6)
        assertEquals(1, recB.consecutiveFailures)
        assertTrue("flaky relay score drops after failure", health.score("wss://relay-b.example", RelayHealth.Route.DIRECT)!! < slowScore)
    }

    @Test
    fun `falls back to the whole pool when fewer than two relays are still eligible`() {
        val health = RelayHealth(poolProvider = { testPool })
        var t = 1_000L
        repeat(RelayHealth.FAILURE_DROPOUT_THRESHOLD) {
            testPool.forEach { url -> health.recordResult(url, RelayHealth.ProbeResult.Failure, RelayHealth.Route.DIRECT, t) }
            t += 400_000L
        }
        val chosen = health.chooseRelays(testPool, route = RelayHealth.Route.DIRECT)
        assertEquals(testPool.size, chosen.size)
        assertTrue(chosen.containsAll(testPool))
    }

    @Test
    fun `direct and tor routes keep completely separate scores`() {
        val health = RelayHealth(poolProvider = { testPool })
        val url = "wss://relay-a.example"

        health.recordResult(url, RelayHealth.ProbeResult.Success(150L), RelayHealth.Route.DIRECT, 1_000L)
        assertNull(health.score(url, RelayHealth.Route.TOR))

        health.recordResult(url, RelayHealth.ProbeResult.Failure, RelayHealth.Route.TOR, 2_000L)
        health.recordResult(url, RelayHealth.ProbeResult.Failure, RelayHealth.Route.TOR, 400_000L)

        val directRec = health.recordFor(url, RelayHealth.Route.DIRECT)!!
        val torRec = health.recordFor(url, RelayHealth.Route.TOR)!!
        assertEquals(0, directRec.consecutiveFailures)
        assertEquals(1.0, directRec.successRate, 1e-9)
        assertEquals(2, torRec.consecutiveFailures)
        assertEquals(0.0, torRec.successRate, 1e-9)
        assertTrue(health.score(url, RelayHealth.Route.DIRECT)!! > 0.8)
        assertEquals(0.0, health.score(url, RelayHealth.Route.TOR)!!, 1e-9)
    }

    @Test
    fun `probe message parser recognizes EOSE and CLOSED for probe subscription only`() {
        assertEquals(RelayHealth.ProbeMessage.EOSE, RelayHealth.parseProbeMessage("""["EOSE","h"]"""))
        assertEquals(RelayHealth.ProbeMessage.OTHER, RelayHealth.parseProbeMessage("""["EOSE","other"]"""))
        assertEquals(RelayHealth.ProbeMessage.CLOSED, RelayHealth.parseProbeMessage("""["CLOSED","h","auth-required"]"""))
        assertEquals(RelayHealth.ProbeMessage.OTHER, RelayHealth.parseProbeMessage("""["EVENT","h",{"id":"1"}]"""))
        assertEquals(RelayHealth.ProbeMessage.OTHER, RelayHealth.parseProbeMessage("""["NOTICE","hi"]"""))
        assertEquals(RelayHealth.ProbeMessage.OTHER, RelayHealth.parseProbeMessage("not json"))
        assertEquals("""["REQ","h",{"kinds":[1],"limit":1}]""", RelayHealth.PROBE_REQ_JSON)
    }

    @Test
    fun `five minute per relay cooldown prevents repeated probes`() = runTest {
        var clock = 1_000_000L
        val probed = mutableListOf<String>()
        val health = RelayHealth(
            poolProvider = { testPool },
            routeProvider = { RelayHealth.Route.DIRECT },
            isRouteReady = { true },
            prober = { url, _ ->
                probed += url
                RelayHealth.ProbeResult.Success(250L)
            },
            nowMs = { clock },
            scope = backgroundScope
        )

        health.onNetworkChanged(true)
        health.onForeground()
        runCurrent()
        assertEquals(testPool.size, probed.size)

        // Network change and foreground re-entry 4m59s later must not probe again
        clock += RelayHealth.MIN_PROBE_INTERVAL_MS - 1_000L
        health.onNetworkChanged(true)
        health.onForeground()
        runCurrent()
        assertEquals(testPool.size, probed.size)

        // At 5m00s, probes are allowed again
        clock += 1_000L
        health.onNetworkChanged(true)
        runCurrent()
        assertEquals(testPool.size * 2, probed.size)

        health.onBackground()
    }

    @Test
    fun `never probes in background and stops periodic checks when backgrounded`() = runTest {
        var clock = 1_000_000L
        val probed = mutableListOf<String>()
        val health = RelayHealth(
            poolProvider = { testPool },
            routeProvider = { RelayHealth.Route.DIRECT },
            isRouteReady = { true },
            prober = { url, _ ->
                probed += url
                RelayHealth.ProbeResult.Success(200L)
            },
            nowMs = { clock },
            scope = backgroundScope
        )

        // Online in background: network change and manual trigger must do nothing
        health.onNetworkChanged(true)
        health.triggerCheck()
        runCurrent()
        assertEquals(0, probed.size)

        // Enter foreground -> runs immediately, then again after 15 minutes
        health.onForeground()
        runCurrent()
        assertEquals(testPool.size, probed.size)

        clock += RelayHealth.PERIODIC_CHECK_INTERVAL_MS
        advanceTimeBy(RelayHealth.PERIODIC_CHECK_INTERVAL_MS)
        runCurrent()
        assertEquals(testPool.size * 2, probed.size)

        // Move to background: even after an hour and network changes, zero probes run
        health.onBackground()
        clock += 60 * 60_000L
        advanceTimeBy(60 * 60_000L)
        health.onNetworkChanged(true)
        runCurrent()
        assertEquals(testPool.size * 2, probed.size)
    }

    @Test
    fun `never probes while offline and cancels in flight probes on disconnect`() = runTest {
        var clock = 1_000_000L
        var attempts = 0
        val gate = CompletableDeferred<RelayHealth.ProbeResult>()
        val health = RelayHealth(
            poolProvider = { listOf("wss://relay-a.example") },
            routeProvider = { RelayHealth.Route.DIRECT },
            isRouteReady = { true },
            prober = { _, _ ->
                attempts++
                gate.await()
            },
            nowMs = { clock },
            scope = backgroundScope
        )

        // Foreground while offline: must not probe
        health.onNetworkChanged(false)
        health.onForeground()
        runCurrent()
        assertEquals(0, attempts)

        // Periodic interval while offline: still must not probe
        clock += RelayHealth.PERIODIC_CHECK_INTERVAL_MS
        advanceTimeBy(RelayHealth.PERIODIC_CHECK_INTERVAL_MS)
        runCurrent()
        assertEquals(0, attempts)

        // Coming online starts a probe; going offline mid-probe cancels without recording a failure
        health.onNetworkChanged(true)
        runCurrent()
        assertEquals(1, attempts)

        health.onNetworkChanged(false)
        runCurrent()
        assertNull(health.recordFor("wss://relay-a.example", RelayHealth.Route.DIRECT))

        health.onBackground()
    }

    @Test
    fun `same network signal jitter does not retrigger while real network change does`() = runTest {
        var clock = 1_000_000L
        var probes = 0
        val health = RelayHealth(
            poolProvider = { listOf("wss://relay-a.example") },
            routeProvider = { RelayHealth.Route.DIRECT },
            isRouteReady = { true },
            prober = { _, _ ->
                probes++
                RelayHealth.ProbeResult.Success(180L)
            },
            nowMs = { clock },
            scope = backgroundScope
        )

        health.onNetworkStateChanged(online = true, networkSignature = "100:W")
        health.onForeground()
        runCurrent()
        assertEquals(1, probes)

        // After cooldown, same network signature does NOT trigger
        clock += RelayHealth.MIN_PROBE_INTERVAL_MS + 1_000L
        health.onNetworkStateChanged(online = true, networkSignature = "100:W")
        runCurrent()
        assertEquals(1, probes)

        // Switching to cellular (different signature) DOES trigger
        health.onNetworkStateChanged(online = true, networkSignature = "200:C")
        runCurrent()
        assertEquals(2, probes)

        health.onBackground()
    }

    @Test
    fun `unready tor route skips probing until tor finishes bootstrapping`() = runTest {
        var torReady = false
        var probes = 0
        val health = RelayHealth(
            poolProvider = { listOf("wss://relay-a.example") },
            routeProvider = { RelayHealth.Route.TOR },
            isRouteReady = { torReady },
            prober = { _, _ ->
                probes++
                RelayHealth.ProbeResult.Success(1_500L)
            },
            scope = backgroundScope
        )

        health.onNetworkChanged(true)
        health.onForeground()
        runCurrent()
        assertEquals(0, probes)

        torReady = true
        health.triggerCheck()
        runCurrent()
        assertEquals(1, probes)

        health.onBackground()
    }

    @Test
    fun `cold start uses all six relays until every pool relay has been checked`() {
        val pool = NostrRelayManager.defaultRelays()
        assertEquals(6, pool.size)
        val health = RelayHealth(poolProvider = { pool })

        // Before any check: returns all 6 pool relays
        assertFalse(health.hasCompletedInitialChecks(pool, RelayHealth.Route.DIRECT))
        assertEquals(pool, health.chooseRelays(pool, route = RelayHealth.Route.DIRECT))

        // After partial checks (5 of 6): still returns all 6
        pool.take(5).forEachIndexed { i, url ->
            health.recordResult(url, RelayHealth.ProbeResult.Success(200L + i * 100L), RelayHealth.Route.DIRECT, 1_000L)
        }
        assertFalse(health.hasCompletedInitialChecks(pool, RelayHealth.Route.DIRECT))
        assertEquals(6, health.chooseRelays(pool, route = RelayHealth.Route.DIRECT).size)

        // Once the 6th relay finishes its first check: narrows to the best 4 by score
        health.recordResult(pool[5], RelayHealth.ProbeResult.Success(50L), RelayHealth.Route.DIRECT, 1_000L)
        assertTrue(health.hasCompletedInitialChecks(pool, RelayHealth.Route.DIRECT))
        val chosen = health.chooseRelays(pool, route = RelayHealth.Route.DIRECT)
        assertEquals(listOf(pool[5], pool[0], pool[1], pool[2]), chosen)

        // Tor route is still in cold start independently
        assertFalse(health.hasCompletedInitialChecks(pool, RelayHealth.Route.TOR))
        assertEquals(pool, health.chooseRelays(pool, route = RelayHealth.Route.TOR))
    }

    @Test
    fun `three consecutive failures drop a relay out until a later check succeeds`() {
        val pool = NostrRelayManager.defaultRelays()
        val health = RelayHealth(poolProvider = { pool })

        // Establish initial scores for all 6 relays; pool[0] starts fastest
        val latencies = listOf(100L, 200L, 300L, 400L, 500L, 600L)
        pool.forEachIndexed { idx, url ->
            health.recordResult(url, RelayHealth.ProbeResult.Success(latencies[idx]), RelayHealth.Route.DIRECT, 1_000L)
        }
        assertEquals(listOf(pool[0], pool[1], pool[2], pool[3]), health.chooseRelays(pool, route = RelayHealth.Route.DIRECT))

        // Two failures in a row: still NOT dropped out
        health.recordResult(pool[0], RelayHealth.ProbeResult.Failure, RelayHealth.Route.DIRECT, 400_000L)
        health.recordResult(pool[0], RelayHealth.ProbeResult.Failure, RelayHealth.Route.DIRECT, 800_000L)
        assertFalse(health.isDroppedOut(pool[0], RelayHealth.Route.DIRECT))

        // Third consecutive failure: drops out and is excluded even when fewer than 4 remain
        health.recordResult(pool[0], RelayHealth.ProbeResult.Failure, RelayHealth.Route.DIRECT, 1_200_000L)
        assertTrue(health.isDroppedOut(pool[0], RelayHealth.Route.DIRECT))
        val chosenAfterDrop = health.chooseRelays(pool, route = RelayHealth.Route.DIRECT)
        assertFalse(pool[0] in chosenAfterDrop)
        assertEquals(listOf(pool[1], pool[2], pool[3], pool[4]), chosenAfterDrop)

        // Drop 3 more relays -> only 2 non-dropped relays remain, dropped ones are never padded back in
        for (i in 3..5) {
            repeat(3) { step ->
                health.recordResult(pool[i], RelayHealth.ProbeResult.Failure, RelayHealth.Route.DIRECT, 1_600_000L + step * 400_000L)
            }
        }
        assertEquals(listOf(pool[1], pool[2]), health.chooseRelays(pool, route = RelayHealth.Route.DIRECT))

        // Recovery: a single successful check clears the drop-out immediately
        health.recordResult(pool[0], RelayHealth.ProbeResult.Success(120L), RelayHealth.Route.DIRECT, 3_000_000L)
        assertFalse(health.isDroppedOut(pool[0], RelayHealth.Route.DIRECT))
        val chosenAfterRecovery = health.chooseRelays(pool, route = RelayHealth.Route.DIRECT)
        assertTrue(pool[0] in chosenAfterRecovery)
        assertEquals(listOf(pool[1], pool[2], pool[0]), chosenAfterRecovery)
    }

    @Test
    fun `persisted scores survive restart and handle corrupt json safely`() {
        val pool = NostrRelayManager.defaultRelays()
        val serializedByRoute = mutableMapOf<RelayHealth.Route, String>()
        val memoryStore = object : RelayHealth.RelayHealthStore {
            override fun load(route: RelayHealth.Route): Map<String, RelayHealth.RelayRecord> =
                serializedByRoute[route]?.let {
                    RelayHealth.SharedPreferencesRelayHealthStore.deserializeRecords(it)
                } ?: emptyMap()

            override fun save(route: RelayHealth.Route, records: Map<String, RelayHealth.RelayRecord>) {
                serializedByRoute[route] = RelayHealth.SharedPreferencesRelayHealthStore.serializeRecords(records.values)
            }

            override fun clear() {
                serializedByRoute.clear()
            }
        }

        val firstRun = RelayHealth(poolProvider = { pool }, initialStore = memoryStore)
        val latencies = listOf(800L, 120L, 500L, 180L, 900L, 220L)
        pool.forEachIndexed { idx, url ->
            firstRun.recordResult(url, RelayHealth.ProbeResult.Success(latencies[idx]), RelayHealth.Route.DIRECT, 500_000L)
        }
        repeat(3) { step ->
            firstRun.recordResult(pool[1], RelayHealth.ProbeResult.Failure, RelayHealth.Route.TOR, 500_000L + step * 400_000L)
        }

        // Fresh RelayHealth instance simulating a new app launch starts with saved best 4 immediately
        val secondRun = RelayHealth(poolProvider = { pool }, initialStore = memoryStore)
        assertTrue(secondRun.hasCompletedInitialChecks(pool, RelayHealth.Route.DIRECT))
        assertEquals(
            listOf(pool[1], pool[3], pool[5], pool[2]),
            secondRun.chooseRelays(pool, route = RelayHealth.Route.DIRECT)
        )
        assertEquals(500_000L, secondRun.recordFor(pool[1], RelayHealth.Route.DIRECT)?.lastCheckedAtMs)
        assertTrue(secondRun.isDroppedOut(pool[1], RelayHealth.Route.TOR))
        assertFalse(secondRun.isDroppedOut(pool[1], RelayHealth.Route.DIRECT))

        // Corrupt JSON never throws and degrades cleanly to empty state
        assertTrue(RelayHealth.SharedPreferencesRelayHealthStore.deserializeRecords("{bad json").isEmpty())
        assertTrue(RelayHealth.SharedPreferencesRelayHealthStore.deserializeRecords("""[{"url":"not-a-ws","sr":1.0}]""").isEmpty())
    }

    @Test
    fun `network restored listener fires on offline to online and network switch only`() = runTest {
        var notifications = 0
        val health = RelayHealth(
            poolProvider = { listOf("wss://relay-a.example") },
            routeProvider = { RelayHealth.Route.DIRECT },
            isRouteReady = { true },
            prober = { _, _ -> RelayHealth.ProbeResult.Success(150L) },
            nowMs = { 1_000_000L },
            scope = backgroundScope
        )
        val listener: () -> Unit = { notifications++ }
        health.addNetworkRestoredListener(listener)

        // Going offline must never fire network-restored
        health.onNetworkStateChanged(online = false, networkSignature = null)
        assertEquals(0, notifications)

        // Offline -> online fires even in background so relay manager cancels backoff immediately
        health.onNetworkStateChanged(online = true, networkSignature = "100:W")
        assertEquals(1, notifications)

        // Duplicate identical network signal must not re-fire
        health.onNetworkStateChanged(online = true, networkSignature = "100:W")
        assertEquals(1, notifications)

        // Switching to a different network fires
        health.onNetworkStateChanged(online = true, networkSignature = "200:C")
        assertEquals(2, notifications)

        // Removing listener stops further notifications
        health.removeNetworkRestoredListener(listener)
        health.onNetworkStateChanged(online = false, networkSignature = null)
        health.onNetworkStateChanged(online = true, networkSignature = "300:W")
        assertEquals(2, notifications)
    }
}
