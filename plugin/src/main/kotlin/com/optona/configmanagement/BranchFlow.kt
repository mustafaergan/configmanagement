package com.optona.configmanagement

import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.optona.configmanagement.core.BranchInfo
import com.optona.configmanagement.core.ConfigException
import com.optona.configmanagement.core.ConfigResolver
import com.optona.configmanagement.core.GitClient
import com.optona.configmanagement.core.GitException
import com.optona.configmanagement.core.SettingsDiff
import java.nio.file.Files
import java.nio.file.Paths

/** Section 9 - fetch, dirty working copy question, branch selection, checkout, fast-forward pull, rescan, diff panel. */
object BranchFlow {

    fun run(project: Project) {
        val service = ConfigService.get(project)
        val st = service.settings
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Refreshing config repository…", true) {
            private var branches: List<BranchInfo> = emptyList()
            private var dirty = false
            private var isRepo = false
            private var error: String? = null
            private var fetchWarning: String? = null

            override fun run(indicator: ProgressIndicator) {
                try {
                    val root = service.rootPath()
                    if (st.useGit && !Files.exists(root.resolve(".git"))) {
                        if (st.repoUrl.isBlank()) throw ConfigException("Repository URL is not set.")
                        indicator.text = "Cloning repository…"
                        GitClient.clone(st.repoUrl.trim(), Paths.get(st.cloneDir.trim()))
                    }
                    val git = service.git()
                    isRepo = git.isRepo()
                    if (!isRepo) return
                    indicator.text = "git fetch --prune"
                    try { git.fetchPrune() } catch (e: GitException) { fetchWarning = e.message }
                    dirty = git.isDirty()
                    branches = git.branches()
                } catch (e: ConfigException) {
                    error = e.message
                } catch (e: GitException) {
                    error = e.message
                } catch (e: java.io.IOException) {
                    // For example the clone location cannot be created.
                    error = "Could not prepare the clone location: ${e.message}"
                }
            }

            override fun onSuccess() {
                service.onChanged?.invoke()
                error?.let { Messages.showErrorDialog(project, it, "MyDebug Config"); return }
                if (!isRepo) {
                    service.notify("The root folder is not a git repository; only the environment list was refreshed.")
                    return
                }
                fetchWarning?.let { service.notify("Fetch failed; showing local branch information.<br>$it", NotificationType.WARNING) }
                val dialog = BranchPickerDialog(project, branches)
                if (!dialog.showAndGet()) return
                val target = dialog.selected ?: return
                var stash = false
                if (dirty && !target.current) {
                    val answer = Messages.showDialog(
                        project,
                        "The working copy of the config repository has uncommitted changes.\nSwitch to branch '${target.name}'?",
                        "Working Copy Is Dirty", arrayOf("Stash", "Continue Anyway", "Cancel"), 2, Messages.getWarningIcon(),
                    )
                    when (answer) {
                        0 -> stash = true
                        1 -> {}
                        else -> return
                    }
                }
                checkout(project, target.name, stash)
            }
        })
    }

    private fun checkout(project: Project, branch: String, stash: Boolean) {
        val service = ConfigService.get(project)
        val st = service.settings
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Switching branch: $branch", false) {
            private var from: String? = null
            private var rows: List<SettingsDiff.Row> = emptyList()
            private var error: String? = null
            private var pulled = false
            private var pullWarning: String? = null

            override fun run(indicator: ProgressIndicator) {
                try {
                    val git = service.git()
                    val layout = service.layout()
                    val instance = st.lastInstance.takeIf { it.isNotBlank() }
                    from = git.currentBranch()
                    val before = if (st.lastEnv.isBlank()) emptyMap() else ConfigResolver.repoSettings(layout, st.lastEnv, instance)
                    if (branch != from) {
                        if (stash) git.stash()
                        git.checkout(branch)
                    }
                    // Selecting the current branch only pulls; a fast-forward that is not possible is reported, not forced.
                    try { pulled = git.fastForward() } catch (e: GitException) { pullWarning = e.message }
                    val after = if (st.lastEnv.isBlank()) emptyMap() else ConfigResolver.repoSettings(layout, st.lastEnv, instance)
                    rows = SettingsDiff.diff(before, after)
                } catch (e: Exception) {
                    error = e.message ?: e.toString()
                }
            }

            override fun onSuccess() {
                service.onChanged?.invoke()
                error?.let { Messages.showErrorDialog(project, it, "Could Not Switch Branch"); return }
                // The PAM cache is deliberately not reset: secrets belong to the environment, not to the branch.
                pullWarning?.let {
                    service.notify("Could not pull '$branch' (fast-forward only); the local copy is used as is.<br>$it", NotificationType.WARNING)
                }
                val what = when {
                    branch != from -> "$from → $branch" + if (pulled) " (pulled)" else ""
                    pulled -> "$branch: pulled new commits"
                    else -> "$branch: already up to date"
                }
                if (rows.isEmpty()) {
                    service.notify("$what; no setting differences in the selected environment. Use \"Resolve and Write\" to update the target.")
                } else {
                    SettingsDiffDialog(
                        project, "$what      environment: ${st.lastEnv} / ${st.lastInstance}", rows,
                    ).show()
                    service.notify("${rows.size} settings changed. Use \"Resolve and Write\" to update the target.")
                }
            }
        })
    }
}

class RefreshAndSwitchBranchAction : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { BranchFlow.run(it) }
    }
}

class TestPamConnectionAction : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) = testPamConnection(e.project, GlobalSettings.get().state)
}
