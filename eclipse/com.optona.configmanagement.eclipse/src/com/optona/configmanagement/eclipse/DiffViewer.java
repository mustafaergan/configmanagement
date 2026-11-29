package com.optona.configmanagement.eclipse;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.eclipse.compare.CompareConfiguration;
import org.eclipse.compare.CompareEditorInput;
import org.eclipse.compare.CompareUI;
import org.eclipse.compare.IEncodedStreamContentAccessor;
import org.eclipse.compare.ITypedElement;
import org.eclipse.compare.structuremergeviewer.DiffNode;
import org.eclipse.compare.structuremergeviewer.Differencer;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.jface.dialogs.IDialogConstants;
import org.eclipse.jface.resource.JFaceResources;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.SashForm;
import org.eclipse.swt.graphics.Image;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;

/**
 * Shows "current in target" against "to be written": in the Eclipse compare dialog, or, if that cannot be opened,
 * in a plain read-only two-pane dialog. Nothing can be edited in either.
 */
final class DiffViewer {
    private DiffViewer() {
    }

    static void open(Shell shell, String name, byte[] left, byte[] right, String leftLabel, String rightLabel) {
        try {
            CompareConfiguration config = new CompareConfiguration();
            config.setLeftLabel(leftLabel);
            config.setRightLabel(rightLabel);
            config.setLeftEditable(false);
            config.setRightEditable(false);
            CompareEditorInput input = new CompareEditorInput(config) {
                @Override
                protected Object prepareInput(IProgressMonitor monitor) {
                    return new DiffNode(null, Differencer.CHANGE, null, new Bytes(name, left), new Bytes(name, right));
                }
            };
            input.setTitle(name);
            CompareUI.openCompareDialog(input);
        } catch (RuntimeException | LinkageError e) {
            Plugin.log("The compare dialog could not be opened (" + e.getClass().getSimpleName() + ").", null);
            new Fallback(shell, name, left, right, leftLabel, rightLabel).open();
        }
    }

    /** One side of the comparison; the bytes are shown as UTF-8 text. */
    private static final class Bytes implements ITypedElement, IEncodedStreamContentAccessor {
        private final String name;
        private final byte[] content;

        Bytes(String name, byte[] content) {
            this.name = name;
            this.content = content;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public Image getImage() {
            return null;
        }

        @Override
        public String getType() {
            return ITypedElement.TEXT_TYPE;
        }

        @Override
        public InputStream getContents() {
            return new ByteArrayInputStream(content);
        }

        @Override
        public String getCharset() {
            return StandardCharsets.UTF_8.name();
        }
    }

    /** Plain two-pane dialog. */
    static final class Fallback extends Dialog {
        private final String name;
        private final byte[] left;
        private final byte[] right;
        private final String leftLabel;
        private final String rightLabel;

        Fallback(Shell parent, String name, byte[] left, byte[] right, String leftLabel, String rightLabel) {
            super(parent);
            this.name = name;
            this.left = left;
            this.right = right;
            this.leftLabel = leftLabel;
            this.rightLabel = rightLabel;
        }

        @Override
        protected void configureShell(Shell shell) {
            super.configureShell(shell);
            shell.setText(name);
        }

        @Override
        protected boolean isResizable() {
            return true;
        }

        @Override
        protected Point getInitialSize() {
            return new Point(980, 620);
        }

        @Override
        protected Control createDialogArea(Composite parent) {
            Composite area = (Composite) super.createDialogArea(parent);
            SashForm sash = new SashForm(area, SWT.HORIZONTAL);
            sash.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
            pane(sash, leftLabel, left);
            pane(sash, rightLabel, right);
            return area;
        }

        private static void pane(Composite parent, String title, byte[] content) {
            Composite c = new Composite(parent, SWT.NONE);
            c.setLayout(new GridLayout(1, false));
            Ui.label(c, title);
            Text text = new Text(c, SWT.BORDER | SWT.MULTI | SWT.READ_ONLY | SWT.V_SCROLL | SWT.H_SCROLL);
            text.setFont(JFaceResources.getTextFont());
            text.setText(new String(content, StandardCharsets.UTF_8));
            text.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        }

        @Override
        protected void createButtonsForButtonBar(Composite parent) {
            createButton(parent, IDialogConstants.OK_ID, IDialogConstants.CLOSE_LABEL, true);
        }
    }
}
