package com.optona.configmanagement

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.optona.configmanagement.core.ConfigException
import com.optona.configmanagement.core.ConfigResolver
import com.optona.configmanagement.core.ConfigWriter
import com.optona.configmanagement.core.GitClient
import com.optona.configmanagement.core.ManualJsonProvider
import com.optona.configmanagement.core.OverrideEntry
import com.optona.configmanagement.core.Overrides
import com.optona.configmanagement.core.PamHttpProvider
import com.optona.configmanagement.core.RepoLayout
import com.optona.configmanagement.core.Resolution
import com.optona.configmanagement.core.ResolveRequest
import com.optona.configmanagement.core.SecretCache
import com.optona.configmanagement.core.WriteReport
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths

/** Secrets belong to the environment, not to the branch: there is one IDE-wide cache and it is not reset when the branch changes. */
object PamSecrets {
    private val cache = SecretCache()

    fun fetch(refresh: Boolean): Map<String, String> {
        val s = GlobalSettings.get().state
        if (s.manual) return ManualJsonProvider(ManualValues.load(), s.dataField).fetch()
        val provider = PamHttpProvider(s.toPamSettings())
        return cache.get(s.url + "\u0000" + s.dataField, s.cacheMinutes, refresh) { provider.fetch() }
    }
}

/** Orchestrator: turns the settings into the input of the core library. The core logic does not live here. */
@Service(Service.Level.PROJECT)
class ConfigService(private val project: Project) {

    /** Used to refresh the tool window when the settings or the branch change. */
    var onChanged: (() -> Unit)? = null

    val settings: RepoState get() = ProjectSettings.get(project).state

    fun rootPath(): Path {
        val r = settings.effectiveRoot.trim()
        if (r.isEmpty()) throw ConfigException("Root folder is not set. Settings | Tools | MyDebug Config Management | Repository and Target.")
        return path(r, "Root folder")
    }

    fun layout(): RepoLayout {
        val s = settings
        val excluded = s.excluded.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return RepoLayout(rootPath(), excluded, s.commonDir.trim().ifEmpty { "common" })
    }

    fun targetDir(): Path {
        val s = settings
        if (s.appDir.isBlank()) throw ConfigException("Target (application folder) is not set. Settings | Tools | MyDebug Config Management | Repository and Target.")
        val base = path(s.appDir.trim(), "Application folder")
        return if (s.subPath.isBlank()) base else base.resolve(path(s.subPath.trim(), "Config sub-path"))
    }

    fun git(): GitClient = GitClient(rootPath())

    fun currentBranch(): String? = try {
        git().takeIf { it.isRepo() }?.currentBranch()
    } catch (e: Exception) {
        null
    }

    fun resolve(env: String, instance: String?, usePam: Boolean, refresh: Boolean): Resolution {
        val s = settings
        val extraWarnings = ArrayList<String>()
        var local: Map<String, String> = emptyMap()
        if (s.overridesFile.isNotBlank()) {
            val f = path(s.overridesFile.trim(), "Overrides file")
            if (Files.isRegularFile(f)) local = Overrides.parseProperties(Files.readAllBytes(f).toString(Charsets.UTF_8))
            else extraWarnings += "Overrides file not found: $f"
        }
        val req = ResolveRequest(
            layout = layout(), env = env, instance = instance, targetDir = targetDir(),
            protectedPatterns = s.protectedPatterns.toList(),
            tableOverrides = s.overrides.filter { it.key.isNotBlank() }
                .map { OverrideEntry(it.key.trim(), it.value, it.file.trim().takeIf { f -> f.isNotEmpty() }) },
            localOverrides = local, addIfMissing = s.addIfMissing, usePam = usePam,
            valuesName = if (GlobalSettings.get().state.manual) "the manual values" else "the vault",
        )
        val res = ConfigResolver.resolve(req) { PamSecrets.fetch(refresh) }
        res.warnings.addAll(0, extraWarnings)
        return res
    }

    /** Performs file I/O: do NOT call on the UI thread (EDT). */
    fun write(res: Resolution, backup: Boolean): WriteReport {
        val report = ConfigWriter.write(res, backup)
        if (report.written.isNotEmpty()) {
            LocalFileSystem.getInstance().refreshNioFiles(listOf(res.targetDir), true, true, null)
        }
        return report
    }

    fun notify(text: String, type: NotificationType = NotificationType.INFORMATION) {
        NotificationGroupManager.getInstance().getNotificationGroup("MyDebug Config Management")
            .createNotification("MyDebug Config Management", text, type).notify(project)
    }

    /** An invalid path in the settings (for example a stray quote) is reported like any other settings error. */
    private fun path(text: String, what: String): Path = try {
        Paths.get(text)
    } catch (e: InvalidPathException) {
        throw ConfigException("$what is not a valid path: $text")
    }

    companion object {
        fun get(project: Project): ConfigService = project.getService(ConfigService::class.java)
    }
}
