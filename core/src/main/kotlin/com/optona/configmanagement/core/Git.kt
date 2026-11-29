package com.optona.configmanagement.core

import java.nio.file.Files
import java.nio.file.Path

class GitException(message: String) : Exception(message)

data class BranchInfo(val name: String, val date: String, val current: Boolean) {
    val group: String
        get() = when {
            name.startsWith("release/") -> "release"
            name.startsWith("feature/") -> "feature"
            else -> "other"
        }
}

/**
 * The root folder may be a repository OTHER than the open project, so the git command line is used
 * (it does not depend on the IDE's own repository mapping). Only fetch / checkout / stash / fast-forward are performed.
 */
class GitClient(private val dir: Path) {

    fun isRepo(): Boolean = Files.exists(dir.resolve(".git"))

    fun currentBranch(): String = run("rev-parse", "--abbrev-ref", "HEAD").trim()

    fun fetchPrune() {
        run("fetch", "--prune")
    }

    fun isDirty(): Boolean = run("status", "--porcelain").isNotBlank()

    fun stash() {
        run("stash", "push", "--include-untracked")
    }

    fun checkout(branch: String) {
        run("checkout", branch)
    }

    /**
     * Brings the current branch up to its upstream, fast-forward only (never creates a merge commit).
     * Returns true if new commits were pulled in, false if it was already up to date or has no upstream.
     */
    fun fastForward(): Boolean {
        val upstream = try {
            run("rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}").trim()
        } catch (e: GitException) {
            return false
        }
        val before = run("rev-parse", "HEAD").trim()
        run("merge", "--ff-only", upstream)
        return run("rev-parse", "HEAD").trim() != before
    }

    /** Local + origin branches, newest to oldest by last commit date. */
    fun branches(): List<BranchInfo> {
        val current = currentBranch()
        val out = run(
            "for-each-ref", "--sort=-committerdate",
            "--format=%(refname)%09%(committerdate:short)", "refs/heads", "refs/remotes",
        )
        val seen = LinkedHashMap<String, BranchInfo>()
        for (line in out.lines()) {
            val parts = line.trim().split('\t')
            if (parts.size < 2) continue
            val ref = parts[0]
            val name = when {
                ref.startsWith("refs/heads/") -> ref.removePrefix("refs/heads/")
                ref.startsWith("refs/remotes/") -> ref.removePrefix("refs/remotes/").substringAfter('/')
                else -> continue
            }
            if (name == "HEAD" || seen.containsKey(name)) continue
            seen[name] = BranchInfo(name, parts[1], name == current)
        }
        return seen.values.toList()
    }

    private fun run(vararg args: String): String = exec(dir, *args)

    companion object {
        fun clone(url: String, into: Path) {
            val parent = into.toAbsolutePath().parent ?: throw GitException("Invalid clone location: $into")
            Files.createDirectories(parent)
            exec(parent, "clone", url, into.toAbsolutePath().toString())
        }

        private fun exec(dir: Path, vararg args: String): String {
            val pb = ProcessBuilder(listOf("git") + args).directory(dir.toFile()).redirectErrorStream(true)
            pb.environment()["GIT_TERMINAL_PROMPT"] = "0"
            val p = try {
                pb.start()
            } catch (e: Exception) {
                throw GitException("Could not run git (is git on the PATH?).")
            }
            p.outputStream.close()
            val out = p.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val code = p.waitFor()
            if (code != 0) throw GitException("git ${args.first()} failed: ${out.trim().takeLast(600)}")
            return out
        }
    }
}

object SettingsDiff {
    data class Row(val key: String, val before: String?, val after: String?) {
        val kind: String
            get() = when {
                before == null -> "ADDED"
                after == null -> "REMOVED"
                else -> "CHANGED"
            }
    }

    fun diff(before: Map<String, String>, after: Map<String, String>): List<Row> =
        (before.keys + after.keys).toSortedSet().mapNotNull { k ->
            val b = before[k]
            val a = after[k]
            if (b == a) null else Row(k, b, a)
        }
}
