package com.github.samg101developer.sppidea

import com.github.samg101developer.sppidea.diagnostics.SppCompilerDiagnostics
import com.github.samg101developer.sppidea.diagnostics.SppAnalysis
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.readLines
import kotlin.io.path.writeText

/**
 * A compile belongs to the service, not to whoever asked for it: asks made while it runs share it, and an asker that
 * gives up (a highlighting pass cancelled by typing) stops waiting without killing it, so its answer still lands.
 */
class SppAnalysisSharingTest : BasePlatformTestCase() {

    fun testConcurrentAsksShareOneCompile() {
        val root = Files.createTempDirectory("spp-share")
        root.resolve("spp.toml").writeText("[project]\nname = \"a\"\n")
        val runs = root.resolve("runs.log")
        val compiler = fakeCompiler(root, runs)

        val service = SppCompilerDiagnostics.getInstance(project)
        val asks = (1..3).map {
            ApplicationManager.getApplication().executeOnPooledThread<Any> { service.analyse(root, compiler.toString()) }
        }
        asks.forEach { it.get(30, TimeUnit.SECONDS) }

        assertEquals(listOf("run", "done"), runs.readLines())
    }

    fun testCancelledAskLeavesTheCompileRunning() {
        val root = Files.createTempDirectory("spp-cancel")
        root.resolve("spp.toml").writeText("[project]\nname = \"a\"\n")
        val runs = root.resolve("runs.log")
        val compiler = fakeCompiler(root, runs)
        val service = SppCompilerDiagnostics.getInstance(project)

        val indicator = EmptyProgressIndicator()
        val ask = ApplicationManager.getApplication().executeOnPooledThread<Any> {
            ProgressManager.getInstance().runProcess<SppAnalysis>({ service.analyse(root, compiler.toString()) }, indicator)
        }
        while (!Files.exists(runs)) Thread.sleep(20)
        indicator.cancel()

        // The ask stops waiting straight away, while the compile
        // it asked for is still running.
        runCatching { ask.get(30, TimeUnit.SECONDS) }
        assertEquals("the ask should end before the compile does", listOf("run"), runs.readLines())

        // The compile carries on to the end, and asking again
        // straight away is answered by it, not by a second one.
        ApplicationManager.getApplication().executeOnPooledThread<Any> { service.analyse(root, compiler.toString()) }
            .get(30, TimeUnit.SECONDS)
        assertEquals(listOf("run", "done"), runs.readLines())
    }

    fun testRestartKillsTheRunAndForgetsTheAnswer() {
        val root = Files.createTempDirectory("spp-restart")
        root.resolve("spp.toml").writeText("[project]\nname = \"a\"\n")
        val runs = root.resolve("runs.log")
        val compiler = fakeCompiler(root, runs)
        val service = SppCompilerDiagnostics.getInstance(project)

        val ask = ApplicationManager.getApplication().executeOnPooledThread<Any> { service.analyse(root, compiler.toString()) }
        while (!Files.exists(runs)) Thread.sleep(20)
        assertTrue(service.overview().analysing)

        // The restart cancels the compile under way, which is
        // killed before it finishes, and the ask is let go.
        val restart = service.restart()
        ask.get(30, TimeUnit.SECONDS)
        kotlinx.coroutines.runBlocking { restart.join() }
        Thread.sleep(1500)
        assertEquals("the compile should be killed", listOf("run"), runs.readLines())
        assertFalse(service.overview().analysing)

        // Nothing is remembered, so asking again straight away
        // (inside the minimum gap between runs) compiles again.
        ApplicationManager.getApplication().executeOnPooledThread<Any> { service.analyse(root, compiler.toString()) }
            .get(30, TimeUnit.SECONDS)
        assertEquals(listOf("run", "run", "done"), runs.readLines())
    }

    // A stand-in for "spp" that records each time it is run, and
    // takes long enough that the asks overlap.
    private fun fakeCompiler(root: Path, runs: Path): Path {
        val script = root.resolve("fake-spp.sh")
        script.writeText("#!/bin/sh\necho run >> '$runs'\nsleep 1\necho done >> '$runs'\n")
        script.toFile().setExecutable(true)
        return script
    }
}
