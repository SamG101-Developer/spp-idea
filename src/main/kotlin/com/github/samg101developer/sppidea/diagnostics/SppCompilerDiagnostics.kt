package com.github.samg101developer.sppidea.diagnostics

import com.intellij.execution.process.CapturingProcessAdapter
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.writeIntentReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.util.ProgressIndicatorUtils
import kotlinx.coroutines.future.asCompletableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.intellij.util.concurrency.ThreadingAssertions
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread
import com.github.samg101developer.sppidea.run.SppRunSupport
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.ModificationTracker
import com.intellij.psi.util.PsiModificationTracker
import java.nio.file.Path
import com.intellij.openapi.vfs.VirtualFile
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.absolute
import kotlin.io.path.isRegularFile

// What one run of the compiler produced: the errors by the
// file they point at, and the names it resolved by file. All
// split into their variant maps depending on what they are
// and what they are used for, so the editor can request what's
// needed.
data class SppAnalysis(
  val diagnostics: Map<String, List<SppDiagnostic>>,
  val symbols: Map<String, List<SppSymbol>>,
  val members: Map<String, SppMemberList>,
  val signatures: Map<String, List<SppSignature>>,
  val scopes: Map<String, List<SppScope>>,
  val comptimeValues: Map<String, List<SppComptimeValue>>,
  val inactive: Map<String, List<SppInactiveRegion>>,
  val overridables: Map<String, List<SppOverridableList>> = emptyMap(),
)

// The state of the whole project's analysis, for the status bar.
data class SppAnalysisOverview(
  val analysing: Boolean,
  val filesAnalysed: Int,
  val errors: Int,
  val filesWithErrors: Int,
  val failure: String?,
  val finishedAt: Long,
  val durationMs: Long,
)

// The service that runs the s++ compiler for its diagnostics,
// and the meaning of the names in a file, caching the results.
// Until a true language server has been built in s++, this is
// the slow, but only way, to get the information the editor
// needs to show errors and offer navigation.
@Service(Service.Level.PROJECT)
class SppCompilerDiagnostics(private val project: Project, private val cs: CoroutineScope) : ModificationTracker {

  // One compile at a time: the cache below holds one answer, so
  // two runs at once (even for different roots) would overwrite
  // each other's.
  private val runMutex = Mutex()

  /// Volatile, like the symbols below, because the gutter reads
  // it while a run may be holding the lock.
  @Volatile
  private var cached: SppAnalysis = EMPTY
  private var cachedStamp: Long = -1
  private var cachedKey: String? = null
  private var lastRunAt: Long = 0

  // What every run so far worked out about the names in each
  // file it indexed, kept apart from "cached" because it's
  // read from the editor's thread, and it accumulates rather
  // than replacing.
  @Volatile
  private var symbolsByFile: Map<String, List<SppSymbol>> = emptyMap()

  // What each type and namespace holds, kept the same way
  // and for the same reason as the symbols above.
  @Volatile
  private var membersByOwner: Map<String, SppMemberList> = emptyMap()

  // The calls in each file, and what each part of each file
  // can name. Kept the same way, and read on the editor's
  // thread by completion.
  @Volatile
  private var signaturesByFile: Map<String, List<SppSignature>> = emptyMap()

  // The scopes in each file, and what each part of each file
  // can name. Kept the same way, and read on the editor's
  // thread by completion.
  @Volatile
  private var scopesByFile: Map<String, List<SppScope>> = emptyMap()

  // The "cmp" calls in each file, and what each part of each
  // file computed. Kept the same way, and read on the editor's
  // thread by the line painter.
  @Volatile
  private var valuesByFile: Map<String, List<SppComptimeValue>> = emptyMap()

  // What "!cfg" left out of each file, for the annotator to grey
  // out. Replaced rather than accumulated for every file a run
  // indexed, so a condition since removed stops greying.
  @Volatile
  private var inactiveByFile: Map<String, List<SppInactiveRegion>> = emptyMap()

  // What each "sup ext" block in each file could still override,
  // for completion inside the block. Replaced for every file a
  // run indexed, like the greyed regions, so a method written
  // since stops being offered.
  @Volatile
  private var overridablesByFile: Map<String, List<SppOverridableList>> = emptyMap()

  // Asked to run once the next run's answers land, then dropped.
  private val afterNextRun = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

  // The files the project tree underlines, with their folders,
  // for holding an error.
  private val problemFiles = SppProblemFiles(project)

  // The runs asked for and not yet finished, by what they were
  // asked for and the edit they were asked at, so asking twice
  // shares one compile rather than queueing a second.
  private val inFlight = ConcurrentHashMap<String, Deferred<SppAnalysis>>()

  // The last failure reported, so the same one is not reported
  // again on every run.
  @Volatile
  private var lastFailure: String? = null

  // Whether a compilation is under way, which the gutter shows
  // so that "nothing found yet" is visibly temporary.
  @Volatile
  private var analysing = false

  // Moved on whenever a run's answers land, so what is worked out
  // from them (the greyed code) is worked out again.
  @Volatile
  private var generation = 0L

  override fun getModificationCount(): Long = generation

  // Moved on by a restart, so a run that was already past the
  // point of being cancelled (reading the compiler's output)
  // throws its answer away rather than landing it on top of the
  // cleared caches.
  @Volatile
  private var epoch = 0L

  // When the last run that got an answer finished, and how long
  // it took, for the status bar to say how fresh things are.
  @Volatile
  var lastFinishedAt: Long = 0
    private set

  @Volatile
  var lastDurationMs: Long = 0
    private set

  // Every diagnostic the project has, by the file it points
  // at. Returns the previous answer when nothing has changed
  // or when one run has only just finished. Blocks until the
  // answer is in; the caller being cancelled stops the wait,
  // not the compile, whose answer is kept for the next ask.
  @RequiresBackgroundThread
  fun analyse(root: Path, executable: String, indexFile: Path? = null): SppAnalysis {
    ThreadingAssertions.assertBackgroundThread()
    val run = request(root, executable, indexFile)
    return try {
      // Waits while checking the caller's progress for cancellation
      // (a ProcessCanceledException, passed on as is).
      ProgressIndicatorUtils.awaitWithCheckCanceled(run.asCompletableFuture())
    } catch (e: java.util.concurrent.CancellationException) {
      if (run.isCancelled) cached else throw e
    }
  }

  // Wait for [run]. A run cancelled because the project is
  // closing answers with what is already known rather than
  // failing whoever was waiting; the waiter's own cancellation
  // is passed on.
  private suspend fun await(run: Deferred<SppAnalysis>): SppAnalysis = try {
    run.await()
  } catch (e: CancellationException) {
    if (run.isCancelled && currentCoroutineContext().isActive) cached else throw e
  }

  // The run for this question: the one already under way if the
  // same thing was asked at the same edit, otherwise a new one,
  // owned by the service so that it outlives whoever asked and
  // is stopped when the project closes.
  private fun request(root: Path, executable: String, indexFile: Path?): Deferred<SppAnalysis> {
    val stamp = PsiModificationTracker.getInstance(project).modificationCount
    // The executable is part of the key, so switching to a
    // configuration with another toolchain analyses again.
    val key = "$executable|$root|${indexFile ?: "project"}"
    val flightKey = "$key|$stamp"
    val run = inFlight.computeIfAbsent(flightKey) {
      cs.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
        runMutex.withLock { analyseLocked(root, executable, indexFile, key, stamp) }
      }
    }
    run.invokeOnCompletion { inFlight.remove(flightKey, run) }
    run.start()
    return run
  }

  // The body of a run, holding [runMutex].
  private suspend fun analyseLocked(
    root: Path, executable: String, indexFile: Path?, key: String, stamp: Long,
  ): SppAnalysis {
    val unchanged = stamp == cachedStamp && key == cachedKey
    val tooSoon = System.currentTimeMillis() - lastRunAt < MIN_INTERVAL_MS
    if (unchanged || (tooSoon && key == cachedKey)) return cached
    val startedIn = epoch
    val startedAt = System.currentTimeMillis()

    // The gutter says which files are known and which are being
    // worked out, so it is asked to redraw as the run starts as
    // well as when it ends - otherwise the mark only ever changes
    // once the answer is in.
    analysing = true
    refreshEditor()
    val result = try {
      run(root.toString(), executable, indexFile)
    } finally {
      analysing = false
    }
    if (epoch != startedIn) {
      refreshEditor()
      return cached
    }
    cached = result

    // A file that was indexed is recorded even when it held no
    // names worth recording, so that "analysed, nothing there"
    // is remembered as an answer rather than looking like a file
    // nobody has looked at yet.
    val fresh = cached.symbols.toMutableMap()
    indexFile?.let { fresh.putIfAbsent(it.toString(), emptyList()) }
    symbolsByFile = symbolsByFile + fresh
    membersByOwner = membersByOwner + cached.members
    signaturesByFile = signaturesByFile + cached.signatures
    scopesByFile = scopesByFile + cached.scopes
    valuesByFile = valuesByFile + cached.comptimeValues

    // Every indexed file has a scope covering it, so the files a
    // run looked at are those, whether or not "!cfg" left anything
    // out of them.
    val indexed = cached.scopes.keys + listOfNotNull(indexFile?.toString())
    inactiveByFile = inactiveByFile + indexed.associateWith { cached.inactive[it].orEmpty() } + cached.inactive
    overridablesByFile = overridablesByFile +
      indexed.associateWith { cached.overridables[it].orEmpty() } + cached.overridables
    problemFiles.update(cached.diagnostics)
    generation++
    cachedStamp = stamp
    cachedKey = key
    lastRunAt = System.currentTimeMillis()
    lastFinishedAt = lastRunAt
    lastDurationMs = lastRunAt - startedAt

    // What the editor shows about a file - the errors on it,
    // and the gutter saying which of its functions are indexed
    // - was worked out before this run finished, so ask for it
    // to be worked out again.
    refreshEditor()
    runAfterNextRun()
    return cached
  }

  // Run [callback] once the next run's answers have landed (on
  // the thread that ran it), whatever file it was for.
  fun whenNextRunLands(callback: () -> Unit) {
    afterNextRun += callback
  }

  // Run each callback waiting on a run, once.
  private fun runAfterNextRun() {
    val waiting = afterNextRun.toList()
    afterNextRun.removeAll(waiting.toSet())
    waiting.forEach { runCatching(it).onFailure { e -> thisLogger().warn("After-run callback failed", e) } }
  }

  // Analyse again now that [file] has changed, rather than when
  // the editor next asks: what was just typed is saved, and a
  // run started (after the minimum gap between runs) so that it
  // is in the answers. Used where something is waiting for them.
  fun reanalyse(file: VirtualFile) {
    val path = runCatching { file.toNioPath().absolute() }.getOrNull() ?: return

    // Off the UI thread before touching the disk, as in warmUp.
    cs.launch(Dispatchers.IO) {
      val root = projectRootFor(path) ?: return@launch
      val executable = SppRunSupport.executableFor(project) ?: return@launch
      val target = if (isProjectFile(root, path)) null else path
      withContext(Dispatchers.EDT) {
        writeIntentReadAction { FileDocumentManager.getInstance().saveAllDocuments() }
      }
      val wait = MIN_INTERVAL_MS - (System.currentTimeMillis() - lastRunAt)
      if (wait > 0) delay(wait)
      await(request(root, executable, target))
    }
  }

  // Throw away everything known and work it out again: for when
  // analysis looks stuck, or has stopped noticing changes (an edit
  // made outside the IDE does not move the PSI stamp the cache is
  // keyed on). Any run under way is cancelled, which kills its
  // compiler, then the caches are emptied and the files open in
  // the editor are analysed afresh.
  fun restart(): Job {
    epoch++
    val open = FileEditorManager.getInstance(project).openFiles.filter { it.extension == "spp" }
    val running = inFlight.values.toList()
    running.forEach { it.cancel() }

    return cs.launch(Dispatchers.IO) {
      running.forEach { it.join() }
      inFlight.entries.removeIf { it.value.isCancelled }
      runMutex.withLock {
        cached = EMPTY
        cachedStamp = -1
        cachedKey = null
        lastRunAt = 0
        lastFinishedAt = 0
        lastDurationMs = 0
        symbolsByFile = emptyMap()
        membersByOwner = emptyMap()
        signaturesByFile = emptyMap()
        scopesByFile = emptyMap()
        valuesByFile = emptyMap()
        inactiveByFile = emptyMap()
        overridablesByFile = emptyMap()
        lastFailure = null
        problemFiles.update(emptyMap())
        generation++
      }
      refreshEditor()

      // What to run again: one project-wide run per project the
      // open files belong to, and one per open dependency file,
      // as warmUp would. With nothing open, the project itself.
      val paths = open.mapNotNull { runCatching { it.toNioPath().absolute() }.getOrNull() }
        .ifEmpty { listOfNotNull(project.basePath?.let { Path.of(it, "spp.toml") }) }
      val executable = SppRunSupport.executableFor(project) ?: return@launch
      val targets = paths.mapNotNull { path ->
        val root = projectRootFor(path) ?: return@mapNotNull null
        root to (if (isProjectFile(root, path)) null else path)
      }.distinct()
      targets.forEach { (root, target) -> await(request(root, executable, target)) }
    }
  }

  // What the status bar shows: the whole project's analysis in
  // one look.
  fun overview(): SppAnalysisOverview {
    val diagnostics = cached.diagnostics.values.flatten().toSet()
    return SppAnalysisOverview(
      analysing = analysing,
      filesAnalysed = symbolsByFile.size,
      errors = diagnostics.size,
      filesWithErrors = diagnostics.mapNotNull { it.primaryLabel?.file }.toSet().size,
      failure = lastFailure,
      finishedAt = lastFinishedAt,
      durationMs = lastDurationMs,
    )
  }

  // What each "sup ext" block in [file] could still override,
  // as of the last run that indexed it.
  fun cachedOverridablesFor(file: Path): List<SppOverridableList> = overridablesByFile[file.toString()].orEmpty()

  // Stand in for a run's answer about what [file]'s "sup ext"
  // blocks can override, so completion can be tested without a
  // compiler.
  @org.jetbrains.annotations.TestOnly
  internal fun seedOverridables(file: Path, lists: List<SppOverridableList>) {
    overridablesByFile = overridablesByFile + (file.toString() to lists)
  }

  // Get all the names the last run worked out for [file], for
  // navigation and hover to use.
  fun cachedSymbolsFor(file: Path): List<SppSymbol> = symbolsByFile[file.toString()].orEmpty()

  // Get all the members the last run worked out for [owner],
  // for completion to use. Used for completion following "."
  // or "::".
  fun cachedMembersOf(owner: String): List<SppMember> = membersByOwner[owner]?.members.orEmpty()

  // Get all the calls the last run worked out for [file], for
  // completion to use. Used for completion between brackets.
  fun cachedSignaturesFor(file: Path): List<SppSignature> = signaturesByFile[file.toString()].orEmpty()

  // Get all the scopes the last run worked out for [file],
  // for completion to use. Used for completion with no member
  // access (ie what's in this function scope that can used).
  fun cachedScopesFor(file: Path): List<SppScope> = scopesByFile[file.toString()].orEmpty()

  // Get all the comptime values the last run worked out for
  // [file], for the line painter to use. Used for showing the
  // answer beside the declaration.
  fun cachedComptimeValuesFor(file: Path): List<SppComptimeValue> = valuesByFile[file.toString()].orEmpty()

  // Get the regions "!cfg" left out of [file] in the last run
  // that indexed it, for the annotator to grey out.
  fun cachedInactiveFor(file: Path): List<SppInactiveRegion> = inactiveByFile[file.toString()].orEmpty()

  // Whether a compilation is running right now, whatever it was
  // asked about.
  fun isAnalysing(): Boolean = analysing

  // Get the editor to re-highlight, so that the gutter marks
  // beside functions and the errors on a file are worked out
  // again.
  private fun refreshEditor() {
    ApplicationManager.getApplication().invokeLater {
      if (!project.isDisposed) {
        DaemonCodeAnalyzer.getInstance(project).restart("S++ compiler diagnostics updated")
      }
    }
  }

  // Whether [file] has been analysed by the last run, so that
  // the gutter can mark which functions are known and which are
  // still being worked out.
  fun isAnalysed(file: Path): Boolean = symbolsByFile.containsKey(file.toString())

  // What the last run said about [file], for the gutter to
  // mark which functions did not get that far.
  fun cachedDiagnosticsFor(file: Path): List<SppDiagnostic> = cached.diagnostics[file.toString()].orEmpty()

  // Warm a cache which answers what the names in [file] mean,
  // so that navigation and hover can use it. A file the project
  // itself holds is indexed along with all of its siblings,
  // so opening the next file costs nothing. A file from a
  // dependency is not in that sweep, and is worth indexing by
  // itself when someone is actually looking at it.
  fun warmUp(file: VirtualFile) {
    val path = runCatching { file.toNioPath().absolute() }.getOrNull() ?: return
    if (symbolsByFile.containsKey(path.toString())) {
      return
    }

    // Finding the project root and the executable both touch the
    // disk, which can be slow (a project in WSL is reached over
    // IJent), and this is called from the UI thread when a file
    // is switched to, so everything past here is done off it.
    cs.launch(Dispatchers.IO) {
      val root = projectRootFor(path) ?: return@launch
      val executable = SppRunSupport.executableFor(project) ?: return@launch

      // One compile analyses every module there is, so a file the
      // project itself holds is indexed along with all of its
      // siblings rather than on its own - opening the next file
      // then costs nothing. A file from a dependency is not in
      // that sweep, and is worth indexing by itself when someone
      // is actually looking at it.
      // Asking while the same run is under way shares it.
      val target = if (isProjectFile(root, path)) null else path
      await(request(root, executable, target))
    }
  }

  // Whether the file is the project's own, rather than one of
  // the dependencies it keeps under "vcs".
  private fun isProjectFile(root: Path, file: Path): Boolean =
    file.startsWith(root) && !root.relativize(file).toString().startsWith("vcs")

  private suspend fun run(root: String, executable: String, indexFile: Path?): SppAnalysis {
    // The compiler may see the project under other paths than
    // the IDE does (a Windows IDE with the project in WSL), so
    // paths are translated on the way in and on the way out.
    val paths = SppPathMapping.forRoot(Path.of(root))

    // Invoke the analysis compilation (a general compilation
    // using "spp build", but with some fine-tuning flags to
    // make it faster and extract what we need in JSON.
    val commandLine = GeneralCommandLine(executable)
      .withParameters("build", "-m", "dev", "--analyse-only", "--skip-vcs", "--message-format=json")
      .withParameters(
        if (indexFile == null) listOf("--index-project") else listOf("--index-file", paths.toCompiler(indexFile))
      )
      .withWorkDirectory(root)
      .withCharset(Charsets.UTF_8)

    // Get the output from the command, which is the JSON info
    // that will get parsed into the maps the editor needs.
    val output = try {
      runCompiler(commandLine)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      thisLogger().warn("Could not run '${commandLine.commandLineString}'", e)
      reportFailure("Could not run the S++ compiler at $executable: ${e.message ?: e}")
      return EMPTY
    }

    // Handle a timeout (if the compiler is taking too long to
    // run).
    if (output.isTimeout) {
      thisLogger().warn("'spp build --analyse-only' timed out after ${TIMEOUT_MS}ms")
      reportFailure("The S++ compiler did not finish analysing $root within ${TIMEOUT_MS / 1000}s.")
      return EMPTY
    }

    // A failed exit with JSON is just a project with errors in
    // it. One with no JSON at all means the compiler could not
    // analyse anything, and stderr says why.
    if (output.exitCode != 0 && output.stdout.lineSequence().none { it.trimStart().startsWith("{") }) {
      val reason = output.stderr.trim().lines().takeLast(10).joinToString("\n")
      thisLogger().warn("'spp build --analyse-only' in $root exited with ${output.exitCode}: $reason")
      reportFailure("The S++ compiler exited with code ${output.exitCode} in $root.\n$reason")
      return EMPTY
    }
    lastFailure = null

    // Errors are the only thing reported, so an exit code of
    // zero means an empty map rather than no answer.
    val toIde = paths::toIde
    val diagnostics = SppDiagnosticParser.parse(output.stdout, toIde)
      .flatMap { diagnostic -> diagnostic.labels.map { it.file to diagnostic } }
      .distinct()
      .groupBy({ it.first }, { it.second })
    val symbols = SppDiagnosticParser.parseSymbols(output.stdout, toIde).groupBy { it.use.file }
    val members = SppDiagnosticParser.parseMembers(output.stdout, toIde).associateBy { it.owner }
    val signatures = SppDiagnosticParser.parseSignatures(output.stdout, toIde).groupBy { it.arguments.file }
    val scopes = SppDiagnosticParser.parseScopes(output.stdout, toIde).groupBy { it.where.file }
    val values = SppDiagnosticParser.parseComptimeValues(output.stdout, toIde).groupBy { it.where.file }
    val inactive = SppDiagnosticParser.parseInactive(output.stdout, toIde).groupBy { it.where.file }
    val overridables = SppDiagnosticParser.parseOverridables(output.stdout, toIde).groupBy { it.where.file }
    return SppAnalysis(diagnostics, symbols, members, signatures, scopes, values, inactive, overridables)
  }

  // Run the compiler and collect what it printed, giving up after
  // [TIMEOUT_MS]. Cancelled (the project closing), the compiler
  // is killed rather than left running to the timeout.
  private suspend fun runCompiler(commandLine: GeneralCommandLine): ProcessOutput {
    val output = ProcessOutput()
    val finished = CompletableDeferred<Unit>()
    val handler = OSProcessHandler(commandLine)
    handler.addProcessListener(CapturingProcessAdapter(output))
    handler.addProcessListener(object : ProcessListener {
      override fun processTerminated(event: ProcessEvent) {
        finished.complete(Unit)
      }
    })
    handler.startNotify()
    try {
      if (withTimeoutOrNull(TIMEOUT_MS.toLong()) { finished.await() } == null) {
        output.setTimeout()
        handler.destroyProcess()
      }
    } catch (e: CancellationException) {
      handler.destroyProcess()
      throw e
    }
    return output
  }

  // Say once that analysis is failing, rather than on every one
  // of the runs that keep failing the same way, which would bury
  // the editor in balloons. A run that works resets it.
  private fun reportFailure(message: String) {
    if (message == lastFailure) return
    lastFailure = message
    NotificationGroupManager.getInstance()
      .getNotificationGroup("S++")
      .createNotification("S++ analysis failed", message, NotificationType.WARNING)
      .notify(project)
  }

  companion object {
    private const val MIN_INTERVAL_MS = 2_000L
    private const val TIMEOUT_MS = 120_000
    private val EMPTY = SppAnalysis(emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap())

    fun getInstance(project: Project): SppCompilerDiagnostics = project.getService(SppCompilerDiagnostics::class.java)

    // The project directory a file belongs to: the nearest
    // ancestor holding an `spp.toml`, which is what the compiler
    // itself resolves a project from and what it has to be run
    // in.
    @RequiresBackgroundThread
    fun projectRootFor(file: Path): Path? {
      ThreadingAssertions.assertBackgroundThread()
      return generateSequence(file.parent) { it.parent }.firstOrNull { it.resolve("spp.toml").isRegularFile() }
    }
  }
}
