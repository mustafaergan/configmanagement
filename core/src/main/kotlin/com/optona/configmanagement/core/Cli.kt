package com.optona.configmanagement.core

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.system.exitProcess

/** Program arguments in the run configuration: --config env[:instance] [--no-pam] [--refresh] */
object ConfigArgParser {
    data class Spec(
        val env: String, val instance: String?, val noPam: Boolean, val refresh: Boolean,
        /** Cleaned arguments that are passed on to the application. */
        val remaining: List<String>,
    )

    fun parse(args: List<String>): Spec? {
        var value: String? = null
        var noPam = false
        var refresh = false
        val rest = ArrayList<String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            when {
                a == "--config" && i + 1 < args.size -> { value = args[i + 1]; i++ }
                a.startsWith("--config=") -> value = a.substringAfter('=')
                a == "--no-pam" -> noPam = true
                a == "--refresh" -> refresh = true
                else -> rest += a
            }
            i++
        }
        // Without --config no argument is touched.
        val v = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val env = v.substringBefore(':')
        val instance = v.substringAfter(':', "").takeIf { it.isNotEmpty() }
        return Spec(env, instance, noPam, refresh, rest)
    }
}

private const val USAGE = """Usage:
  mydebug-config --root <root> --list
  mydebug-config --root <root> --env <env> [--instance <instance>] --appdir <folder> [options]

Options:
  --subpath <path>        config path under appdir (target = appdir/subpath)
  --exclude a,b           environment folders to exclude (default: .git,.idea)
  --common <name>         common folder name (default: common)
  --no-pam                do not contact the vault, leave {{...}} as is
  --values <file>         JSON file of key/value pairs used instead of the vault
  --pam-url <url>         vault address (including the token, in one piece)
  --data-field <field>    response field holding the secrets map (empty = root object)
  --truststore <file>     JKS/PKCS12 store or PEM certificate
  --truststore-pass <p>   truststore password
  --protect a,b*          protected files / patterns (never opened, never written)
  --set KEY=VALUE         override (repeatable); file-specific: --set file.txt:KEY=VALUE
  --overrides <file>      KEY=VALUE overrides file (highest priority)
  --add-missing           append override keys that are not in any file
  --no-backup             do not create a .bak-<date> backup before writing
  --dry-run               preview only, do not write
"""

fun main(args: Array<String>) {
    try {
        exitProcess(runCli(args.toList()))
    } catch (e: ConfigException) {
        System.err.println("ERROR: ${e.message}")
        exitProcess(2)
    }
}

fun runCli(args: List<String>, out: Appendable = System.out): Int {
    val opts = HashMap<String, String>()
    val flags = HashSet<String>()
    val sets = ArrayList<String>()
    val valued = setOf(
        "--root", "--env", "--instance", "--appdir", "--subpath", "--exclude", "--common", "--pam-url",
        "--data-field", "--truststore", "--truststore-pass", "--protect", "--overrides", "--values",
    )
    // A mistyped flag (for example --dryrun) must not be ignored: the files would be written.
    val known = setOf("--help", "--list", "--no-pam", "--add-missing", "--no-backup", "--dry-run")
    var i = 0
    while (i < args.size) {
        val a = args[i]
        when {
            a == "--set" && i + 1 < args.size -> sets += args[++i]
            a in valued && i + 1 < args.size -> opts[a] = args[++i]
            a == "--set" || a in valued -> throw ConfigException("Missing value for $a")
            a in known -> flags += a
            else -> throw ConfigException("Unknown argument: $a")
        }
        i++
    }
    fun csv(key: String) = opts[key]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
    val rootOpt = opts["--root"]
    if (rootOpt == null || "--help" in flags) {
        out.append(USAGE)
        return if (rootOpt == null) 1 else 0
    }
    val layout = RepoLayout(
        Paths.get(rootOpt), csv("--exclude")?.toSet() ?: setOf(".git", ".idea"), opts["--common"] ?: "common",
    )
    if ("--list" in flags) {
        for (e in Discovery.environments(layout)) {
            out.append("$e: ${Discovery.instances(layout, e).joinToString(", ")}\n")
        }
        return 0
    }
    val env = opts["--env"] ?: throw ConfigException("--env is required")
    val appDir = opts["--appdir"] ?: throw ConfigException("--appdir is required")
    val target: Path = Paths.get(appDir).let { p -> opts["--subpath"]?.let { p.resolve(it) } ?: p }

    val table = sets.map { s ->
        val eq = s.indexOf('=')
        if (eq <= 0) throw ConfigException("--set must be in KEY=VALUE form: $s")
        val left = s.substring(0, eq)
        val colon = left.indexOf(':')
        if (colon > 0) OverrideEntry(left.substring(colon + 1), s.substring(eq + 1), left.substring(0, colon))
        else OverrideEntry(left, s.substring(eq + 1))
    }
    val local = opts["--overrides"]?.let {
        val p = Paths.get(it)
        if (!Files.isRegularFile(p)) throw ConfigException("Overrides file not found: $it")
        Overrides.parseProperties(Files.readAllBytes(p).toString(Charsets.UTF_8))
    } ?: emptyMap()

    val valuesFile = opts["--values"]
    val provider: SecretProvider = if (valuesFile != null) {
        val p = Paths.get(valuesFile)
        if (!Files.isRegularFile(p)) throw ConfigException("Values file not found: $valuesFile")
        ManualJsonProvider(Files.readAllBytes(p).toString(Charsets.UTF_8), opts["--data-field"] ?: "")
    } else PamHttpProvider(
        PamSettings(
            url = opts["--pam-url"] ?: "", dataField = opts["--data-field"] ?: "",
            truststore = opts["--truststore"], truststorePassword = opts["--truststore-pass"],
        )
    )
    val req = ResolveRequest(
        layout, env, opts["--instance"], target, csv("--protect") ?: emptyList(), table, local,
        addIfMissing = "--add-missing" in flags, usePam = "--no-pam" !in flags,
        valuesName = if (valuesFile != null) "the values file" else "the vault",
    )
    val res = ConfigResolver.resolve(req) { provider.fetch() }

    out.append("Target: ${res.targetDir}\n")
    for (f in res.files) {
        val label = when (f.status) {
            FileStatus.WRITE -> "WRITE    "
            FileStatus.UNCHANGED -> "UNCHANGED"
            FileStatus.PROTECTED -> "SKIP     "
        }
        out.append("  ${f.name.padEnd(32)} $label ${f.detail}\n")
    }
    val report = if ("--dry-run" in flags) null else ConfigWriter.write(res, backup = "--no-backup" !in flags)
    Summary.lines(res, report).forEach { out.append(it).append('\n') }
    return if (res.pamError != null) 3 else 0
}
