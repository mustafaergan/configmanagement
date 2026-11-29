package com.optona.configmanagement.eclipse;

import java.nio.file.Path;
import org.eclipse.core.resources.IContainer;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;

/** If the write target lies inside a workspace project, its resources are refreshed so Eclipse sees the new files. */
final class WorkspaceRefresh {
    private WorkspaceRefresh() {
    }

    /** Call from a background job. */
    static void refresh(Path dir) {
        try {
            IContainer[] containers =
                    ResourcesPlugin.getWorkspace().getRoot().findContainersForLocationURI(dir.toUri());
            for (IContainer c : containers) {
                if (c.isAccessible()) c.refreshLocal(IResource.DEPTH_ONE, null);
            }
        } catch (CoreException | RuntimeException e) {
            Plugin.log("Could not refresh the workspace after writing.", e);
        }
    }
}
