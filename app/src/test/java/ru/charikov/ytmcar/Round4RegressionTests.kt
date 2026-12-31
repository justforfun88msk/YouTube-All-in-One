package ru.charikov.ytmcar

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.charikov.ytmcar.vless.VlessProfile
import ru.charikov.ytmcar.vless.XrayManager
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class Round4RegressionTests {

    private val registered = mutableListOf<() -> Unit>()

    private fun listen(l: () -> Unit): () -> Unit {
        XrayManager.addUnexpectedExitListener(l)
        registered.add(l)
        return l
    }

    @After
    fun tearDown() {
        registered.forEach { XrayManager.removeUnexpectedExitListener(it) }
        registered.clear()
        XrayManager.onUnexpectedExit = null
        XrayManager.stop(silent = true)
    }

    private fun setField(name: String, value: Any?) {
        val f = XrayManager::class.java.getDeclaredField(name)
        f.isAccessible = true
        f.set(XrayManager, value)
    }

    private fun exitedProcess(code: Int): Process {
        val p = ProcessBuilder("sh", "-c", "exit " + code).redirectErrorStream(true).start()
        assertTrue("child should exit", p.waitFor(5, TimeUnit.SECONDS))
        assertFalse(p.isAlive)
        return p
    }

    /** Installs an exited child as the currently running VPN process and fires its unexpected exit. */
    private fun fireUnexpectedExit(code: Int = 137) {
        val dir = Files.createTempDirectory("r4-xray-exit").toFile()
        val proc = exitedProcess(code)
        try {
            setField("process", proc)
            setField("filesDirRef", dir)
            setField(
                "activeProfile",
                VlessProfile(
                    id = "r4", name = "r4", address = "127.0.0.1", port = 443,
                    uuid = "00000000-0000-0000-0000-000000000000", security = "none", network = "tcp"
                )
            )
            setField("isRunning", true)
            XrayManager.handleProcessExit(proc, code)
            assertFalse(XrayManager.isRunning)
        } finally {
            dir.deleteRecursively()
            proc.destroyForcibly()
        }
    }

    private fun src(rel: String): String {
        val candidates = listOf("src/main/java/ru/charikov/ytmcar/" + rel, "app/src/main/java/ru/charikov/ytmcar/" + rel)
        return candidates.map { File(it) }.first { it.exists() }.readText()
    }

    private fun bodyOf(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("missing " + signature, start >= 0)
        val open = source.indexOf('{', start)
        var depth = 0
        for (i in open until source.length) {
            if (source[i] == '{') depth++
            if (source[i] == '}') {
                depth--
                if (depth == 0) return source.substring(open, i + 1)
            }
        }
        return source.substring(open)
    }

    // ---------- R4-F1: independent unexpected-exit listeners ----------

    @Test
    fun r4f1_multipleListenersFireEvenWhenActivityCallbackIsCleared() {
        val service = AtomicInteger()
        val other = AtomicInteger()
        listen { service.incrementAndGet() }
        listen { other.incrementAndGet() }
        // MainActivity.onDestroy() clears its own callback; listeners must still be notified.
        XrayManager.onUnexpectedExit = null

        fireUnexpectedExit()

        assertEquals(1, service.get())
        assertEquals(1, other.get())
    }

    @Test
    fun r4f1_legacyCallbackAndListenersAllFire() {
        val legacy = AtomicInteger()
        val a = AtomicInteger()
        val b = AtomicInteger()
        XrayManager.onUnexpectedExit = { legacy.incrementAndGet() }
        listen { a.incrementAndGet() }
        listen { b.incrementAndGet() }

        fireUnexpectedExit()

        assertEquals(1, legacy.get())
        assertEquals(1, a.get())
        assertEquals(1, b.get())
    }

    @Test
    fun r4f1_throwingListenerDoesNotPreventOtherListeners() {
        val service = AtomicInteger()
        listen { throw IllegalStateException("boom") }
        listen { service.incrementAndGet() }
        XrayManager.onUnexpectedExit = { throw RuntimeException("activity boom") }

        fireUnexpectedExit()

        assertEquals("SystemVpnService-like listener must still fire", 1, service.get())
    }

    @Test
    fun r4f1_throwingLegacyCallbackDoesNotPreventListeners() {
        val service = AtomicInteger()
        XrayManager.onUnexpectedExit = { throw RuntimeException("activity boom") }
        listen { service.incrementAndGet() }

        fireUnexpectedExit()

        assertEquals(1, service.get())
    }

    @Test
    fun r4f1_removedListenerIsNotNotifiedAgain() {
        val calls = AtomicInteger()
        val kept = AtomicInteger()
        val l = listen { calls.incrementAndGet() }
        listen { kept.incrementAndGet() }

        fireUnexpectedExit()
        assertEquals(1, calls.get())

        XrayManager.removeUnexpectedExitListener(l)
        fireUnexpectedExit()

        assertEquals("removed listener must not be called again", 1, calls.get())
        assertEquals(2, kept.get())
    }

    @Test
    fun r4f1_deliberateStopDoesNotNotifyListeners() {
        val calls = AtomicInteger()
        listen { calls.incrementAndGet() }
        val dir = Files.createTempDirectory("r4-xray-stop").toFile()
        val proc = exitedProcess(0)
        try {
            setField("process", proc)
            setField("filesDirRef", dir)
            setField("isRunning", true)
            XrayManager.stop(silent = true)
            XrayManager.handleProcessExit(proc, 0)
            assertEquals(0, calls.get())
        } finally {
            dir.deleteRecursively()
            proc.destroyForcibly()
        }
    }

    @Test
    fun r4f1_systemVpnServiceRegistersAndUnregistersItsOwnListener() {
        val svc = src("vless/SystemVpnService.kt")
        val startTunnel = bodyOf(svc, "private fun startTunnel()")
        val stopTunnel = bodyOf(svc, "private fun stopTunnel()")
        val onDestroy = bodyOf(svc, "override fun onDestroy()")

        assertTrue(
            "SystemVpnService must register its XrayManager exit listener after the TUN starts",
            startTunnel.contains("registerXrayExitListener()") || startTunnel.contains("XrayManager.addUnexpectedExitListener(")
        )
        assertTrue(
            "stopTunnel must unregister the service's exit listener",
            stopTunnel.contains("unregisterXrayExitListener()") || stopTunnel.contains("XrayManager.removeUnexpectedExitListener(")
        )
        assertTrue(
            "onDestroy must unregister the service's exit listener",
            onDestroy.contains("unregisterXrayExitListener()") || onDestroy.contains("XrayManager.removeUnexpectedExitListener(") ||
                onDestroy.contains("stopTunnel()")
        )
        // The listener itself must tear the TUN down directly.
        val listenerDecl = svc.substring(svc.indexOf("xrayExitListener"))
        assertTrue(listenerDecl.contains("shutdownService()"))
        assertTrue(svc.contains("XrayManager.addUnexpectedExitListener(xrayExitListener)"))
        assertTrue(svc.contains("XrayManager.removeUnexpectedExitListener(xrayExitListener)"))
    }

    @Test
    fun r4f1_mainActivityUiCallbackStaysGuardedAndDoesNotOwnServiceTeardown() {
        val main = src("MainActivity.kt")
        // Round 3 contract preserved.
        assertTrue(main.contains("XrayManager.onUnexpectedExit = {"))
        assertTrue(main.contains("XrayManager.onUnexpectedExit = null"))
        assertTrue(main.contains("if (isDestroyed || isFinishing) return@runOnUiThread"))
    }
}
