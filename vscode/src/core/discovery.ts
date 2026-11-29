import * as fs from 'fs';
import * as path from 'path';
import { ConfigException, RepoLayout, SourceFile, equalsIgnoreCase, isExcluded } from './model';

function isDirectory(p: string): boolean {
    try {
        return fs.statSync(p).isDirectory();
    } catch {
        return false;
    }
}

export function isRegularFile(p: string): boolean {
    try {
        return fs.statSync(p).isFile();
    } catch {
        return false;
    }
}

function subDirs(dir: string): string[] {
    return fs.readdirSync(dir).filter(n => isDirectory(path.join(dir, n)));
}

function files(dir: string): string[] {
    if (!isDirectory(dir)) return [];
    return fs.readdirSync(dir).filter(n => isRegularFile(path.join(dir, n)));
}

function hasAnyFile(dir: string): boolean {
    for (const n of fs.readdirSync(dir)) {
        const p = path.join(dir, n);
        if (isRegularFile(p)) return true;
        if (isDirectory(p) && hasAnyFile(p)) return true;
    }
    return false;
}

function byCodeUnits(a: string, b: string): number {
    return a < b ? -1 : a > b ? 1 : 0;
}

/** Sub-folders of the root folder; excluded ones, those starting with "." and empty folders are left out. */
export function environments(layout: RepoLayout): string[] {
    if (!isDirectory(layout.root)) throw new ConfigException(`Root folder not found: ${layout.root}`);
    return subDirs(layout.root)
        .filter(n => !isExcluded(layout, n) && hasAnyFile(path.join(layout.root, n)))
        .sort(byCodeUnits);
}

/** Sub-folders of the environment, except the common folder. */
export function instances(layout: RepoLayout, env: string): string[] {
    const envDir = path.join(layout.root, env);
    if (!isDirectory(envDir)) return [];
    return subDirs(envDir)
        .filter(n => !equalsIgnoreCase(n, layout.commonDir) && !n.startsWith('.'))
        .sort(byCodeUnits);
}

/** Common + instance files as a flat list. If a name exists in both, the instance wins and a warning is added. */
export function collect(layout: RepoLayout, env: string, instance: string | null | undefined, warnings: string[]): SourceFile[] {
    const envDir = path.join(layout.root, env);
    const byName = new Map<string, SourceFile>();
    const commonDir = path.join(envDir, layout.commonDir);
    for (const n of files(commonDir)) {
        byName.set(n.toLowerCase(), { name: n, path: path.join(commonDir, n), fromInstance: false });
    }
    if (instance !== null && instance !== undefined) {
        const instanceDir = path.join(envDir, instance);
        for (const n of files(instanceDir)) {
            if (byName.has(n.toLowerCase())) {
                warnings.push(`'${n}' exists in both ${layout.commonDir} and ${instance}; ${instance} was used.`);
            }
            byName.set(n.toLowerCase(), { name: n, path: path.join(instanceDir, n), fromInstance: true });
        }
    }
    return [...byName.values()].sort((a, b) => byCodeUnits(a.name.toLowerCase(), b.name.toLowerCase()));
}

export function escapeRegex(text: string): string {
    return text.replace(/[\\^$.*+?()[\]{}|\-\/]/g, '\\$&');
}

/** Protection by file name or * ? patterns. A protected file is never opened and never written. */
export class ProtectionFilter {
    private readonly regexes: RegExp[];

    constructor(patterns: readonly string[]) {
        this.regexes = patterns
            .map(p => p.trim())
            .filter(p => p.length > 0)
            .map(glob => {
                let source = '';
                for (const c of glob) {
                    if (c === '*') source += '[\\s\\S]*';
                    else if (c === '?') source += '[\\s\\S]';
                    else source += escapeRegex(c);
                }
                return new RegExp(`^(?:${source})$`, 'i');
            });
    }

    isProtected(fileName: string): boolean {
        return this.regexes.some(r => r.test(fileName));
    }
}

/** Real path of the nearest existing parent folder + the remaining part. */
export function normalize(p: string): string {
    const abs = path.resolve(p);
    let existing = abs;
    while (!fs.existsSync(existing)) {
        const parent = path.dirname(existing);
        if (parent === existing) return abs;
        existing = parent;
    }
    try {
        return path.resolve(fs.realpathSync.native(existing), path.relative(existing, abs));
    } catch {
        return abs;
    }
}

/** True if child is parent itself or lies below it (compared component by component). */
export function isInside(parent: string, child: string): boolean {
    const rel = path.relative(parent, child);
    if (rel === '') return true;
    return rel !== '..' && !rel.startsWith('..' + path.sep) && !path.isAbsolute(rel);
}

/** The write target cannot be inside the root folder (or be the root folder itself). */
export function checkTarget(root: string, target: string): void {
    if (isInside(normalize(root), normalize(target))) {
        throw new ConfigException('The write target cannot be inside the root folder.');
    }
}
