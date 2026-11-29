package com.optona.configmanagement.core

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

object ConfigResolver {

    private class Work(val file: SourceFile, val original: String) {
        var text: String = original
        var found = 0
        var replaced = 0
        val sources = HashMap<String, Source>()
        val isXml: Boolean get() = file.name.endsWith(".xml", ignoreCase = true)
    }

    /**
     * Collects the files, resolves the placeholders and applies the overrides. Writes NOTHING to disk.
     * [secrets] is called at most ONCE, and only if the unprotected files contain at least one
     * placeholder and usePam is on.
     */
    fun resolve(req: ResolveRequest, secrets: () -> Map<String, String>): Resolution {
        val layout = req.layout
        Guards.checkTarget(layout.root, req.targetDir)

        val envs = Discovery.environments(layout)
        val env = envs.firstOrNull { it.equals(req.env, ignoreCase = true) }
            ?: throw ConfigException("Environment not found: ${req.env}. Available: ${envs.joinToString(", ")}")
        val instances = Discovery.instances(layout, env)
        val instance = if (req.instance.isNullOrBlank()) instances.firstOrNull()
        else instances.firstOrNull { it.equals(req.instance, ignoreCase = true) }
            ?: throw ConfigException("Instance not found: ${req.instance}. Available: ${instances.joinToString(", ")}")

        val warnings = mutableListOf<String>()
        val collected = Discovery.collect(layout, env, instance, warnings)
        val filter = ProtectionFilter(req.protectedPatterns)
        val (protectedFiles, active) = collected.partition { filter.isProtected(it.name) }

        // Protected files have left the list here: they are not even read.
        val work = active.map { Work(it, Files.readAllBytes(it.path).raw()) }

        val keys = sortedSetOf<String>()
        work.forEach { keys += Placeholders.keys(it.original) }

        var secretMap: Map<String, String> = emptyMap()
        var pamError: String? = null
        var pamUsed = false
        if (keys.isNotEmpty() && req.usePam) {
            try {
                secretMap = secrets()
                pamUsed = true
            } catch (e: PamException) {
                pamError = e.message
            }
        }

        val missing = sortedSetOf<String>()
        for (w in work) {
            val r = Substitutor.substitute(w.original, secretMap)
            w.text = r.text
            w.found = r.found
            w.replaced = r.replaced
            missing += r.missing
            for (line in w.original.split('\n')) {
                val kv = KeyValues.parse(line).firstOrNull() ?: continue
                val lineKeys = Placeholders.keys(kv.second)
                if (lineKeys.isEmpty()) continue
                w.sources[kv.first] =
                    if (lineKeys.all { !secretMap[it].isNullOrEmpty() }) Source.PAM else Source.PAM_MISSING
            }
        }
        if (pamUsed && missing.isNotEmpty()) {
            warnings += "These keys are not in the vault: ${missing.joinToString(", ")}. They were left as placeholders in the files."
        }

        val overridden = sortedSetOf<String>()
        fun applyOverride(entry: OverrideEntry, source: Source) {
            val key = entry.key.trim()
            if (key.isEmpty()) return
            val named = !entry.file.isNullOrBlank()
            val targets = if (named) work.filter { it.file.name.equals(entry.file!!.trim(), ignoreCase = true) }
            else work.filter { !it.isXml }
            if (named && targets.isEmpty()) {
                warnings += "Target file '${entry.file}' for '$key' does not exist or is protected."
                return
            }
            var hits = 0
            for (w in targets) {
                val (t, n) = Overrides.apply(w.text, key, entry.value)
                if (n > 0) {
                    w.text = t
                    w.sources[key] = source
                    hits += n
                }
            }
            if (hits > 0) {
                overridden += key
                return
            }
            if (!req.addIfMissing) {
                warnings += "'$key' is not in any file (typo?)"
                return
            }
            // "Add if missing": to the named file, otherwise to the single file that comes from the instance folder.
            val dest = if (named) targets.first() else work.singleOrNull { it.file.fromInstance && !it.isXml }
            if (dest == null) {
                warnings += "'$key' is not in any file; specify a target file to add it."
                return
            }
            dest.text = Overrides.append(dest.text, key, entry.value)
            dest.sources[key] = source
            overridden += key
            warnings += "'$key' was appended to ${dest.file.name}."
        }
        req.tableOverrides.forEach { applyOverride(it, Source.TABLE) }
        req.localOverrides.forEach { (k, v) -> applyOverride(OverrideEntry(k, v), Source.LOCAL) }

        val target = req.targetDir
        val files = ArrayList<ResolvedFile>()
        val settings = ArrayList<SettingRow>()
        for (w in work) {
            val out = w.text.rawBytes()
            val t = target.resolve(w.file.name)
            val existing = if (Files.isRegularFile(t)) Files.readAllBytes(t) else null
            val same = existing != null && existing.contentEquals(out)
            val (sameLines, changedLines) = if (existing != null && !same) LineDiff.stats(existing, out) else 0 to 0
            files += ResolvedFile(
                w.file.name, w.file.path, t, if (same) FileStatus.UNCHANGED else FileStatus.WRITE,
                out, existing, w.found, w.replaced, sameLines, changedLines,
            )
            if (!w.isXml) {
                for ((k, v) in KeyValues.parse(w.text)) {
                    settings += SettingRow(w.file.name, k, decodeValue(v), w.sources[k] ?: Source.REPO)
                }
            }
        }
        for (p in protectedFiles) {
            files += ResolvedFile(p.name, p.path, target.resolve(p.name), FileStatus.PROTECTED, null, null, 0, 0, 0, 0)
        }
        files.sortBy { it.name.lowercase() }

        return Resolution(
            root = layout.root, env = env, instance = instance, targetDir = target,
            files = files, settings = settings,
            placeholderKeys = keys, placeholderTotal = work.sumOf { it.found },
            resolvedKeys = if (pamUsed) keys - missing else emptySet(),
            missingKeys = missing, overriddenKeys = overridden,
            warnings = warnings, pamError = pamError, pamUsed = pamUsed,
        )
    }

    /** Raw settings in the repository ("file/KEY" -> value). Used for the branch comparison. */
    fun repoSettings(layout: RepoLayout, env: String, instance: String?): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        if (!Files.isDirectory(layout.root.resolve(env))) return map
        for (f in Discovery.collect(layout, env, instance, mutableListOf())) {
            if (f.name.endsWith(".xml", ignoreCase = true)) continue
            for ((k, v) in KeyValues.parse(Files.readAllBytes(f.path).raw())) map["${f.name}/$k"] = decodeValue(v)
        }
        return map
    }
}

object ConfigWriter {
    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")

    /**
     * Writes only the files whose content changed. Writes to a temporary file first and then moves it
     * (no half-written file is left behind); after writing, reads the file back and verifies the bytes.
     */
    fun write(res: Resolution, backup: Boolean, now: LocalDateTime = LocalDateTime.now()): WriteReport {
        Guards.checkTarget(res.root, res.targetDir)
        val written = ArrayList<String>()
        val backups = ArrayList<Path>()
        val todo = res.files.filter { it.status == FileStatus.WRITE }
        if (todo.isEmpty()) return WriteReport(written, backups)
        Files.createDirectories(res.targetDir)
        for (f in todo) {
            val out = f.output ?: continue
            if (backup && Files.isRegularFile(f.target)) {
                var b = f.target.resolveSibling("${f.name}.bak-${STAMP.format(now)}")
                var i = 2
                while (Files.exists(b)) b = f.target.resolveSibling("${f.name}.bak-${STAMP.format(now)}-${i++}")
                Files.copy(f.target, b, StandardCopyOption.COPY_ATTRIBUTES)
                backups.add(b)
            }
            val tmp = Files.createTempFile(res.targetDir, ".${f.name}.", ".tmp")
            try {
                Files.write(tmp, out)
                try {
                    Files.move(tmp, f.target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(tmp, f.target, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(tmp)
            }
            if (!Files.readAllBytes(f.target).contentEquals(out)) {
                Files.deleteIfExists(f.target)
                throw ConfigException("Write verification failed: ${f.name}. The output was deleted.")
            }
            written += f.name
        }
        return WriteReport(written, backups)
    }
}

object Summary {
    /** Short summary that can be pasted into a bug report. Contains no values. */
    fun lines(
        res: Resolution, report: WriteReport?, prefix: String = "[MyDebug Config]",
        branch: String? = null, jvmProperty: String? = null,
    ): List<String> {
        val out = ArrayList<String>()
        out += listOfNotNull(res.env, res.instance, branch).joinToString(" / ")
        val unchanged = res.count(FileStatus.UNCHANGED)
        val wrote = report?.written?.size ?: res.count(FileStatus.WRITE)
        out += "Files ${if (report != null) "written" else "to write"}: $wrote, already up to date: $unchanged, " +
            "protected (skipped): ${res.count(FileStatus.PROTECTED)}"
        out += "Placeholders: ${res.placeholderTotal}, keys resolved from PAM: ${res.resolvedKeys.size}"
        out += "Settings overridden: ${res.overriddenKeys.size}"
        res.pamError?.let { out += "ERROR: $it" }
        res.warnings.forEach { out += "WARNING: $it" }
        report?.backups?.takeIf { it.isNotEmpty() }?.let { out += "Backups created: ${it.size}" }
        jvmProperty?.let { out += it }
        return out.map { "$prefix $it" }
    }
}
