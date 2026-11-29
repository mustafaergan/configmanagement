package com.optona.configmanagement

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.ui.CheckBoxList
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.optona.configmanagement.core.Discovery
import com.optona.configmanagement.core.ManualJsonProvider
import com.optona.configmanagement.core.PamException
import com.optona.configmanagement.core.PamHttpProvider
import com.optona.configmanagement.core.RepoLayout
import java.awt.BorderLayout
import java.awt.Dimension
import java.nio.file.Paths
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.table.DefaultTableModel

private fun folderField(project: Project?, title: String) = TextFieldWithBrowseButton().apply {
    textField.columns = 30
    addBrowseFolderListener(project, FileChooserDescriptor(false, true, false, false, false, false).withTitle(title))
}

private fun fileField(project: Project?, title: String) = TextFieldWithBrowseButton().apply {
    textField.columns = 30
    addBrowseFolderListener(project, FileChooserDescriptor(true, false, false, false, false, false).withTitle(title))
}

private fun JBTextField.int(default: Int): Int = text.trim().toIntOrNull()?.takeIf { it >= 0 } ?: default

/**
 * Tests the PAM connection, or checks the manual JSON when that source is selected; the result shows only the key NAMES.
 * [manualText] is the text currently in the settings form; if null, the stored manual values are read.
 */
fun testPamConnection(project: Project?, state: PamState, manualText: String? = null) {
    try {
        val map = ProgressManager.getInstance().runProcessWithProgressSynchronously(
            ThrowableComputable<Map<String, String>, Exception> {
                if (state.manual) ManualJsonProvider(manualText ?: ManualValues.load(), state.dataField).fetch()
                else PamHttpProvider(state.toPamSettings()).fetch()
            },
            if (state.manual) "Checking manual values…" else "Testing PAM connection…", true, project,
        )
        Messages.showInfoMessage(
            project, "${map.size} keys received:\n\n" + map.keys.sorted().joinToString("\n"),
            if (state.manual) "Manual Values Are Valid" else "PAM Connection Successful",
        )
    } catch (e: PamException) {
        Messages.showErrorDialog(
            project, e.message ?: "Unknown error", if (state.manual) "Manual Values Are Not Valid" else "PAM Connection Failed",
        )
    }
}

/** Form 1 - Settings | Tools | MyDebug Config Management */
class PamSettingsConfigurable : Configurable {
    private val source = ComboBox(arrayOf("PAM vault", "Manual JSON"))
    private val manualJson = JBTextArea(8, 30)
    private val loadFile = JButton("Load from File…")
    private val test = JButton("Test Connection")
    /** The stored manual JSON as last read from the password store; null until it has been read. */
    private var storedManual: String? = null
    private val url = JBTextField(30)
    private val dataField = JBTextField(30)
    private val connect = JBTextField(30)
    private val read = JBTextField(30)
    private val truststore = fileField(null, "Truststore File")
    private val truststorePass = JBTextField(30)
    private val cache = JBTextField(30)
    private var panel: JPanel? = null

    override fun getDisplayName() = "MyDebug Config Management"

    override fun createComponent(): JComponent {
        test.addActionListener { testPamConnection(null, snapshot(), manualJson.text) }
        source.addActionListener { syncEnabled() }
        loadFile.addActionListener {
            val file = FileChooser.chooseFile(
                FileChooserDescriptor(true, false, false, false, false, false).withTitle("JSON File"), null, null,
            )
            if (file != null) {
                try {
                    manualJson.text = String(file.contentsToByteArray(), Charsets.UTF_8).removePrefix("\uFEFF")
                } catch (e: java.io.IOException) {
                    Messages.showErrorDialog("Could not read file: ${e.message}", "MyDebug Config Management")
                }
            }
        }
        val manualPanel = JPanel(BorderLayout()).apply {
            add(JBScrollPane(manualJson).apply { preferredSize = Dimension(400, JBUI.scale(150)) }, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply { add(loadFile, BorderLayout.WEST) }, BorderLayout.SOUTH)
        }
        val p = FormBuilder.createFormBuilder()
            .addLabeledComponent("Values come from:", source)
            .addLabeledComponent("Manual values (JSON):", manualPanel, true)
            .addTooltip(tip("Used instead of the vault when \"Manual JSON\" is selected. A JSON object of key → value, for example {\"DB_PASSWORD\": \"secret\"}. Kept in the IDE password store, not in a settings file."))
            .addSeparator()
            .addLabeledComponent("PAM URL:", url)
            .addTooltip(tip("Full address, including the token. A single free-text value; it is never split into parts."))
            .addLabeledComponent("Data field name:", dataField)
            .addTooltip(tip("Response field holding the key→value map. If left empty, the root of the response is used."))
            .addLabeledComponent("Connect timeout (ms):", connect)
            .addLabeledComponent("Read timeout (ms):", read)
            .addLabeledComponent("Truststore file:", truststore)
            .addTooltip(tip("Only needed if you get a certificate error. JKS / PKCS12 or PEM (.pem, .crt, .cer). May be left empty."))
            .addLabeledComponent("Truststore password:", truststorePass)
            .addLabeledComponent("Cache duration (min):", cache)
            .addComponent(JPanel(BorderLayout()).apply { add(test, BorderLayout.WEST) })
            .addComponentFillVertically(JPanel(), 0)
            .panel
        panel = p
        return p
    }

    private fun snapshot() = PamState(
        url.text.trim(), dataField.text.trim(), connect.int(5000), read.int(15000),
        truststore.text.trim(), truststorePass.text, cache.int(25), source.selectedIndex == 1,
    )

    private fun syncEnabled() {
        val manual = source.selectedIndex == 1
        manualJson.isEnabled = manual && storedManual != null
        loadFile.isEnabled = manualJson.isEnabled
        listOf(url, connect, read, truststore, truststorePass, cache).forEach { it.isEnabled = !manual }
        test.text = if (manual) "Check Values" else "Test Connection"
    }

    override fun isModified() =
        snapshot() != GlobalSettings.get().state || (storedManual != null && manualJson.text != storedManual)

    override fun apply() {
        GlobalSettings.get().update(snapshot())
        if (storedManual != null && manualJson.text != storedManual) {
            ManualValues.save(manualJson.text)
            storedManual = manualJson.text
        }
    }

    override fun reset() {
        val s = GlobalSettings.get().state
        source.selectedIndex = if (s.manual) 1 else 0
        // The password store must not be read on the UI thread.
        val known = storedManual
        if (known != null) manualJson.text = known
        else ApplicationManager.getApplication().executeOnPooledThread {
            val text = ManualValues.load()
            ApplicationManager.getApplication().invokeLater({
                storedManual = text
                manualJson.text = text
                syncEnabled()
            }, ModalityState.any())
        }
        url.text = s.url
        dataField.text = s.dataField
        connect.text = s.connectTimeoutMs.toString()
        read.text = s.readTimeoutMs.toString()
        truststore.text = s.truststore
        truststorePass.text = s.truststorePassword
        cache.text = s.cacheMinutes.toString()
        syncEnabled()
    }

    override fun disposeUIResources() { panel = null }
}

/** Form 2 - Settings | Tools | MyDebug Config Management | Repository and Target */
class RepoConfigurable(private val project: Project) : Configurable {
    private val source = ComboBox(arrayOf("Local folder", "Clone from Git"))
    private val rootDir = folderField(project, "Root Folder")
    private val repoUrl = JBTextField(30)
    private val cloneDir = folderField(project, "Clone Location")
    private val excluded = JBTextField(30)
    private val commonDir = JBTextField(30)
    private val appDir = folderField(project, "Application Folder")
    private val subPath = JBTextField(30)
    private val jvmProperty = JBTextField(30)
    private val fileChecks = CheckBoxList<String>()
    private val patterns = JBTextField(30)
    private val overridesModel = DefaultTableModel(arrayOf("KEY", "VALUE", "FILE (empty = all)"), 0)
    private val overridesTable = JBTable(overridesModel)
    private val overridesFile = fileField(project, "Overrides File")
    private val addIfMissing = JBCheckBox("Append override keys that are not in the files (\"add if missing\")")
    private val backup = JBCheckBox("Create a .bak-{date} backup before writing")
    private val targetHint = JBLabel()
    private var knownFiles: List<String> = emptyList()

    override fun getDisplayName() = "Repository and Target"

    override fun createComponent(): JComponent {
        source.addActionListener { syncEnabled() }
        val refreshFiles = JButton("Refresh file list from repository").apply {
            addActionListener { fillFileChecks(currentProtected()) }
        }
        val overridesPanel = ToolbarDecorator.createDecorator(overridesTable)
            .setAddAction {
                overridesModel.addRow(arrayOf("", "", ""))
                val r = overridesModel.rowCount - 1
                overridesTable.editCellAt(r, 0)
                overridesTable.selectionModel.setSelectionInterval(r, r)
            }
            .setRemoveAction {
                overridesTable.cellEditor?.stopCellEditing()
                overridesTable.selectedRows.sortedDescending().forEach { overridesModel.removeRow(it) }
            }
            .disableUpDownActions()
            .createPanel().apply { preferredSize = Dimension(400, JBUI.scale(130)) }
        val checksPanel = JPanel(BorderLayout()).apply {
            add(JBScrollPane(fileChecks).apply { preferredSize = Dimension(400, JBUI.scale(130)) }, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply { add(refreshFiles, BorderLayout.WEST) }, BorderLayout.SOUTH)
        }
        listOf(appDir.textField, subPath).forEach { f ->
            f.document.addDocumentListener(object : javax.swing.event.DocumentListener {
                override fun insertUpdate(e: javax.swing.event.DocumentEvent) = updateHint()
                override fun removeUpdate(e: javax.swing.event.DocumentEvent) = updateHint()
                override fun changedUpdate(e: javax.swing.event.DocumentEvent) = updateHint()
            })
        }
        val form = FormBuilder.createFormBuilder()
            .addLabeledComponent("Source:", source)
            .addLabeledComponent("Root folder:", rootDir)
            .addLabeledComponent("Repository URL (if Git):", repoUrl)
            .addLabeledComponent("Clone location (if Git):", cloneDir)
            .addLabeledComponent("Excluded folders:", excluded)
            .addTooltip(tip("Comma-separated. These folders never appear in the environment list. Folders starting with \".\" and empty folders are skipped anyway."))
            .addLabeledComponent("Common folder name:", commonDir)
            .addSeparator()
            .addLabeledComponent("Application folder:", appDir)
            .addLabeledComponent("Config sub-path:", subPath)
            .addComponentToRightColumn(targetHint)
            .addLabeledComponent("JVM property name:", jvmProperty)
            .addTooltip(tip("Added as -D<name>=<application folder> when running. If left empty, nothing is added."))
            .addSeparator()
            .addLabeledComponent("Files to write:", checksPanel)
            .addTooltip(tip("An unchecked file is PROTECTED: it is never opened and never written."))
            .addLabeledComponent("Additional protection patterns:", patterns)
            .addTooltip(tip("Comma-separated; * and ? are allowed. Example: log4j2*, *.bak"))
            .addSeparator()
            .addLabeledComponent("Override table:", overridesPanel)
            .addLabeledComponent("Overrides file:", overridesFile)
            .addTooltip(tip("KEY=VALUE lines. Takes priority over the table."))
            .addComponent(addIfMissing)
            .addComponent(backup)
            .addComponentFillVertically(JPanel(), 0)
            .panel
        return JBScrollPane(form).apply { border = JBUI.Borders.empty() }
    }

    private fun syncEnabled() {
        val git = source.selectedIndex == 1
        rootDir.isEnabled = !git
        repoUrl.isEnabled = git
        cloneDir.isEnabled = git
    }

    private fun updateHint() {
        targetHint.preferredSize = Dimension(JBUI.scale(290), targetHint.getFontMetrics(targetHint.font).height + 2)
        val a = appDir.text.trim()
        val full = if (a.isEmpty()) " " else try {
            "Write target: " + Paths.get(a).let { p -> if (subPath.text.isBlank()) p else p.resolve(subPath.text.trim()) }
        } catch (e: Exception) {
            "Invalid path"
        }
        targetHint.text = full
        targetHint.toolTipText = full
    }

    private fun csv(s: String) = s.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private fun currentProtected(): List<String> =
        knownFiles.filter { !fileChecks.isItemSelected(it) } + csv(patterns.text)

    /** Fills the list from the files of the last selected (otherwise the first) environment/instance. Files are not opened; only their names are read. */
    private fun fillFileChecks(protectedPatterns: List<String>) {
        val names = try {
            val root = (if (source.selectedIndex == 1) cloneDir.text else rootDir.text).trim()
            val layout = RepoLayout(Paths.get(root), csv(excluded.text).toSet(), commonDir.text.trim().ifEmpty { "common" })
            val st = ProjectSettings.get(project).state
            val envs = Discovery.environments(layout)
            val env = envs.firstOrNull { it == st.lastEnv } ?: envs.firstOrNull()
            if (env == null) emptyList() else {
                val insts = Discovery.instances(layout, env)
                val inst = insts.firstOrNull { it == st.lastInstance } ?: insts.firstOrNull()
                Discovery.collect(layout, env, inst, mutableListOf()).map { it.name }
            }
        } catch (e: Exception) {
            emptyList()
        }
        knownFiles = names
        fileChecks.clear()
        val exact = protectedPatterns.map { it.lowercase() }.toSet()
        names.forEach { fileChecks.addItem(it, it, it.lowercase() !in exact) }
        patterns.text = protectedPatterns.filter { p -> names.none { it.equals(p, ignoreCase = true) } }.joinToString(", ")
    }

    private fun snapshot(): RepoState {
        overridesTable.cellEditor?.stopCellEditing()
        val old = ProjectSettings.get(project).state
        val rows = (0 until overridesModel.rowCount).map { r ->
            OverrideBean(
                (overridesModel.getValueAt(r, 0) as? String ?: "").trim(),
                overridesModel.getValueAt(r, 1) as? String ?: "",
                (overridesModel.getValueAt(r, 2) as? String ?: "").trim(),
            )
        }.filter { it.key.isNotEmpty() }
        return RepoState(
            useGit = source.selectedIndex == 1, rootDir = rootDir.text.trim(), repoUrl = repoUrl.text.trim(),
            cloneDir = cloneDir.text.trim(), excluded = excluded.text.trim(), commonDir = commonDir.text.trim(),
            appDir = appDir.text.trim(), subPath = subPath.text.trim(), jvmProperty = jvmProperty.text.trim(),
            protectedPatterns = currentProtected().toMutableList(), overrides = rows.toMutableList(),
            overridesFile = overridesFile.text.trim(), addIfMissing = addIfMissing.isSelected, backup = backup.isSelected,
            lastEnv = old.lastEnv, lastInstance = old.lastInstance,
        )
    }

    override fun isModified() = snapshot() != ProjectSettings.get(project).state

    override fun apply() {
        ProjectSettings.get(project).update(snapshot())
        ConfigService.get(project).onChanged?.invoke()
    }

    override fun reset() {
        val s = ProjectSettings.get(project).state
        source.selectedIndex = if (s.useGit) 1 else 0
        rootDir.text = s.rootDir
        repoUrl.text = s.repoUrl
        cloneDir.text = s.cloneDir
        excluded.text = s.excluded
        commonDir.text = s.commonDir
        appDir.text = s.appDir
        subPath.text = s.subPath
        jvmProperty.text = s.jvmProperty
        overridesModel.rowCount = 0
        s.overrides.forEach { overridesModel.addRow(arrayOf(it.key, it.value, it.file)) }
        overridesFile.text = s.overridesFile
        addIfMissing.isSelected = s.addIfMissing
        backup.isSelected = s.backup
        fillFileChecks(s.protectedPatterns)
        syncEnabled()
        updateHint()
    }
}

/** Wraps hint lines at a fixed width; otherwise a long line makes the form wider than the window. */
private fun tip(text: String): String =
    "<html><body style='width:" + JBUI.scale(290) + "px'>" +
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") + "</body></html>"
