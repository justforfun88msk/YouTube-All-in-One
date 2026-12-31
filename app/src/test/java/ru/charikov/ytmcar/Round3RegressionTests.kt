package ru.charikov.ytmcar

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.charikov.ytmcar.vless.VlessProfile
import ru.charikov.ytmcar.vless.VpnLogBuffer
import ru.charikov.ytmcar.vless.XrayManager
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class Round3RegressionTests {

    @After
    fun tearDown() {
        XrayManager.onUnexpectedExit = null
        XrayManager.stop(silent = true)
    }

    private fun profile(name: String = "test") = VlessProfile(
        id = name,
        name = name,
        address = "127.0.0.1",
        port = 443,
        uuid = "00000000-0000-0000-0000-000000000000",
        security = "none",
        network = "tcp"
    )

    private fun setField(name: String, value: Any?) {
        val f = XrayManager::class.java.getDeclaredField(name)
        f.isAccessible = true
        f.set(XrayManager, value)
    }

    private fun installRunning(proc: Process, dir: File, prof: VlessProfile = profile()) {
        setField("process", proc)
        setField("filesDirRef", dir)
        setField("activeProfile", prof)
        setField("isRunning", true)
    }

    private fun currentProcess(): Process? {
        val f = XrayManager::class.java.getDeclaredField("process")
        f.isAccessible = true
        return f.get(XrayManager) as Process?
    }

    private fun exitedProcess(code: Int): Process {
        val p = ProcessBuilder("sh", "-c", "exit " + code).redirectErrorStream(true).start()
        assertTrue("child should exit", p.waitFor(5, TimeUnit.SECONDS))
        assertFalse(p.isAlive)
        return p
    }

    private fun sleepingProcess(): Process {
        val p = ProcessBuilder("sh", "-c", "sleep 30").redirectErrorStream(true).start()
        assertTrue(p.isAlive)
        return p
    }

    private fun configDir(): File {
        val dir = Files.createTempDirectory("r3-xray-exit").toFile()
        File(dir, "awg_active.conf").writeText("PrivateKey = SECRET")
        File(dir, "xray_active.json").writeText("{\"id\":\"secret\"}")
        return dir
    }

    @Test
    fun r3f1_unexpectedExitOfCurrentProcessClearsStateDeletesConfigsAndNotifies() {
        val dir = configDir()
        val proc = exitedProcess(7)
        val calls = AtomicInteger()
        try {
            installRunning(proc, dir)
            XrayManager.onUnexpectedExit = { calls.incrementAndGet() }
            VpnLogBuffer.clear()

            XrayManager.handleProcessExit(proc, 7)

            assertFalse("isRunning must become false after unexpected native exit", XrayManager.isRunning)
            assertNull(XrayManager.activeProfile)
            assertNull(currentProcess())
            assertFalse(File(dir, "awg_active.conf").exists())
            assertFalse(File(dir, "xray_active.json").exists())
            assertEquals(1, calls.get())
            assertTrue(
                VpnLogBuffer.snapshot().any { it.contains("VPN процесс завершился неожиданно (код 7)") }
            )
        } finally {
            dir.deleteRecursively()
            proc.destroyForcibly()
        }
    }

    @Test
    fun r3f1_staleExitAfterStopDoesNotNotify() {
        val dir = configDir()
        val proc = exitedProcess(9)
        val calls = AtomicInteger()
        try {
            installRunning(proc, dir)
            XrayManager.onUnexpectedExit = { calls.incrementAndGet() }
            XrayManager.stop(silent = true)
            // stop() already deleted configs; recreate them to prove a stale exit does not touch state
            File(dir, "awg_active.conf").writeText("keep")
            File(dir, "xray_active.json").writeText("keep")
            setField("filesDirRef", dir)

            XrayManager.handleProcessExit(proc, 9)

            assertFalse(XrayManager.isRunning)
            assertNull(currentProcess())
            assertEquals(0, calls.get())
            assertTrue(File(dir, "awg_active.conf").exists())
            assertTrue(File(dir, "xray_active.json").exists())
        } finally {
            dir.deleteRecursively()
            proc.destroyForcibly()
        }
    }

    @Test
    fun r3f1_staleExitDoesNotResetNewerRunningProcess() {
        val dir = configDir()
        val oldProc = exitedProcess(3)
        val newer = sleepingProcess()
        val calls = AtomicInteger()
        val newerProfile = profile("newer")
        try {
            installRunning(newer, dir, newerProfile)
            XrayManager.onUnexpectedExit = { calls.incrementAndGet() }

            XrayManager.handleProcessExit(oldProc, 3)

            assertTrue("newer process must stay marked running", XrayManager.isRunning)
            assertEquals(newerProfile, XrayManager.activeProfile)
            assertTrue(currentProcess() === newer)
            assertEquals(0, calls.get())
            assertTrue(File(dir, "awg_active.conf").exists())
            assertTrue(File(dir, "xray_active.json").exists())
        } finally {
            newer.destroyForcibly()
            oldProc.destroyForcibly()
            dir.deleteRecursively()
        }
    }

    @Test
    fun r3f1_exitBeforeSuccessfulStartDoesNotNotifyButPreventsPublishingDeadProcess() {
        val dir = configDir()
        val proc = exitedProcess(1)
        val calls = AtomicInteger()
        try {
            setField("process", proc)
            setField("filesDirRef", dir)
            setField("activeProfile", null)
            setField("isRunning", false)
            XrayManager.onUnexpectedExit = { calls.incrementAndGet() }

            XrayManager.handleProcessExit(proc, 1)

            assertFalse(XrayManager.isRunning)
            assertNull(currentProcess())
            assertEquals(0, calls.get())
            assertFalse(File(dir, "xray_active.json").exists())
        } finally {
            dir.deleteRecursively()
            proc.destroyForcibly()
        }
    }

    @Test
    fun r3f1_mainActivityStopsSystemTunnelOnUnexpectedExit() {
        val candidates = listOf(
            "src/main/java/ru/charikov/ytmcar/MainActivity.kt",
            "app/src/main/java/ru/charikov/ytmcar/MainActivity.kt"
        )
        val src = candidates.map { File(it) }.first { it.exists() }.readText()
        assertTrue(src.contains("XrayManager.onUnexpectedExit = {"))
        assertTrue(src.contains("stopSystemVpnTunnel()"))
        assertTrue(src.contains("XrayManager.onUnexpectedExit = null"))
        val xrayCandidates = listOf(
            "src/main/java/ru/charikov/ytmcar/vless/XrayManager.kt",
            "app/src/main/java/ru/charikov/ytmcar/vless/XrayManager.kt"
        )
        val xray = xrayCandidates.map { File(it) }.first { it.exists() }.readText()
        assertTrue(xray.contains("handleProcessExit(proc, code)"))
        assertTrue(xray.contains("finally"))
    }
}
