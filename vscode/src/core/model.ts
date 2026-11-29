/** An expected error that is shown to the user. */
export class ConfigException extends Error {
    constructor(message: string) {
        super(message);
        this.name = 'ConfigException';
    }
}

/** Layout of the source repository: root/<env>/<common>/... and root/<env>/<instance>/... */
export interface RepoLayout {
    readonly root: string;
    readonly excluded: readonly string[];
    readonly commonDir: string;
}

export const DEFAULT_EXCLUDED: readonly string[] = ['.git', '.idea'];

export function repoLayout(root: string, excluded: readonly string[] = DEFAULT_EXCLUDED, commonDir = 'common'): RepoLayout {
    return { root, excluded, commonDir };
}

export function equalsIgnoreCase(a: string, b: string): boolean {
    return a === b || a.toLowerCase() === b.toLowerCase() || a.toUpperCase() === b.toUpperCase();
}

export function isExcluded(layout: RepoLayout, name: string): boolean {
    return name.startsWith('.') || layout.excluded.some(e => equalsIgnoreCase(e, name));
}

export interface SourceFile {
    readonly name: string;
    readonly path: string;
    readonly fromInstance: boolean;
}

/** Key-level override. If file is empty, the key is looked up in all non-XML files. */
export interface OverrideEntry {
    readonly key: string;
    readonly value: string;
    readonly file?: string | null;
}

export enum Source {
    REPO = 'REPO',
    PAM = 'PAM',
    PAM_MISSING = 'PAM_MISSING',
    TABLE = 'TABLE',
    LOCAL = 'LOCAL',
}

const SOURCE_LABELS: Record<Source, string> = {
    [Source.REPO]: 'REPO',
    [Source.PAM]: 'PAM',
    [Source.PAM_MISSING]: 'PAM ✗',
    [Source.TABLE]: 'OVERRIDE',
    [Source.LOCAL]: 'LOCAL',
};

/** Label shown in the SOURCE column. With manual values the vault labels read MANUAL / MANUAL ✗. */
export function sourceLabel(source: Source, manualValues = false): string {
    if (manualValues && source === Source.PAM) return 'MANUAL';
    if (manualValues && source === Source.PAM_MISSING) return 'MANUAL ✗';
    return SOURCE_LABELS[source];
}

export interface SettingRow {
    readonly file: string;
    readonly key: string;
    readonly value: string;
    readonly source: Source;
}

export enum FileStatus {
    WRITE = 'WRITE',
    UNCHANGED = 'UNCHANGED',
    PROTECTED = 'PROTECTED',
}

export class ResolvedFile {
    constructor(
        readonly name: string,
        readonly source: string,
        readonly target: string,
        readonly status: FileStatus,
        /** Bytes to write. Null for a protected file (the file is never opened). */
        readonly output: Buffer | null,
        /** Current content in the target; null if the file does not exist or is protected. */
        readonly existing: Buffer | null,
        readonly placeholders: number,
        readonly replaced: number,
        readonly sameLines: number,
        readonly changedLines: number,
    ) {}

    get detail(): string {
        switch (this.status) {
            case FileStatus.PROTECTED:
                return '(protected)';
            case FileStatus.UNCHANGED:
                return 'no changes';
            default:
                return this.existing === null ? 'new file' : `${this.sameLines} lines same, ${this.changedLines} changed`;
        }
    }

    /** Label used in the preview and by the command line. */
    get statusLabel(): string {
        return this.status === FileStatus.PROTECTED ? 'SKIP' : this.status;
    }
}

export interface ResolveRequest {
    readonly layout: RepoLayout;
    readonly env: string;
    readonly instance?: string | null;
    readonly targetDir: string;
    readonly protectedPatterns?: readonly string[];
    readonly tableOverrides?: readonly OverrideEntry[];
    readonly localOverrides?: ReadonlyMap<string, string>;
    readonly addIfMissing?: boolean;
    readonly usePam?: boolean;
    /** Where the placeholder values come from; only used in messages. */
    readonly valuesName?: string;
}

export class Resolution {
    constructor(
        readonly root: string,
        readonly env: string,
        readonly instance: string | null,
        readonly targetDir: string,
        readonly files: ResolvedFile[],
        readonly settings: SettingRow[],
        /** Distinct placeholder keys found in the files. */
        readonly placeholderKeys: Set<string>,
        readonly placeholderTotal: number,
        readonly resolvedKeys: Set<string>,
        readonly missingKeys: Set<string>,
        readonly overriddenKeys: Set<string>,
        readonly warnings: string[],
        /** Error text if PAM was contacted but the request failed. */
        readonly pamError: string | null,
        readonly pamUsed: boolean,
    ) {}

    get hasChanges(): boolean {
        return this.files.some(f => f.status === FileStatus.WRITE);
    }

    count(status: FileStatus): number {
        return this.files.filter(f => f.status === status).length;
    }
}

export interface WriteReport {
    readonly written: string[];
    readonly backups: string[];
}
