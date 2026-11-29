import * as fs from 'fs';
import * as path from 'path';
import { execFile } from 'child_process';

export class GitException extends Error {
    constructor(message: string) {
        super(message);
        this.name = 'GitException';
    }
}

export class BranchInfo {
    constructor(readonly name: string, readonly date: string, readonly current: boolean) {}

    get group(): string {
        if (this.name.startsWith('release/')) return 'release';
        if (this.name.startsWith('feature/')) return 'feature';
        return 'other';
    }
}

const GROUP_ORDER = ['release', 'feature', 'other'];

/** By group (release / feature / other), then newest to oldest by date. */
export function sortBranches(branches: readonly BranchInfo[]): BranchInfo[] {
    return branches
        .map((b, i) => ({ b, i }))
        .sort((x, y) => {
            const g = GROUP_ORDER.indexOf(x.b.group) - GROUP_ORDER.indexOf(y.b.group);
            if (g !== 0) return g;
            if (x.b.date !== y.b.date) return x.b.date < y.b.date ? 1 : -1;
            return x.i - y.i;
        })
        .map(x => x.b);
}

function exec(dir: string, args: string[]): Promise<string> {
    return new Promise<string>((resolve, reject) => {
        execFile(
            'git', args,
            {
                cwd: dir, env: { ...process.env, GIT_TERMINAL_PROMPT: '0' }, encoding: 'utf8',
                maxBuffer: 64 * 1024 * 1024, windowsHide: true,
            },
            (error, stdout, stderr) => {
                if (error === null) {
                    resolve(stdout);
                    return;
                }
                const e = error as NodeJS.ErrnoException;
                if (typeof e.code === 'string') {
                    reject(new GitException('Could not run git (is git on the PATH?).'));
                    return;
                }
                const out = (String(stdout ?? '') + String(stderr ?? '')).trim();
                reject(new GitException(`git ${args[0]} failed: ${out.slice(-600)}`));
            },
        );
    });
}

/**
 * The root folder may be a repository OTHER than the open workspace, so the git command line is used
 * (it does not depend on the editor's own repository mapping). Only fetch / checkout / stash / fast-forward are performed.
 */
export class GitClient {
    constructor(private readonly dir: string) {}

    isRepo(): boolean {
        return fs.existsSync(path.join(this.dir, '.git'));
    }

    async currentBranch(): Promise<string> {
        return (await this.run('rev-parse', '--abbrev-ref', 'HEAD')).trim();
    }

    async fetchPrune(): Promise<void> {
        await this.run('fetch', '--prune');
    }

    async isDirty(): Promise<boolean> {
        return (await this.run('status', '--porcelain')).trim().length > 0;
    }

    async stash(): Promise<void> {
        await this.run('stash', 'push', '--include-untracked');
    }

    async checkout(branch: string): Promise<void> {
        await this.run('checkout', branch);
    }

    /**
     * Brings the current branch up to its upstream, fast-forward only (never creates a merge commit).
     * Returns true if new commits were pulled in, false if it was already up to date or has no upstream.
     */
    async fastForward(): Promise<boolean> {
        let upstream: string;
        try {
            upstream = (await this.run('rev-parse', '--abbrev-ref', '--symbolic-full-name', '@{u}')).trim();
        } catch (e) {
            if (e instanceof GitException) return false;
            throw e;
        }
        const before = (await this.run('rev-parse', 'HEAD')).trim();
        await this.run('merge', '--ff-only', upstream);
        return (await this.run('rev-parse', 'HEAD')).trim() !== before;
    }

    /** Local + origin branches, newest to oldest by last commit date. */
    async branches(): Promise<BranchInfo[]> {
        const current = await this.currentBranch();
        const out = await this.run(
            'for-each-ref', '--sort=-committerdate',
            '--format=%(refname)%09%(committerdate:short)', 'refs/heads', 'refs/remotes',
        );
        const seen = new Map<string, BranchInfo>();
        for (const line of out.split(/\r\n|\n|\r/)) {
            const parts = line.trim().split('\t');
            if (parts.length < 2) continue;
            const ref = parts[0];
            let name: string;
            if (ref.startsWith('refs/heads/')) {
                name = ref.substring('refs/heads/'.length);
            } else if (ref.startsWith('refs/remotes/')) {
                const rest = ref.substring('refs/remotes/'.length);
                const slash = rest.indexOf('/');
                name = slash < 0 ? rest : rest.substring(slash + 1);
            } else {
                continue;
            }
            if (name === 'HEAD' || seen.has(name)) continue;
            seen.set(name, new BranchInfo(name, parts[1], name === current));
        }
        return [...seen.values()];
    }

    private run(...args: string[]): Promise<string> {
        return exec(this.dir, args);
    }
}

export interface SettingsDiffRow {
    readonly key: string;
    readonly before: string | null;
    readonly after: string | null;
    readonly kind: 'ADDED' | 'REMOVED' | 'CHANGED';
}

export function settingsDiff(before: ReadonlyMap<string, string>, after: ReadonlyMap<string, string>): SettingsDiffRow[] {
    const keys = [...new Set([...before.keys(), ...after.keys()])].sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));
    const rows: SettingsDiffRow[] = [];
    for (const k of keys) {
        const b = before.get(k) ?? null;
        const a = after.get(k) ?? null;
        if (b === a) continue;
        rows.push({ key: k, before: b, after: a, kind: b === null ? 'ADDED' : a === null ? 'REMOVED' : 'CHANGED' });
    }
    return rows;
}
