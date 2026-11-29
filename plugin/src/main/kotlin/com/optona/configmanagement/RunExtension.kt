package com.optona.configmanagement

import com.intellij.execution.CommonJavaRunConfigurationParameters
import com.intellij.execution.ExecutionException
import com.intellij.execution.RunConfigurationExtension
import com.intellij.execution.configurations.JavaParameters
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.ThrowableComputable
import com.optona.configmanagement.core.ConfigArgParser
import com.optona.configmanagement.core.ConfigException
import com.optona.configmanagement.core.Resolution
import com.optona.configmanagement.core.Summary
import com.optona.configmanagement.core.WriteReport

/**
 * Section 8 - hooks into the existing Java run configurations.
 * If the program arguments contain `--config env[:instance] [--no-pam] [--refresh]`, resolves and writes the config,
 * adds the JVM property and removes these arguments before they reach the application. Without `--config` nothing is touched.
 */
class ConfigRunExtension : RunConfigurationExtension() {

    override fun isApplicableFor(configuration: RunConfigurationBase<*>): Boolean =
        configuration is CommonJavaRunConfigurationParameters

    override fun <T : RunConfigurationBase<*>> updateJavaParameters(
        configuration: T, params: JavaParameters, runnerSettings: RunnerSettings?,
    ) {
        val spec = ConfigArgParser.parse(params.programParametersList.list) ?: return
        val project = configuration.project
        val service = ConfigService.get(project)
        val st = service.settings
        val app = ApplicationManager.getApplication()

        val res: Resolution
        val branch: String?
        try {
            val work = ThrowableComputable<Pair<Resolution, String?>, Exception> {
                service.resolve(spec.env, spec.instance, !spec.noPam, spec.refresh) to service.currentBranch()
            }
            val pair = if (app.isDispatchThread) {
                ProgressManager.getInstance().runProcessWithProgressSynchronously(work, "Resolving config…", false, project)
            } else work.compute()
            res = pair.first
            branch = pair.second
        } catch (e: ConfigException) {
            throw ExecutionException("MyDebug Config: ${e.message}")
        } catch (e: java.io.IOException) {
            throw ExecutionException("MyDebug Config: could not read file: ${e.message}")
        }

        var report: WriteReport? = null
        var backup = st.backup
        if (res.hasChanges) {
            // If anything in the target is going to change, the preview is shown; nothing is written without confirmation.
            val canAsk = app.isDispatchThread || !app.isReadAccessAllowed
            if (canAsk) {
                var ok = false
                app.invokeAndWait {
                    val d = PreviewDialog(project, res, branch, st.backup)
                    ok = d.showAndGet()
                    backup = d.backupSelected
                }
                if (!ok) throw ExecutionException("MyDebug Config: writing was cancelled, the application was not started.")
            }
            try {
                val write = ThrowableComputable<WriteReport, Exception> { service.write(res, backup) }
                report = if (app.isDispatchThread) {
                    ProgressManager.getInstance().runProcessWithProgressSynchronously(write, "Writing config…", false, project)
                } else write.compute()
            } catch (e: Exception) {
                throw ExecutionException("MyDebug Config: writing failed: ${e.message}")
            }
        }

        var jvmLine: String? = null
        val prop = st.jvmProperty.trim()
        if (prop.isNotEmpty() && st.appDir.isNotBlank() && !params.vmParametersList.hasProperty(prop)) {
            params.vmParametersList.addProperty(prop, st.appDir.trim())
            jvmLine = "-D$prop=${st.appDir.trim()}"
        }

        params.programParametersList.clearAll()
        params.programParametersList.addAll(spec.remaining)

        configuration.putUserData(SUMMARY, Summary.lines(res, report ?: WriteReport(emptyList(), emptyList()), branch = branch, jvmProperty = jvmLine))
    }

    /** The summary is printed to the console BEFORE the application log. It contains no values and can be pasted into a bug report. */
    override fun attachToProcess(configuration: RunConfigurationBase<*>, handler: ProcessHandler, runnerSettings: RunnerSettings?) {
        val lines = configuration.getUserData(SUMMARY) ?: return
        configuration.putUserData(SUMMARY, null)
        handler.addProcessListener(object : ProcessListener {
            override fun startNotified(event: ProcessEvent) {
                handler.notifyTextAvailable(lines.joinToString("\n", postfix = "\n"), ProcessOutputTypes.SYSTEM)
            }
        })
    }

    companion object {
        private val SUMMARY = Key.create<List<String>>("configmanagement.run.summary")
    }
}
