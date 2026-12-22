package light.rift.utils

import light.rift.bg.NotificationLogic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.UnknownHostException
import java.util.Properties

/**
 * Pins the pure decisions extracted from the service-skeleton leaves
 * (de-NekoBox stage 3, batch 282): subnet math, crash-report
 * formatting/redaction, default-network tracking and notification
 * decisions. These are the exact behaviours the previous
 * implementations had, quirks included.
 */
class ServiceLeavesLogicTest {

    // ---- SubnetMath ----

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun subnet_prefixBounds() {
        assertTrue(SubnetMath.isValidPrefix(4, 0))
        assertTrue(SubnetMath.isValidPrefix(4, 32))
        assertFalse(SubnetMath.isValidPrefix(4, 33))
        assertFalse(SubnetMath.isValidPrefix(4, -1))
        assertTrue(SubnetMath.isValidPrefix(16, 128))
        assertFalse(SubnetMath.isValidPrefix(16, 129))
    }

    @Test
    fun subnet_format_hostRouteBare() {
        assertEquals("10.0.0.1", SubnetMath.format("10.0.0.1", 4, 32))
        assertEquals("10.0.0.0/24", SubnetMath.format("10.0.0.0", 4, 24))
        assertEquals("::1", SubnetMath.format("::1", 16, 128))
        assertEquals("fd00::/8", SubnetMath.format("fd00::", 16, 8))
    }

    @Test
    fun subnet_matches_fullAndPartialBytes() {
        val net = bytes(192, 168, 1, 0)
        assertTrue(SubnetMath.matches(net, 24, bytes(192, 168, 1, 55)))
        assertFalse(SubnetMath.matches(net, 24, bytes(192, 168, 2, 55)))
        // /25: top bit of last byte decides
        assertTrue(SubnetMath.matches(bytes(10, 0, 0, 128), 25, bytes(10, 0, 0, 200)))
        assertFalse(SubnetMath.matches(bytes(10, 0, 0, 128), 25, bytes(10, 0, 0, 100)))
        // /0 matches everything in family, nothing across families
        assertTrue(SubnetMath.matches(net, 0, bytes(1, 2, 3, 4)))
        assertFalse(SubnetMath.matches(net, 0, ByteArray(16)))
        // host route is exact
        assertTrue(SubnetMath.matches(net, 32, bytes(192, 168, 1, 0)))
        assertFalse(SubnetMath.matches(net, 32, bytes(192, 168, 1, 1)))
        // Non-canonical network address (host bits set): both sides
        // are masked, i.e. plain CIDR semantics. The previous
        // implementation masked only the candidate and returned
        // false here; matches() had no callers, so this is a
        // deliberate correction, pinned so it stays deliberate.
        assertTrue(SubnetMath.matches(bytes(10, 0, 0, 129), 25, bytes(10, 0, 0, 200)))
    }

    @Test
    fun subnet_compare_familyThenUnsignedThenPrefix() {
        assertTrue(SubnetMath.compare(bytes(255, 0, 0, 0), 8, ByteArray(16), 8) < 0)
        // unsigned: 200.x sorts after 100.x despite signed byte order
        assertTrue(SubnetMath.compare(bytes(200, 0, 0, 0), 8, bytes(100, 0, 0, 0), 8) > 0)
        assertTrue(SubnetMath.compare(bytes(10, 0, 0, 0), 8, bytes(10, 0, 0, 0), 16) < 0)
        assertEquals(0, SubnetMath.compare(bytes(10, 0, 0, 0), 8, bytes(10, 0, 0, 0), 8))
    }

    @Test
    fun subnet_immutable_signedByteOrder() {
        // Immutable ordering is signed-byte (historical), unlike Subnet's.
        assertTrue(SubnetMath.compareSignedBytes(bytes(200, 0), bytes(100, 0)) < 0)
        assertEquals(0, SubnetMath.compareSignedBytes(bytes(1, 2), bytes(1, 2)))
        try {
            SubnetMath.compareSignedBytes(bytes(1), bytes(1, 2))
            fail("family mismatch must throw")
        } catch (_: IllegalStateException) {
        }
    }

    // ---- CrashReport ----

    @Test
    fun crash_sensitiveKeys_namedAndSubstring() {
        assertTrue(CrashReport.isSensitiveSettingKey("mixedInboundPass"))
        assertTrue(CrashReport.isSensitiveSettingKey("clashApiSecret"))
        assertTrue(CrashReport.isSensitiveSettingKey("globalCustomConfig"))
        assertTrue(CrashReport.isSensitiveSettingKey("routeQueryHistoryJson"))
        assertTrue(CrashReport.isSensitiveSettingKey("webdavPasswordEncrypted"))
        assertTrue(CrashReport.isSensitiveSettingKey("someTokenValue"))
        assertFalse(CrashReport.isSensitiveSettingKey("routeMode"))
        assertFalse(CrashReport.isSensitiveSettingKey("mixedInboundPort"))
    }

    @Test
    fun crash_formatThrowable_messageCauseNative() {
        val cause = IllegalStateException("root")
        val error = RuntimeException("boom", cause)
        val text = CrashReport.formatThrowable(error)
        assertTrue(text.startsWith("java.lang.RuntimeException: boom\n    at "))
        assertTrue("\n\nCaused by: java.lang.IllegalStateException: root\n" in text)
        val bare = CrashReport.formatThrowable(RuntimeException())
        assertTrue(bare.startsWith("java.lang.RuntimeException\n"))
    }

    @Test
    fun crash_parseGetpropLine() {
        assertEquals("ro.debuggable" to "0", CrashReport.parseGetpropLine("[ro.debuggable]: [0]"))
        assertEquals("k" to "a]: [b", CrashReport.parseGetpropLine("[k]: [a]: [b]"))
        assertNull(CrashReport.parseGetpropLine("[k]: []"))
        assertNull(CrashReport.parseGetpropLine("[]: [v]"))
        assertNull(CrashReport.parseGetpropLine("k: v"))
        assertNull(CrashReport.parseGetpropLine("[k]: [v] trailing"))
    }

    @Test
    fun crash_header_layoutAndRedactionCount() {
        val props = Properties().apply { setProperty("ro.debuggable", "0") }
        val header = CrashReport.header(
            versionName = "0.2.40", versionCode = 1310, timestampUtc = "2026-12-22 00:00:00.000 UTC",
            osVersion = "6.1", sdkInt = 35, codename = "REL", release = "15",
            buildId = "BP1A", display = "BP1A.1", incremental = "123",
            systemProperties = props, type = "user", tags = "release-keys",
            manufacturer = "Xiaomi", brand = "Xiaomi", model = "2410",
            product = "p", board = "b", hardware = "qcom", device = "d",
            supportedAbis = listOf("arm64-v8a", ""),
            settings = Result.success(
                listOf("routeMode" to "0", "webdavPasswordEncrypted" to "cipher", "mixedInboundPass" to "pw")
            ),
        )
        assertTrue(header.startsWith("Rift for Android 0.2.40 (1310)\nDate: "))
        assertTrue("\nRELEASE: 15\n" in header)
        assertTrue("\nIS_DEBUGGABLE: 0\n" in header)
        assertTrue("\nIS_EMULATOR: null\n" in header)
        assertTrue("\nSUPPORTED_ABIS: arm64-v8a\n" in header)
        assertTrue("Settings: \n\nrouteMode: 0\n[2 sensitive setting(s) omitted]\n\n" in header)
        assertFalse("cipher" in header)
        assertFalse("pw" in header)
    }

    @Test
    fun crash_header_settingsFailure() {
        val header = CrashReport.header(
            versionName = "v", versionCode = 1, timestampUtc = "t", osVersion = null,
            sdkInt = 1, codename = "UpsideDownCake", release = "14", buildId = "i",
            display = "d", incremental = "n", systemProperties = Properties(),
            type = "user", tags = "t", manufacturer = "m", brand = "b", model = "mo",
            product = "p", board = "bo", hardware = "h", device = "de",
            supportedAbis = emptyList(),
            settings = Result.failure(IllegalStateException("db gone")),
        )
        assertTrue("\nCODENAME: UpsideDownCake\n" in header)
        assertTrue("Settings: \nExport settings failed: java.lang.IllegalStateException: db gone" in header)
    }

    // ---- DefaultNetworkTracker ----

    private class Harness {
        var registers = 0
        var unregisters = 0
        val errors = mutableListOf<Exception>()
        val tracker = DefaultNetworkTracker<String>(
            register = { registers++ },
            unregister = { unregisters++ },
            onListenerError = { errors += it },
        )
    }

    @Test
    fun tracker_firstListenerRegisters_lastUnregisters() {
        val h = Harness()
        h.tracker.start("a") {}
        h.tracker.start("b") {}
        assertEquals(1, h.registers)
        h.tracker.stop("a")
        assertEquals(0, h.unregisters)
        h.tracker.stop("b")
        assertEquals(1, h.unregisters)
        h.tracker.stop("b") // already gone: no double unregister
        assertEquals(1, h.unregisters)
    }

    @Test
    fun tracker_joiningListenerToldCurrent_putNotifiesAll() {
        val h = Harness()
        val seen = mutableListOf<String?>()
        h.tracker.start("a") { seen += it }
        assertTrue(seen.isEmpty())
        h.tracker.put("wifi")
        assertEquals(listOf("wifi"), seen)
        val late = mutableListOf<String?>()
        h.tracker.start("b") { late += it }
        assertEquals(listOf("wifi"), late)
    }

    @Test
    fun tracker_get_parkedUntilPut_thenImmediate() {
        val h = Harness()
        h.tracker.start("a") {}
        val parked = CompletableDeferred<String>()
        h.tracker.get(parked)
        assertFalse(parked.isCompleted)
        h.tracker.put("cell")
        assertEquals("cell", parkedValue(parked))
        val immediate = CompletableDeferred<String>()
        h.tracker.get(immediate)
        assertEquals("cell", parkedValue(immediate))
    }

    @Test
    fun tracker_get_withoutListeners_failsOnlyThatRequest() {
        val h = Harness()
        val request = CompletableDeferred<String>()
        h.tracker.get(request)
        assertTrue(request.getCompletionExceptionOrNull() is UnknownHostException)
        // Tracker still usable afterwards.
        h.tracker.start("a") {}
        h.tracker.put("wifi")
        val ok = CompletableDeferred<String>()
        h.tracker.get(ok)
        assertEquals("wifi", parkedValue(ok))
    }

    @Test
    fun tracker_updateAndLost_onlyForCurrent() {
        val h = Harness()
        val seen = mutableListOf<String?>()
        h.tracker.start("a") { seen += it }
        h.tracker.put("wifi")
        h.tracker.update("cell") // not current: silent
        h.tracker.lost("cell") // not current: silent, wifi kept
        assertEquals(listOf("wifi"), seen)
        h.tracker.update("wifi")
        assertEquals(listOf("wifi", "wifi"), seen)
        h.tracker.lost("wifi")
        assertEquals(listOf("wifi", "wifi", null), seen)
        val parked = CompletableDeferred<String>()
        h.tracker.get(parked)
        assertFalse(parked.isCompleted)
    }

    @Test
    fun tracker_throwingListener_reportedAndSkipped() {
        val h = Harness()
        val seen = mutableListOf<String?>()
        h.tracker.start("bad") { throw IllegalStateException("listener boom") }
        h.tracker.start("good") { seen += it }
        h.tracker.put("wifi")
        assertEquals(listOf("wifi"), seen)
        assertEquals(1, h.errors.size)
    }

    @Test
    fun tracker_lastStopForgetsNetwork() {
        val h = Harness()
        h.tracker.start("a") {}
        h.tracker.put("wifi")
        h.tracker.stop("a")
        val seen = mutableListOf<String?>()
        h.tracker.start("b") { seen += it }
        assertTrue(seen.isEmpty()) // stale network not replayed
    }

    private fun parkedValue(deferred: CompletableDeferred<String>): String {
        check(deferred.isCompleted && deferred.getCompletionExceptionOrNull() == null)
        return runBlocking { deferred.await() }
    }

    // ---- NotificationLogic ----

    @Test
    fun notification_titleAndRouteCycle() {
        assertEquals("node", NotificationLogic.composeTitle(null, "node"))
        assertEquals("[group] node", NotificationLogic.composeTitle("group", "node"))
        assertEquals(1, NotificationLogic.nextRouteMode(0))
        assertEquals(2, NotificationLogic.nextRouteMode(1))
        assertEquals(0, NotificationLogic.nextRouteMode(2))
        assertEquals(1, NotificationLogic.nextRouteMode(99))
    }

    @Test
    fun notification_screenListen_onlyWhenConnected() {
        assertTrue(NotificationLogic.listenForSpeed(connected = true, screenOn = true, previous = false))
        assertFalse(NotificationLogic.listenForSpeed(connected = true, screenOn = false, previous = true))
        assertTrue(NotificationLogic.listenForSpeed(connected = false, screenOn = false, previous = true))
        assertFalse(NotificationLogic.listenForSpeed(connected = false, screenOn = true, previous = false))
    }

    @Test
    fun notification_actionSpecs_orderAndIdentity() {
        val specs = NotificationLogic.actionSpecs
        assertEquals(
            listOf(
                NotificationLogic.ActionKind.Stop,
                NotificationLogic.ActionKind.Switch,
                NotificationLogic.ActionKind.ResetConnections,
                NotificationLogic.ActionKind.CycleRoute,
            ),
            specs.map { it.kind }
        )
        assertEquals(listOf(0, 0, 0, 1), specs.map { it.requestCode })
        assertEquals(listOf(true, false, false, true), specs.map { it.packageScoped })
    }
}
