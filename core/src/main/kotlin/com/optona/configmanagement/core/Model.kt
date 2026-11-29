package com.optona.configmanagement.core

import java.nio.file.Path

/** An expected error that is shown to the user. */
class ConfigException(message: String) : Exception(message)

/** Layout of the source repository: root/<env>/<common>/... and root/<env>/<instance>/... */
data class RepoLayout(
    val root: Path,
    val excluded: Set<String> = setOf(".git", ".idea"),
    val commonDir: String = "common",
) {
    fun isExcluded(name: String): Boolean =
        name.startsWith(".") || excluded.any { it.equals(name, ignoreCase = true) }
}

data class SourceFile(val name: String, val path: Path, val fromInstance: Boolean)

/** Key-level override. If file is empty, the key is looked up in all non-XML files. */
data class OverrideEntry(val key: String, val value: String, val file: String? = null)

enum class Source(val label: String) {
    REPO("REPO"),
    PAM("PAM"),
    PAM_MISSING("PAM ✗"),
    TABLE("OVERRIDE"),
    LOCAL("LOCAL"),
}

data class SettingRow(val file: String, val key: String, val value: String, val source: Source)

enum class FileStatus { WRITE, UNCHANGED, PROTECTED }

class ResolvedFile(
    val name: String,
    val source: Path,
    val target: Path,
    val status: FileStatus,
    /** Bytes to write. Null for a protected file (the file is never opened). */
    val output: ByteArray?,
    /** Current content in the target; null if the file does not exist or is protected. */
    val existing: ByteArray?,
    val placeholders: Int,
    val replaced: Int,
    val sameLines: Int,
    val changedLines: Int,
) {
    val detail: String
        get() = when (status) {
            FileStatus.PROTECTED -> "(protected)"
            FileStatus.UNCHANGED -> "no changes"
            FileStatus.WRITE ->
                if (existing == null) "new file" else "$sameLines lines same, $changedLines changed"
        }
}

class ResolveRequest(
    val layout: RepoLayout,
    val env: String,
    val instance: String?,
    val targetDir: Path,
    val protectedPatterns: List<String> = emptyList(),
    val tableOverrides: List<OverrideEntry> = emptyList(),
    val localOverrides: Map<String, String> = emptyMap(),
    val addIfMissing: Boolean = false,
    val usePam: Boolean = true,
    /** Where the placeholder values come from; only used in messages. */
    val valuesName: String = "the vault",
)

class Resolution(
    val root: Path,
    val env: String,
    val instance: String?,
    val targetDir: Path,
    val files: List<ResolvedFile>,
    val settings: List<SettingRow>,
    /** Distinct placeholder keys found in the files. */
    val placeholderKeys: Set<String>,
    val placeholderTotal: Int,
    val resolvedKeys: Set<String>,
    val missingKeys: Set<String>,
    val overriddenKeys: Set<String>,
    val warnings: MutableList<String>,
    /** Error text if PAM was contacted but the request failed. */
    val pamError: String?,
    val pamUsed: Boolean,
) {
    val hasChanges: Boolean get() = files.any { it.status == FileStatus.WRITE }
    fun count(status: FileStatus): Int = files.count { it.status == status }
}

class WriteReport(val written: List<String>, val backups: List<Path>)
