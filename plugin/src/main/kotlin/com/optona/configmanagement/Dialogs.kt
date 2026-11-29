package com.optona.configmanagement

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.optona.configmanagement.core.BranchInfo
import com.optona.configmanagement.core.FileStatus
import com.optona.configmanagement.core.Resolution
import com.optona.configmanagement.core.SettingsDiff
import com.optona.configmanagement.core.raw
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Action
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultListModel
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import javax.swing.table.DefaultTableModel

private fun readOnlyModel(columns: Array<String>) = object : DefaultTableModel(columns, 0) {
    override fun isCellEditable(row: Int, column: Int) = false
}

/** Section 7 - preview before writing. Nothing is written without confirmation. */
class PreviewDialog(
    private val project: Project, private val res: Resolution, private val branch: String?, backupDefault: Boolean,
) : DialogWrapper(project) {
    private val backup = JBCheckBox("Create a .bak-{date} backup before writing", backupDefault)
    val backupSelected: Boolean get() = backup.isSelected

    init {
        title = "Changes to Write"
        setOKButtonText("Write")
        setCancelButtonText("Cancel")
        init()
        isOKActionEnabled = res.hasChanges
    }

    override fun createCenterPanel(): JComponent {
        val model = readOnlyModel(arrayOf("FILE", "STATUS", "DETAILS"))
        for (f in res.files) {
            val status = when (f.status) {
                FileStatus.WRITE -> "WRITE"
                FileStatus.UNCHANGED -> "UNCHANGED"
                FileStatus.PROTECTED -> "SKIP"
            }
            model.addRow(arrayOf(f.name, status, f.detail))
        }
        val table = JBTable(model)
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && table.selectedRow >= 0) showDiff(table.convertRowIndexToModel(table.selectedRow))
            }
        })

        val top = Box.createVerticalBox()
        top.add(JBLabel("Target: ${res.targetDir}"))
        top.add(JBLabel("Environment: " + listOfNotNull(res.env, res.instance).joinToString(" / ") + (branch?.let { "    Branch: $it" } ?: "")))
        top.border = JBUI.Borders.emptyBottom(8)

        val bottom = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); border = JBUI.Borders.emptyTop(8) }
        val from = if (GlobalSettings.get().state.manual) "manual values" else "PAM"
        bottom.add(JBLabel("Resolved from $from: ${res.resolvedKeys.size} keys   (${res.placeholderTotal} placeholders in the files)"))
        bottom.add(JBLabel("Overridden keys: ${res.overriddenKeys.size}"))
        res.pamError?.let { bottom.add(JBLabel("ERROR: $it  — placeholders will be left as is.").apply { foreground = JBUI.CurrentTheme.Label.warningForeground() }) }
        res.warnings.forEach { bottom.add(JBLabel("WARNING: $it").apply { foreground = JBUI.CurrentTheme.Label.warningForeground() }) }
        if (!res.hasChanges) bottom.add(JBLabel("The target is already up to date; nothing to write."))
        bottom.add(Box.createVerticalStrut(8))
        bottom.add(backup)
        bottom.add(JBLabel("Double-click a row to see the diff.").apply { foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND })

        return JPanel(BorderLayout()).apply {
            add(top, BorderLayout.NORTH)
            add(JBScrollPane(table), BorderLayout.CENTER)
            add(bottom, BorderLayout.SOUTH)
            preferredSize = Dimension(JBUI.scale(720), JBUI.scale(440))
        }
    }

    private fun showDiff(row: Int) {
        val f = res.files[row]
        val out = f.output ?: return
        val factory = DiffContentFactory.getInstance()
        val request = SimpleDiffRequest(
            f.name, factory.create(project, (f.existing ?: ByteArray(0)).raw()), factory.create(project, out.raw()),
            if (f.existing == null) "Not in target" else "Current in target", "To be written",
        )
        DiffManager.getInstance().showDiff(project, request)
    }
}

/** Branch picker with a search box: by group (release / feature / other), then newest to oldest by date. */
class BranchPickerDialog(project: Project, branches: List<BranchInfo>) : DialogWrapper(project) {
    private val order = listOf("release", "feature", "other")
    private val all = branches.sortedWith(compareBy<BranchInfo> { order.indexOf(it.group) }.thenByDescending { it.date })
    private val model = DefaultListModel<BranchInfo>()
    private val list = JBList(model)
    private val search = SearchTextField(false)

    val selected: BranchInfo? get() = list.selectedValue

    init {
        title = "Select Branch (${branches.size})"
        setOKButtonText("Switch")
        setCancelButtonText("Cancel")
        // Choosing the branch you are already on only pulls it.
        list.addListSelectionListener { setOKButtonText(if (list.selectedValue?.current == true) "Pull" else "Switch") }
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.cellRenderer = object : com.intellij.ui.ColoredListCellRenderer<BranchInfo>() {
            override fun customizeCellRenderer(
                list: javax.swing.JList<out BranchInfo>, value: BranchInfo?, index: Int, selected: Boolean, hasFocus: Boolean,
            ) {
                val b = value ?: return
                append((if (b.current) "✓ " else "    ") + b.name)
                append("      " + b.date + "   [" + b.group + "]", com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = filter()
        })
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && list.selectedValue != null) doOKAction()
            }
        })
        filter()
        init()
    }

    private fun filter() {
        val q = search.text.trim().lowercase()
        model.clear()
        all.filter { q.isEmpty() || it.name.lowercase().contains(q) }.forEach { model.addElement(it) }
        val cur = (0 until model.size()).firstOrNull { model.get(it).current } ?: 0
        if (model.size() > 0) {
            list.selectedIndex = cur
            list.ensureIndexIsVisible(cur)
        }
    }

    override fun getPreferredFocusedComponent(): JComponent = search.textEditor

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
        add(search, BorderLayout.NORTH)
        add(JBScrollPane(list), BorderLayout.CENTER)
        preferredSize = Dimension(JBUI.scale(520), JBUI.scale(420))
    }
}

/** Shows which settings changed after a branch switch (the areas to regression-test). */
class SettingsDiffDialog(project: Project, heading: String, rows: List<SettingsDiff.Row>) : DialogWrapper(project) {
    private val heading = heading
    private val rows = rows

    init {
        title = "Setting Differences (${rows.size})"
        init()
    }

    override fun createActions(): Array<Action> = arrayOf(okAction)

    override fun createCenterPanel(): JComponent {
        val model = readOnlyModel(arrayOf("SETTING", "BEFORE", "AFTER", ""))
        rows.forEach { model.addRow(arrayOf(it.key, it.before ?: "-", it.after ?: "-", it.kind)) }
        return JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            add(JBLabel(heading), BorderLayout.NORTH)
            val table = JBTable(model)
            // The setting name is the longest cell; the kind column only holds one short word.
            table.columnModel.getColumn(0).preferredWidth = JBUI.scale(330)
            table.columnModel.getColumn(1).preferredWidth = JBUI.scale(200)
            table.columnModel.getColumn(2).preferredWidth = JBUI.scale(200)
            table.columnModel.getColumn(3).preferredWidth = JBUI.scale(90)
            add(JBScrollPane(table), BorderLayout.CENTER)
            preferredSize = Dimension(JBUI.scale(820), JBUI.scale(420))
        }
    }
}
