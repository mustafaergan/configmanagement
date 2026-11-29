import * as fs from 'fs';
import * as path from 'path';
import { randomBytes } from 'crypto';
import {
    ConfigException, FileStatus, OverrideEntry, RepoLayout, Resolution, ResolveRequest, ResolvedFile, SettingRow,
    Source, SourceFile, WriteReport, equalsIgnoreCase,
} from './model';
import { ProtectionFilter, checkTarget, collect, environments, instances, isRegularFile } from './discovery';
import {
    appendOverride, applyOverride, decodeValue, lineDiffStats, parseKeyValues, placeholderKeys, raw, rawBytes, substitute,
} from './text';
import { PamException } from './pam';

export type SecretsLoader = () => ReadonlyMap<string, string> | Promise<ReadonlyMap<string, string>>;

class Work {
    text: string;
    found = 0;
    replaced = 0;
    readonly sources = new Map<string, Source>();

    constructor(readonly file: SourceFile, readonly original: string) {
        this.text = original;
    }

    get isXml(): boolean {
        return this.file.name.toLowerCase().endsWith('.xml');
    }
}

function isBlank(s: string | null | undefined): s is null | undefined | '' {
    return s === null || s === undefined || s.trim().length === 0;
}

function sorted(set: Iterable<string>): string[] {
    return [...set].sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));
}

/**
 * Collects the files, resolves the placeholders and applies the overrides. Writes NOTHING to disk.
 * `secrets` is called at most ONCE, and only if the unprotected files contain at least one
 * placeholder and usePam is on.
 */
export async function resolve(req: ResolveRequest, secrets: SecretsLoader): Promise<Resolution> {
    const layout = req.layout;
    const usePam = req.usePam ?? true;
    const addIfMissing = req.addIfMissing ?? false;
    const valuesName = req.valuesName ?? 'the vault';
    checkTarget(layout.root, req.targetDir);

    const envs = environments(layout);
    const env = envs.find(e => equalsIgnoreCase(e, req.env));
    if (env === undefined) {
        throw new ConfigException(`Environment not found: ${req.env}. Available: ${envs.join(', ')}`);
    }
    const all = instances(layout, env);
    let instance: string | null;
    if (isBlank(req.instance)) {
        instance = all.length > 0 ? all[0] : null;
    } else {
        const wanted = req.instance as string;
        const hit = all.find(i => equalsIgnoreCase(i, wanted));
        if (hit === undefined) {
            throw new ConfigException(`Instance not found: ${req.instance}. Available: ${all.join(', ')}`);
        }
        instance = hit;
    }

    const warnings: string[] = [];
    const collected = collect(layout, env, instance, warnings);
    const filter = new ProtectionFilter(req.protectedPatterns ?? []);
    const protectedFiles = collected.filter(f => filter.isProtected(f.name));
    const active = collected.filter(f => !filter.isProtected(f.name));

    // Protected files have left the list here: they are not even read.
    const work = active.map(f => new Work(f, raw(fs.readFileSync(f.path))));

    const keySet = new Set<string>();
    for (const w of work) for (const k of placeholderKeys(w.original)) keySet.add(k);
    const keys = sorted(keySet);

    let secretMap: ReadonlyMap<string, string> = new Map();
    let pamError: string | null = null;
    let pamUsed = false;
    if (keys.length > 0 && usePam) {
        try {
            secretMap = await secrets();
            pamUsed = true;
        } catch (e) {
            if (!(e instanceof PamException)) throw e;
            pamError = e.message;
        }
    }
    const has = (k: string): boolean => {
        const v = secretMap.get(k);
        return v !== undefined && v !== '';
    };

    const missingSet = new Set<string>();
    for (const w of work) {
        const r = substitute(w.original, secretMap);
        w.text = r.text;
        w.found = r.found;
        w.replaced = r.replaced;
        for (const k of r.missing) missingSet.add(k);
        for (const line of w.original.split('\n')) {
            const kv = parseKeyValues(line)[0];
            if (kv === undefined) continue;
            const lineKeys = placeholderKeys(kv[1]);
            if (lineKeys.length === 0) continue;
            w.sources.set(kv[0], lineKeys.every(has) ? Source.PAM : Source.PAM_MISSING);
        }
    }
    const missing = sorted(missingSet);
    if (pamUsed && missing.length > 0) {
        warnings.push(`These keys are not in ${valuesName}: ${missing.join(', ')}. They were left as placeholders in the files.`);
    }

    const overridden = new Set<string>();
    const applyEntry = (entry: OverrideEntry, source: Source): void => {
        const key = entry.key.trim();
        if (key.length === 0) return;
        const named = !isBlank(entry.file);
        const fileName = named ? (entry.file as string).trim() : '';
        const targets = named ? work.filter(w => equalsIgnoreCase(w.file.name, fileName)) : work.filter(w => !w.isXml);
        if (named && targets.length === 0) {
            warnings.push(`Target file '${entry.file}' for '${key}' does not exist or is protected.`);
            return;
        }
        let hits = 0;
        for (const w of targets) {
            const r = applyOverride(w.text, key, entry.value);
            if (r.count > 0) {
                w.text = r.text;
                w.sources.set(key, source);
                hits += r.count;
            }
        }
        if (hits > 0) {
            overridden.add(key);
            return;
        }
        if (!addIfMissing) {
            warnings.push(`'${key}' is not in any file (typo?)`);
            return;
        }
        // "Add if missing": to the named file, otherwise to the single file that comes from the instance folder.
        let dest: Work | undefined;
        if (named) {
            dest = targets[0];
        } else {
            const candidates = work.filter(w => w.file.fromInstance && !w.isXml);
            dest = candidates.length === 1 ? candidates[0] : undefined;
        }
        if (dest === undefined) {
            warnings.push(`'${key}' is not in any file; specify a target file to add it.`);
            return;
        }
        dest.text = appendOverride(dest.text, key, entry.value);
        dest.sources.set(key, source);
        overridden.add(key);
        warnings.push(`'${key}' was appended to ${dest.file.name}.`);
    };
    for (const entry of req.tableOverrides ?? []) applyEntry(entry, Source.TABLE);
    for (const [k, v] of req.localOverrides ?? new Map<string, string>()) applyEntry({ key: k, value: v }, Source.LOCAL);

    const target = req.targetDir;
    const files: ResolvedFile[] = [];
    const settings: SettingRow[] = [];
    for (const w of work) {
        const out = rawBytes(w.text);
        const t = path.join(target, w.file.name);
        const existing = isRegularFile(t) ? fs.readFileSync(t) : null;
        const same = existing !== null && existing.equals(out);
        const stats = existing !== null && !same ? lineDiffStats(existing, out) : { same: 0, changed: 0 };
        files.push(new ResolvedFile(
            w.file.name, w.file.path, t, same ? FileStatus.UNCHANGED : FileStatus.WRITE,
            out, existing, w.found, w.replaced, stats.same, stats.changed,
        ));
        if (!w.isXml) {
            for (const [k, v] of parseKeyValues(w.text)) {
                settings.push({ file: w.file.name, key: k, value: decodeValue(v), source: w.sources.get(k) ?? Source.REPO });
            }
        }
    }
    for (const p of protectedFiles) {
        files.push(new ResolvedFile(p.name, p.path, path.join(target, p.name), FileStatus.PROTECTED, null, null, 0, 0, 0, 0));
    }
    files.sort((a, b) => {
        const x = a.name.toLowerCase();
        const y = b.name.toLowerCase();
        return x < y ? -1 : x > y ? 1 : 0;
    });

    return new Resolution(
        layout.root, env, instance, target, files, settings,
        new Set(keys), work.reduce((sum, w) => sum + w.found, 0),
        pamUsed ? new Set(keys.filter(k => !missingSet.has(k))) : new Set(),
        new Set(missing), overridden, warnings, pamError, pamUsed,
    );
}

/** Raw settings in the repository ("file/KEY" -> value). Used for the branch comparison. */
export function repoSettings(layout: RepoLayout, env: string, instance: string | null | undefined): Map<string, string> {
    const map = new Map<string, string>();
    let isDir = false;
    try {
        isDir = fs.statSync(path.join(layout.root, env)).isDirectory();
    } catch {
        isDir = false;
    }
    if (!isDir) return map;
    for (const f of collect(layout, env, instance, [])) {
        if (f.name.toLowerCase().endsWith('.xml')) continue;
        for (const [k, v] of parseKeyValues(raw(fs.readFileSync(f.path)))) map.set(`${f.name}/${k}`, decodeValue(v));
    }
    return map;
}

function two(n: number): string {
    return n < 10 ? '0' + n : String(n);
}

/** yyyyMMdd-HHmm in local time. */
export function backupStamp(now: Date): string {
    return `${now.getFullYear()}${two(now.getMonth() + 1)}${two(now.getDate())}-${two(now.getHours())}${two(now.getMinutes())}`;
}

function removeIfExists(p: string): void {
    try {
        fs.unlinkSync(p);
    } catch (e) {
        if ((e as NodeJS.ErrnoException).code !== 'ENOENT') throw e;
    }
}

/**
 * Writes only the files whose content changed. Writes to a temporary file first and then moves it
 * (no half-written file is left behind); after writing, reads the file back and verifies the bytes.
 */
export function write(res: Resolution, backup: boolean, now: Date = new Date()): WriteReport {
    checkTarget(res.root, res.targetDir);
    const written: string[] = [];
    const backups: string[] = [];
    const todo = res.files.filter(f => f.status === FileStatus.WRITE);
    if (todo.length === 0) return { written, backups };
    fs.mkdirSync(res.targetDir, { recursive: true });
    for (const f of todo) {
        const out = f.output;
        if (out === null) continue;
        if (backup && isRegularFile(f.target)) {
            const dir = path.dirname(f.target);
            const base = `${f.name}.bak-${backupStamp(now)}`;
            let b = path.join(dir, base);
            let i = 2;
            while (fs.existsSync(b)) b = path.join(dir, `${base}-${i++}`);
            fs.copyFileSync(f.target, b, fs.constants.COPYFILE_EXCL);
            try {
                const st = fs.statSync(f.target);
                fs.utimesSync(b, st.atime, st.mtime);
            } catch {
                // the copy itself succeeded; the timestamps are only a convenience
            }
            backups.push(b);
        }
        const tmp = path.join(res.targetDir, `.${f.name}.${randomBytes(8).toString('hex')}.tmp`);
        try {
            fs.writeFileSync(tmp, out, { flag: 'wx' });
            fs.renameSync(tmp, f.target);
        } finally {
            removeIfExists(tmp);
        }
        if (!fs.readFileSync(f.target).equals(out)) {
            removeIfExists(f.target);
            throw new ConfigException(`Write verification failed: ${f.name}. The output was deleted.`);
        }
        written.push(f.name);
    }
    return { written, backups };
}

export interface SummaryOptions {
    readonly prefix?: string;
    readonly branch?: string | null;
    readonly jvmProperty?: string | null;
}

/** Short summary that can be pasted into a bug report. Contains no values. */
export function summaryLines(res: Resolution, report: WriteReport | null, options: SummaryOptions = {}): string[] {
    const prefix = options.prefix ?? '[MyDebug Config]';
    const out: string[] = [];
    out.push([res.env, res.instance, options.branch].filter(x => x !== null && x !== undefined).join(' / '));
    const unchanged = res.count(FileStatus.UNCHANGED);
    const wrote = report !== null ? report.written.length : res.count(FileStatus.WRITE);
    out.push(
        `Files ${report !== null ? 'written' : 'to write'}: ${wrote}, already up to date: ${unchanged}, ` +
        `protected (skipped): ${res.count(FileStatus.PROTECTED)}`,
    );
    out.push(`Placeholders: ${res.placeholderTotal}, keys resolved: ${res.resolvedKeys.size}`);
    out.push(`Settings overridden: ${res.overriddenKeys.size}`);
    if (res.pamError !== null) out.push(`ERROR: ${res.pamError}`);
    for (const w of res.warnings) out.push(`WARNING: ${w}`);
    if (report !== null && report.backups.length > 0) out.push(`Backups created: ${report.backups.length}`);
    if (options.jvmProperty) out.push(options.jvmProperty);
    return out.map(l => `${prefix} ${l}`);
}
