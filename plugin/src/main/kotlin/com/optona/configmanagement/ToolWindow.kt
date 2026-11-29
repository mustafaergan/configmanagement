package com.optona.configmanagement

import com.intellij.ide.actions.RevealFileAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.optona.configmanagement.core.ConfigException
import com.optona.configmanagement.core.Discovery
import com.optona.configmanagement.core.Resolution
import com.optona.configmanagement.core.SettingRow
import com.optona.configmanagement.core.Source
import com.optona.configmanagement.core.Summary
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.nio.file.Files
import javax.swing.Box
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.table.AbstractTableModel

class ConfigToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = ConfigPanel(project)
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(panel, "", false))
    }
}

/** Form 3 - the working screen. */
class ConfigPanel(private val project: Project) : JPanel(BorderLayout()) {
    private val service = ConfigService.get(project)
    private val branchLabel = JBLabel("Branch: -")
    private val envBox = ComboBox<String>()
    private val instanceBox = ComboBox<String>()
    private val showValues = JBCheckBox("Show values", true)
    private var manualValues = false
    private val status = JBLabel(" ")
    private val model = RowsModel()
    private var loading = false

    private inner class RowsModel : AbstractTableModel() {
        var rows: List<SettingRow> = emptyList()
        private val cols = arrayOf("SETTING", "FILE", "SOURCE", "VALUE")
        override fun getRowCount() = rows.size
        override fun getColumnCount() = cols.size
        override fun getColumnName(c: Int) = cols[c]
        override fun getValueAt(r: Int, c: Int): Any = rows[r].let {
            when (c) {
                0 -> it.key
                1 -> it.file
                2 -> when {
                    !manualValues -> it.source.label
                    it.source == Source.PAM -> "MANUAL"
                    it.source == Source.PAM_MISSING -> "MANUAL ✗"
                    else -> it.source.label
                }
                else -> when {
                    it.source == Source.PAM_MISSING -> "UNRESOLVED  (${it.value})"
                    !showValues.isSelected && it.source != Source.REPO -> "••••••••"
                    else -> it.value
                }
            }
        }
    }

    init {
        val refresh = JButton("Refresh / Branch…").apply { addActionListener { BranchFlow.run(project) } }
        val resolve = JButton("Resolve and Write").apply { addActionListener { resolve(usePam = true) } }
        val noPam = JButton("Resolve Without PAM").apply { addActionListener { resolve(usePam = false) } }
        val open = JButton("Open Output").apply { addActionListener { openOutput() } }
        val forget = JButton("Refetch from PAM").apply {
            toolTipText = "Ignores the cache and fetches from the vault again"
            addActionListener { resolve(usePam = true, refresh = true) }
        }
        envBox.addActionListener { if (!loading) { fillInstances(null); remember() } }
        instanceBox.addActionListener { if (!loading) remember() }
        showValues.addActionListener { model.fireTableDataChanged() }

        val row1 = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(4))).apply {
            add(branchLabel); add(refresh)
            add(Box.createHorizontalStrut(JBUI.scale(12)))
            add(JBLabel("Environment:")); add(envBox)
            add(JBLabel("Instance:")); add(instanceBox)
        }
        val row2 = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(4))).apply {
            add(resolve); add(noPam); add(forget); add(open); add(showValues)
        }
        val top = JPanel(BorderLayout()).apply {
            add(row1, BorderLayout.NORTH); add(row2, BorderLayout.CENTER)
            add(status.apply { border = JBUI.Borders.empty(0, 10, 4, 10) }, BorderLayout.SOUTH)
        }
        val table = JBTable(model).apply {
            autoCreateRowSorter = true
            emptyText.text = "Pick an environment and instance, then Resolve and Write"
        }
        add(top, BorderLayout.NORTH)
        add(JBScrollPane(table), BorderLayout.CENTER)

        service.onChanged = { reload() }
        reload()
    }

    /** Rescans the environment / instance lists from the root folder. */
    fun reload() {
        val st = service.settings
        loading = true
        try {
            envBox.removeAllItems()
            instanceBox.removeAllItems()
            val envs = try {
                Discovery.environments(service.layout())
            } catch (e: ConfigException) {
                status.text = e.message
                emptyList()
            }
            envs.forEach { envBox.addItem(it) }
            if (envs.isNotEmpty()) {
                envBox.selectedItem = envs.firstOrNull { it == st.lastEnv } ?: envs.first()
                status.text = "${envs.size} environments found."
            }
        } finally {
            loading = false
        }
        fillInstances(st.lastInstance)
        // The git process is not run on the UI thread.
        ApplicationManager.getApplication().executeOnPooledThread {
            val b = service.currentBranch() ?: "-"
            ApplicationManager.getApplication().invokeLater { branchLabel.text = "Branch: $b" }
        }
    }

    private fun fillInstances(preferred: String?) {
        loading = true
        try {
            instanceBox.removeAllItems()
            val env = envBox.selectedItem as? String ?: return
            val list = try { Discovery.instances(service.layout(), env) } catch (e: ConfigException) { emptyList() }
            list.forEach { instanceBox.addItem(it) }
            if (list.isNotEmpty()) instanceBox.selectedItem = list.firstOrNull { it == preferred } ?: list.first()
        } finally {
            loading = false
        }
    }

    private fun remember() {
        val st = service.settings
        st.lastEnv = envBox.selectedItem as? String ?: ""
        st.lastInstance = instanceBox.selectedItem as? String ?: ""
    }

    fun resolve(usePam: Boolean, refresh: Boolean = false) {
        val env = envBox.selectedItem as? String
        if (env == null) {
            Messages.showWarningDialog(project, status.text.ifBlank { "No environment selected." }, "MyDebug Config")
            return
        }
        val instance = instanceBox.selectedItem as? String
        remember()
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Resolving config…", true) {
            private var res: Resolution? = null
            private var branch: String? = null
            private var error: String? = null

            override fun run(indicator: ProgressIndicator) {
                try {
                    res = service.resolve(env, instance, usePam, refresh)
                    branch = service.currentBranch()
                } catch (e: ConfigException) {
                    error = e.message
                } catch (e: java.io.IOException) {
                    error = "Could not read file: ${e.message}"
                }
            }

            override fun onSuccess() {
                error?.let { Messages.showErrorDialog(project, it, "MyDebug Config"); return }
                val r = res ?: return
                manualValues = GlobalSettings.get().state.manual
                model.rows = r.settings
                model.fireTableDataChanged()
                val dialog = PreviewDialog(project, r, branch, service.settings.backup)
                if (!dialog.showAndGet()) {
                    status.text = "Preview closed; nothing was written."
                    return
                }
                write(r, branch, dialog.backupSelected)
            }
        })
    }

    private fun write(r: Resolution, branch: String?, backup: Boolean) {
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Writing config…", false) {
            private var lines: List<String> = emptyList()
            private var error: String? = null

            override fun run(indicator: ProgressIndicator) {
                try {
                    val report = service.write(r, backup)
                    lines = Summary.lines(r, report, prefix = "", branch = branch).map { it.trim() }
                } catch (e: Exception) {
                    error = e.message ?: e.toString()
                }
            }

            override fun onSuccess() {
                error?.let { Messages.showErrorDialog(project, it, "Write Failed"); return }
                status.text = lines.take(4).joinToString("  ·  ")
                service.notify(
                    lines.joinToString("<br>"),
                    if (r.pamError != null || r.warnings.isNotEmpty()) NotificationType.WARNING else NotificationType.INFORMATION,
                )
            }
        })
    }

    private fun openOutput() {
        try {
            val dir = service.targetDir()
            if (Files.isDirectory(dir)) RevealFileAction.openDirectory(dir)
            else Messages.showInfoMessage(project, "The target folder does not exist yet: $dir", "MyDebug Config")
        } catch (e: ConfigException) {
            Messages.showErrorDialog(project, e.message ?: "", "MyDebug Config")
        }
    }
}
