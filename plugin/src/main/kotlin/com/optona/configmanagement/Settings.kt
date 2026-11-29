package com.optona.configmanagement

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project
import com.intellij.util.xmlb.XmlSerializerUtil
import com.intellij.util.xmlb.annotations.Tag
import com.intellij.util.xmlb.annotations.XCollection
import com.optona.configmanagement.core.PamSettings

/** Form 1 - PAM settings (IDE level, shared by all projects). Excluded from settings sync. */
data class PamState(
    var url: String = "",
    var dataField: String = "",
    var connectTimeoutMs: Int = 5000,
    var readTimeoutMs: Int = 15000,
    var truststore: String = "",
    var truststorePassword: String = "",
    var cacheMinutes: Int = 25,
    /** true: placeholder values come from the JSON entered by hand (see [ManualValues]) instead of the vault. */
    var manual: Boolean = false,
) {
    fun toPamSettings() = PamSettings(
        url, dataField, connectTimeoutMs, readTimeoutMs,
        truststore.takeIf { it.isNotBlank() }, truststorePassword.takeIf { it.isNotEmpty() },
    )
}

@Service(Service.Level.APP)
@State(name = "MyDebugConfigGlobal", storages = [Storage(value = "mydebug-config.xml", roamingType = RoamingType.DISABLED)])
class GlobalSettings : PersistentStateComponent<PamState> {
    private var state = PamState()
    override fun getState(): PamState = state
    override fun loadState(s: PamState) = XmlSerializerUtil.copyBean(s, state)
    fun update(s: PamState) { state = s }

    companion object {
        fun get(): GlobalSettings = ApplicationManager.getApplication().getService(GlobalSettings::class.java)
    }
}

/**
 * The JSON entered by hand. It holds secrets, so it is kept in the IDE password store and never in a settings file.
 */
object ManualValues {
    private val attributes = CredentialAttributes(generateServiceName("MyDebug Config Management", "manual-values"))

    @Volatile
    private var cached: String? = null

    /** Reads the password store: do NOT call on the UI thread (EDT). */
    fun load(): String = cached ?: (PasswordSafe.instance.getPassword(attributes) ?: "").also { cached = it }

    fun save(text: String) {
        cached = text
        ApplicationManager.getApplication().executeOnPooledThread {
            PasswordSafe.instance.set(attributes, if (text.isEmpty()) null else Credentials("values", text))
        }
    }
}

@Tag("override")
data class OverrideBean(var key: String = "", var value: String = "", var file: String = "")

/** Form 2 - repository and target (per project, .idea/mydebug-config.xml). There are no organization- or product-specific defaults. */
data class RepoState(
    var useGit: Boolean = false,
    var rootDir: String = "",
    var repoUrl: String = "",
    var cloneDir: String = "",
    var excluded: String = ".git, .idea",
    var commonDir: String = "common",
    var appDir: String = "",
    var subPath: String = "",
    /** Name of the JVM property passed to the application as -D<name>=<appDir>. Not added if empty. */
    var jvmProperty: String = "app.dir",
    @get:XCollection(style = XCollection.Style.v2, elementName = "pattern")
    var protectedPatterns: MutableList<String> = mutableListOf(),
    @get:XCollection(style = XCollection.Style.v2)
    var overrides: MutableList<OverrideBean> = mutableListOf(),
    var overridesFile: String = "",
    var addIfMissing: Boolean = false,
    var backup: Boolean = true,
    var lastEnv: String = "",
    var lastInstance: String = "",
) {
    /** Effective root folder: the clone location if the Git source is selected. */
    val effectiveRoot: String
        @com.intellij.util.xmlb.annotations.Transient get() = if (useGit) cloneDir else rootDir
}

@Service(Service.Level.PROJECT)
@State(name = "MyDebugConfigProject", storages = [Storage("mydebug-config.xml")])
class ProjectSettings : PersistentStateComponent<RepoState> {
    private var state = RepoState()
    override fun getState(): RepoState = state
    override fun loadState(s: RepoState) { state = s }
    fun update(s: RepoState) { state = s }

    companion object {
        fun get(project: Project): ProjectSettings = project.getService(ProjectSettings::class.java)
    }
}
