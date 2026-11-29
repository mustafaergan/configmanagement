package com.optona.configmanagement.core

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

object Discovery {

    private fun subDirs(dir: Path): List<Path> =
        Files.list(dir).use { s -> s.filter { Files.isDirectory(it) }.toList() }

    private fun files(dir: Path): List<Path> =
        if (!Files.isDirectory(dir)) emptyList()
        else Files.list(dir).use { s -> s.filter { Files.isRegularFile(it) }.toList() }

    private fun hasAnyFile(dir: Path): Boolean =
        Files.walk(dir).use { s -> s.anyMatch { Files.isRegularFile(it) } }

    /** Sub-folders of the root folder; excluded ones, those starting with "." and empty folders are left out. */
    fun environments(layout: RepoLayout): List<String> {
        if (!Files.isDirectory(layout.root)) throw ConfigException("Root folder not found: ${layout.root}")
        return subDirs(layout.root)
            .filter { !layout.isExcluded(it.fileName.toString()) && hasAnyFile(it) }
            .map { it.fileName.toString() }
            .sorted()
    }

    /** Sub-folders of the environment, except the common folder. */
    fun instances(layout: RepoLayout, env: String): List<String> {
        val envDir = layout.root.resolve(env)
        if (!Files.isDirectory(envDir)) return emptyList()
        return subDirs(envDir)
            .map { it.fileName.toString() }
            .filter { !it.equals(layout.commonDir, ignoreCase = true) && !it.startsWith(".") }
            .sorted()
    }

    /** Common + instance files as a flat list. If a name exists in both, the instance wins and a warning is added. */
    fun collect(layout: RepoLayout, env: String, instance: String?, warnings: MutableList<String>): List<SourceFile> {
        val envDir = layout.root.resolve(env)
        val byName = LinkedHashMap<String, SourceFile>()
        for (p in files(envDir.resolve(layout.commonDir))) {
            val n = p.fileName.toString()
            byName[n.lowercase()] = SourceFile(n, p, false)
        }
        if (instance != null) {
            for (p in files(envDir.resolve(instance))) {
                val n = p.fileName.toString()
                if (byName.containsKey(n.lowercase())) {
                    warnings += "'$n' exists in both ${layout.commonDir} and $instance; $instance was used."
                }
                byName[n.lowercase()] = SourceFile(n, p, true)
            }
        }
        return byName.values.sortedBy { it.name.lowercase() }
    }
}

/** Protection by file name or * ? patterns. A protected file is never opened and never written. */
class ProtectionFilter(patterns: List<String>) {
    private val regexes = patterns.map { it.trim() }.filter { it.isNotEmpty() }.map { glob ->
        val sb = StringBuilder()
        for (c in glob) when (c) {
            '*' -> sb.append(".*")
            '?' -> sb.append('.')
            else -> sb.append(Regex.escape(c.toString()))
        }
        Regex(sb.toString(), RegexOption.IGNORE_CASE)
    }

    fun isProtected(fileName: String): Boolean = regexes.any { it.matches(fileName) }
}

object Guards {
    /** Real path of the nearest existing parent folder + the remaining part. */
    fun normalize(p: Path): Path {
        val abs = p.toAbsolutePath().normalize()
        var existing: Path? = abs
        while (existing != null && !Files.exists(existing)) existing = existing.parent
        if (existing == null) return abs
        return try {
            existing.toRealPath().resolve(existing.relativize(abs)).normalize()
        } catch (e: IOException) {
            abs
        }
    }

    /** The write target cannot be inside the root folder (or be the root folder itself). */
    fun checkTarget(root: Path, target: Path) {
        val r = normalize(root)
        val t = normalize(target)
        if (t.startsWith(r)) throw ConfigException("The write target cannot be inside the root folder.")
    }
}
