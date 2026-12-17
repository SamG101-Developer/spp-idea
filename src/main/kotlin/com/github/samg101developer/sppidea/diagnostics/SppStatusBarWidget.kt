package com.github.samg101developer.sppidea.diagnostics

import com.github.samg101developer.sppidea.settings.SppSettingsConfigurable
import com.intellij.icons.AllIcons
import com.intellij.lang.SppSyntaxHighlighter
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.ListPopup
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.openapi.wm.ToolWindowId
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.editor.colors.ColorKey
import com.intellij.util.Alarm
import java.text.DateFormat
import java.util.Date
import javax.swing.Icon

// A factory for the status bar widget that shows the state of
// the whole project's analysis. It is registered in plugin.xml,
// and the IDE calls it to create the widget.
class SppStatusBarWidgetFactory : StatusBarWidgetFactory {
  override fun getId(): String = ID
  override fun getDisplayName(): String = "S++ Analysis"
  override fun createWidget(project: Project): StatusBarWidget = SppStatusBarWidget(project)

  companion object {
    const val ID = "SppAnalysisStatus"
  }
}

// The state of the whole project's analysis, as one dot: the
// gutter's dot per function, summed up.
internal enum class SppOverallState(colour: ColorKey, val text: String, val description: String) {
  PENDING(SppSyntaxHighlighter.INDEX_PENDING, "S++", "Not analysed yet"),
  ANALYSING(SppSyntaxHighlighter.INDEX_ANALYSING, "S++: analysing…", "Analysing"),
  INDEXED(SppSyntaxHighlighter.INDEX_INDEXED, "S++", "Analysed, no errors"),
  ERRORS(SppSyntaxHighlighter.INDEX_INCOMPLETE, "S++", "Analysed, with errors"),
  FAILED(SppSyntaxHighlighter.INDEX_INCOMPLETE, "S++: failed", "The compiler could not analyse the project"),
  ;

  val icon: Icon = CircleIcon(colour)

  internal companion object {
    // A run under way is said whatever else is true, as in the
    // gutter; then a compiler that could not run at all, since
    // nothing else it says can be trusted.
    fun of(overview: SppAnalysisOverview): SppOverallState = when {
      overview.analysing -> ANALYSING
      overview.failure != null -> FAILED
      overview.filesAnalysed == 0 -> PENDING
      overview.errors > 0 -> ERRORS
      else -> INDEXED
    }
  }
}

// The widget in the status bar which shows the state of the
// project's analysis, and a menu to act on it when clicked. It
// polls the compiler's diagnostics service once a second.
// No compatibility bridges: they would override and call the
// deprecated getPresentation(PlatformType).
@JvmDefaultWithoutCompatibility
private class SppStatusBarWidget(private val project: Project) :
  StatusBarWidget, StatusBarWidget.MultipleTextValuesPresentation {

  private val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
  private var statusBar: StatusBar? = null

  override fun ID(): String = SppStatusBarWidgetFactory.ID
  override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

  override fun install(statusBar: StatusBar) {
    this.statusBar = statusBar
    poll()
  }

  override fun dispose() {
    Disposer.dispose(alarm)
    statusBar = null
  }

  // A compilation is started and finished by a background
  // thread with nothing to notify from, so the widget asks.
  // It is a few field reads a second, and it stops as soon
  // as the widget goes away.
  private fun poll() {
    if (alarm.isDisposed) return
    statusBar?.updateWidget(SppStatusBarWidgetFactory.ID)
    alarm.addRequest(::poll, POLL_MS)
  }

  private fun overview() = SppCompilerDiagnostics.getInstance(project).overview()

  override fun getSelectedValue(): String = SppOverallState.of(overview()).text

  override fun getIcon(): Icon = SppOverallState.of(overview()).icon

  override fun getTooltipText(): String {
    val overview = overview()
    return "<html>S++ analysis: ${SppOverallState.of(overview).description}<br>" +
      details(overview).joinToString("<br>") + "</html>"
  }

  // The lines saying what the last run found, shared by the
  // tooltip and the head of the menu.
  private fun details(overview: SppAnalysisOverview): List<String> = buildList {
    if (overview.filesAnalysed > 0) add("${plural(overview.filesAnalysed, "file")} analysed")
    if (overview.errors > 0) {
      add("${plural(overview.errors, "error")} in ${plural(overview.filesWithErrors, "file")}")
    }
    if (overview.finishedAt > 0) {
      val at = DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(overview.finishedAt))
      add("Last run at $at, took %.1fs".format(overview.durationMs / 1000.0))
    }
  }

  override fun getPopup(): ListPopup {
    val overview = overview()
    val group = DefaultActionGroup()
    details(overview).forEach { group.add(InfoAction(it)) }
    group.add(Separator.getInstance())
    ActionManager.getInstance().getAction(RESTART_ACTION_ID)?.let(group::add)
    if (overview.failure != null) {
      group.add(simple("Show Failure Details…", AllIcons.General.Warning) {
        Messages.showWarningDialog(project, overview.failure, "S++ Analysis Failed")
      })
    }
    if (overview.errors > 0) {
      group.add(simple("Show Problems", AllIcons.Toolwindows.ToolWindowProblems) {
        ToolWindowManager.getInstance(project).getToolWindow(ToolWindowId.PROBLEMS_VIEW)?.activate(null)
      })
    }
    ActionManager.getInstance().getAction("Spp.UpdateVcs")?.let(group::add)
    group.add(Separator.getInstance())
    group.add(simple("S++ Settings…", AllIcons.General.Settings) {
      ShowSettingsUtil.getInstance().showSettingsDialog(project, SppSettingsConfigurable::class.java)
    })

    val context = SimpleDataContext.getProjectContext(project)
    return JBPopupFactory.getInstance().createActionGroupPopup(
      "S++ Analysis: ${SppOverallState.of(overview).description}",
      group,
      context,
      JBPopupFactory.ActionSelectionAid.SPEEDSEARCH,
      true,
    )
  }

  private fun simple(text: String, icon: Icon, run: () -> Unit) = object : DumbAwareAction(text, null, icon) {
    override fun actionPerformed(e: AnActionEvent) = run()
  }

  // A line of the menu that only says something, greyed out.
  private class InfoAction(text: String) : DumbAwareAction(text) {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = false
    }

    override fun actionPerformed(e: AnActionEvent) = Unit
  }

  private companion object {
    const val POLL_MS = 1000

    fun plural(n: Int, word: String) = if (n == 1) "1 $word" else "$n ${word}s"
  }
}

// Throws away what analysis knows and starts it again, for
// when it looks stuck or has stopped noticing changes. In the
// status bar's menu, and in Find Action.
class SppRestartAnalysisAction : DumbAwareAction() {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    e.presentation.isEnabled = e.project != null
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    SppCompilerDiagnostics.getInstance(project).restart()
  }
}

internal const val RESTART_ACTION_ID = "Spp.RestartAnalysis"
