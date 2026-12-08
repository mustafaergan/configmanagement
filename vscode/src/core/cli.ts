import * as fs from 'fs';
import * as path from 'path';
import { ConfigException, DEFAULT_EXCLUDED, FileStatus, OverrideEntry, repoLayout } from './model';
import { environments, instances, isRegularFile } from './discovery';
import { parseProperties } from './text';
import { ManualJsonProvider, PamHttpProvider, SecretProvider } from './pam';
import { resolve, summaryLines, write } from './resolver';

/** Cleaned launch arguments: --config env[:instance] [--no-pam] [--refresh] */
export interface ConfigArgSpec {
    readonly env: string;
    readonly instance: string | null;
    readonly noPam: boolean;
    readonly refresh: boolean;
    /** Cleaned arguments that are passed on to the application. */
    readonly remaining: string[];
    /** Positions (in the given list) of the arguments that are passed on. */
    readonly remainingIndexes: number[];
}

export function parseConfigArgs(args: readonly string[]): ConfigArgSpec | null {
    let value: string | null = null;
    let noPam = false;
    let refresh = false;
    const rest: string[] = [];
    const restIndexes: number[] = [];
    let i = 0;
    while (i < args.length) {
        const a = args[i];
        if (a === '--config' && i + 1 < args.length) {
            value = args[i + 1];
            i++;
        } else if (a.startsWith('--config=')) {
            value = a.substring('--config='.length);
        } else if (a === '--no-pam') {
            noPam = true;
        } else if (a === '--refresh') {
            refresh = true;
        } else {
            rest.push(a);
            restIndexes.push(i);
        }
        i++;
    }
    // Without --config no argument is touched.
    const v = value === null ? '' : value.trim();
    if (v.length === 0) return null;
    const colon = v.indexOf(':');
    const env = colon < 0 ? v : v.substring(0, colon);
    const instance = colon < 0 ? '' : v.substring(colon + 1);
    return { env, instance: instance.length > 0 ? instance : null, noPam, refresh, remaining: rest, remainingIndexes: restIndexes };
}

const USAGE = `Usage:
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
  --truststore <file>     PEM certificate file with a custom CA
  --protect a,b*          protected files / patterns (never opened, never written)
  --set KEY=VALUE         override (repeatable); file-specific: --set file.txt:KEY=VALUE
  --overrides <file>      KEY=VALUE overrides file (highest priority)
  --add-missing           append override keys that are not in any file
  --no-backup             do not create a .bak-<date> backup before writing
  --dry-run               preview only, do not write
`;

const VALUED = new Set([
    '--root', '--env', '--instance', '--appdir', '--subpath', '--exclude', '--common', '--pam-url',
    '--data-field', '--truststore', '--protect', '--overrides', '--values',
]);

/** A mistyped flag (for example --dryrun) must not be ignored: the files would be written. */
const FLAGS = new Set(['--help', '--list', '--no-pam', '--add-missing', '--no-backup', '--dry-run']);

/** The command line of the core: `node out/core/cli.js --root <root> --list`. */
export async function runCli(args: readonly string[], out: (text: string) => void = t => process.stdout.write(t)): Promise<number> {
    const opts = new Map<string, string>();
    const flags = new Set<string>();
    const sets: string[] = [];
    let i = 0;
    while (i < args.length) {
        const a = args[i];
        if (a === '--set' && i + 1 < args.length) sets.push(args[++i]);
        else if (VALUED.has(a) && i + 1 < args.length) opts.set(a, args[++i]);
        else if (a === '--set' || VALUED.has(a)) throw new ConfigException(`Missing value for ${a}`);
        else if (FLAGS.has(a)) flags.add(a);
        else throw new ConfigException(`Unknown argument: ${a}`);
        i++;
    }
    const csv = (key: string): string[] | undefined =>
        opts.get(key)?.split(',').map(s => s.trim()).filter(s => s.length > 0);
    const rootOpt = opts.get('--root');
    if (rootOpt === undefined || flags.has('--help')) {
        out(USAGE);
        return rootOpt === undefined ? 1 : 0;
    }
    const layout = repoLayout(rootOpt, csv('--exclude') ?? DEFAULT_EXCLUDED, opts.get('--common') ?? 'common');
    if (flags.has('--list')) {
        for (const e of environments(layout)) out(`${e}: ${instances(layout, e).join(', ')}\n`);
        return 0;
    }
    const env = opts.get('--env');
    if (env === undefined) throw new ConfigException('--env is required');
    const appDir = opts.get('--appdir');
    if (appDir === undefined) throw new ConfigException('--appdir is required');
    const subPath = opts.get('--subpath');
    const target = subPath === undefined ? appDir : path.join(appDir, subPath);

    const table: OverrideEntry[] = sets.map(s => {
        const eq = s.indexOf('=');
        if (eq <= 0) throw new ConfigException(`--set must be in KEY=VALUE form: ${s}`);
        const left = s.substring(0, eq);
        const colon = left.indexOf(':');
        return colon > 0
            ? { key: left.substring(colon + 1), value: s.substring(eq + 1), file: left.substring(0, colon) }
            : { key: left, value: s.substring(eq + 1) };
    });
    let local = new Map<string, string>();
    const overridesFile = opts.get('--overrides');
    if (overridesFile !== undefined) {
        if (!isRegularFile(overridesFile)) throw new ConfigException(`Overrides file not found: ${overridesFile}`);
        local = parseProperties(fs.readFileSync(overridesFile, 'utf8'));
    }

    const valuesFile = opts.get('--values');
    let provider: SecretProvider;
    if (valuesFile !== undefined) {
        if (!isRegularFile(valuesFile)) throw new ConfigException(`Values file not found: ${valuesFile}`);
        provider = new ManualJsonProvider(fs.readFileSync(valuesFile, 'utf8'), opts.get('--data-field') ?? '');
    } else {
        provider = new PamHttpProvider({
            url: opts.get('--pam-url') ?? '', dataField: opts.get('--data-field') ?? '', truststore: opts.get('--truststore'),
        });
    }
    const res = await resolve(
        {
            layout, env, instance: opts.get('--instance'), targetDir: target,
            protectedPatterns: csv('--protect') ?? [], tableOverrides: table, localOverrides: local,
            addIfMissing: flags.has('--add-missing'), usePam: !flags.has('--no-pam'),
            valuesName: valuesFile !== undefined ? 'the values file' : 'the vault',
        },
        () => provider.fetch(),
    );

    out(`Target: ${res.targetDir}\n`);
    for (const f of res.files) {
        const label = f.status === FileStatus.WRITE ? 'WRITE    ' : f.status === FileStatus.UNCHANGED ? 'UNCHANGED' : 'SKIP     ';
        out(`  ${f.name.padEnd(32)} ${label} ${f.detail}\n`);
    }
    const report = flags.has('--dry-run') ? null : write(res, !flags.has('--no-backup'));
    for (const line of summaryLines(res, report)) out(line + '\n');
    return res.pamError !== null ? 3 : 0;
}

if (require.main === module) {
    runCli(process.argv.slice(2)).then(
        code => {
            process.exitCode = code;
        },
        e => {
            if (e instanceof ConfigException) {
                process.stderr.write(`ERROR: ${e.message}\n`);
                process.exitCode = 2;
            } else {
                throw e;
            }
        },
    );
}
