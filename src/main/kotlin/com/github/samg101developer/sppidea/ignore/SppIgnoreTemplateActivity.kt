package com.github.samg101developer.sppidea.ignore

import com.github.samg101developer.sppidea.module.SppProjectScaffolder
import com.intellij.ide.fileTemplates.FileTemplateManager
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mobi.hsz.idea.gitignore.settings.IgnoreSettings
import mobi.hsz.idea.gitignore.settings.IgnoreSettings.UserTemplate

// Adds an "S++" entry to the ".ignore" plugin's user templates,
// so it is listed in the generator that its "Create .gitignore"
// (and "Add template...") brings up. ".ignore" has no extension
// point for templates from other plugins, only these user
// templates, which it keeps in its own settings.
//
// This is done once per installation: if the user then edits or
// deletes the entry, it is left that way. The content comes from
// the "S++ Gitignore" file template.
class SppIgnoreTemplateActivity : ProjectActivity {
  override suspend fun execute(project: Project) {
    val properties = PropertiesComponent.getInstance()
    if (properties.getBoolean(ADDED_KEY)) return

    val content = FileTemplateManager.getDefaultInstance()
      .getInternalTemplate(SppProjectScaffolder.GITIGNORE_TEMPLATE_NAME).text
      .trimEnd() + "\n"

    withContext(Dispatchers.EDT) {
      if (properties.getBoolean(ADDED_KEY)) return@withContext
      val settings = service<IgnoreSettings>()
      if (settings.userTemplates.none { it.name == TEMPLATE_NAME }) {
        // The setter clears its own list before copying the new
        // one in, so it must be given a copy.
        settings.userTemplates = (settings.userTemplates + UserTemplate(TEMPLATE_NAME, content)).toMutableList()
      }
      properties.setValue(ADDED_KEY, true)
    }
  }

  private companion object {
    const val TEMPLATE_NAME = "S++"
    const val ADDED_KEY = "spp.ignoreTemplateAdded"
  }
}
