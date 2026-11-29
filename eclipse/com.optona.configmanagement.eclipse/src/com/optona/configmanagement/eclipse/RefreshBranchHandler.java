package com.optona.configmanagement.eclipse;

import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;
import org.eclipse.ui.IViewPart;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PartInitException;
import org.eclipse.ui.handlers.HandlerUtil;

/** Command "MyDebug Config: Refresh / Switch Branch": opens the view and starts the branch flow there. */
public final class RefreshBranchHandler extends AbstractHandler {
    @Override
    public Object execute(ExecutionEvent event) throws ExecutionException {
        IWorkbenchWindow window = HandlerUtil.getActiveWorkbenchWindowChecked(event);
        try {
            IViewPart view = window.getActivePage().showView(Plugin.VIEW_ID);
            if (view instanceof ConfigView && ((ConfigView) view).panel() != null) {
                ((ConfigView) view).panel().branchFlow();
            }
        } catch (PartInitException e) {
            throw new ExecutionException("Could not open the MyDebug Config view.", e);
        }
        return null;
    }
}
