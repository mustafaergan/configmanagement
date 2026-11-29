package com.optona.configmanagement.eclipse;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.swt.widgets.Display;

/** Runs work in a background Job and hands the result (or the error) back on the UI thread. */
final class Async {
    /** Job family of everything started here (lets the self-check wait for the jobs). */
    static final Object FAMILY = new Object();

    interface Work<T> {
        T run(IProgressMonitor monitor) throws Exception;
    }

    interface Done<T> {
        /** Called on the UI thread; exactly one of the two arguments may be non-null (both null for a void result). */
        void accept(T result, Exception error);
    }

    private Async() {
    }

    static <T> void run(String name, Display display, Work<T> work, Done<T> done) {
        Job job = new Job(name) {
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                T result = null;
                Exception error = null;
                try {
                    result = work.run(monitor);
                } catch (Exception e) {
                    error = e;
                }
                T r = result;
                Exception err = error;
                if (!display.isDisposed()) {
                    display.asyncExec(() -> done.accept(r, err));
                }
                return Status.OK_STATUS;
            }

            @Override
            public boolean belongsTo(Object family) {
                return family == FAMILY;
            }
        };
        job.schedule();
    }
}
