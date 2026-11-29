import * as vscode from 'vscode';
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { createHash } from 'crypto';
import {
    ConfigException, GitClient, ManualJsonProvider, OverrideEntry, PamHttpProvider, RepoLayout, Resolution, SecretCache,
    WriteReport, environments, instances, isRegularFile, parseProperties, repoLayout, resolve, write,
} from './core';

const SECRET_VAULT_URL = 'mydebugConfig.vaultUrl';
const SECRET_MANUAL_VALUES = 'mydebugConfig.manualValues';
const STATE_ENV = 'lastEnv';
const STATE_INSTANCE = 'lastInstance';
const STATE_SHOW_VALUES = 'showValues';

export interface Selection {
    readonly envs: string[];
    readonly env: string | null;
    readonly instances: string[];
    readonly instance: string | null;
}

/** Orchestrator: turns the settings into the input of the core library. The core logic does not live here. */
export class ConfigService {
    /** Secrets belong to the environment, not to the branch: there is one cache and it is not reset when the branch changes. */
    private readonly cache = new SecretCache();

    constructor(private readonly context: vscode.ExtensionContext) {}

    private cfg(): vscode.WorkspaceConfiguration {
        return vscode.workspace.getConfiguration('mydebugConfig');
    }

    private text(name: string, fallback = ''): string {
        const v = this.cfg().get<unknown>(name);
        return typeof v === 'string' ? v : fallback;
    }

    private integer(name: string, fallback: number, minimum: number): number {
        const v = this.cfg().get<unknown>(name);
        return typeof v === 'number' && Number.isFinite(v) && v >= minimum ? Math.floor(v) : fallback;
    }

    /** A setting that holds a path: ~ and ${workspaceFolder} are expanded, a relative path starts at the first workspace folder. */
    private pathSetting(name: string): string {
        let p = this.text(name).trim();
        if (p.length === 0) return '';
        const folder = vscode.workspace.workspaceFolders?.[0]?.uri.fsPath;
        if (folder !== undefined) p = p.split('${workspaceFolder}').join(folder);
        p = p.split('${userHome}').join(os.homedir());
        if (p === '~' || p.startsWith('~/') || p.startsWith('~\\')) p = path.join(os.homedir(), p.substring(1));
        if (!path.isAbsolute(p) && folder !== undefined) p = path.join(folder, p);
        return path.resolve(p);
    }

    get manual(): boolean {
        return this.text('valuesSource', 'vault') === 'manual';
    }

    get backup(): boolean {
        return this.cfg().get<unknown>('backup') !== false;
    }

    get jvmProperty(): string {
        return this.text('jvmProperty', 'app.dir').trim();
    }

    rootPath(): string {
        const r = this.pathSetting('rootFolder');
        if (r.length === 0) throw new ConfigException('Root folder is not set. Set "mydebugConfig.rootFolder" in the settings.');
        return r;
    }

    layout(): RepoLayout {
        const excluded = this.text('excludedFolders', '.git, .idea').split(',').map(s => s.trim()).filter(s => s.length > 0);
        const common = this.text('commonFolder', 'common').trim();
        return repoLayout(this.rootPath(), excluded, common.length > 0 ? common : 'common');
    }

    /** The application folder, or an empty string if it is not set. */
    appDir(): string {
        return this.pathSetting('applicationFolder');
    }

    targetDir(): string {
        const base = this.appDir();
        if (base.length === 0) {
            throw new ConfigException('Target (application folder) is not set. Set "mydebugConfig.applicationFolder" in the settings.');
        }
        const sub = this.text('configSubPath').trim();
        return sub.length === 0 ? base : path.resolve(base, sub);
    }

    git(): GitClient {
        return new GitClient(this.rootPath());
    }

    async currentBranch(): Promise<string | null> {
        try {
            const git = this.git();
            return git.isRepo() ? await git.currentBranch() : null;
        } catch {
            return null;
        }
    }

    // ---- remembered selection ----

    get lastEnv(): string {
        return this.context.workspaceState.get<string>(STATE_ENV, '');
    }

    get lastInstance(): string {
        return this.context.workspaceState.get<string>(STATE_INSTANCE, '');
    }

    async remember(env: string, instance: string): Promise<void> {
        await this.context.workspaceState.update(STATE_ENV, env);
        await this.context.workspaceState.update(STATE_INSTANCE, instance);
    }

    get showValues(): boolean {
        return this.context.workspaceState.get<boolean>(STATE_SHOW_VALUES, true);
    }

    async setShowValues(on: boolean): Promise<void> {
        await this.context.workspaceState.update(STATE_SHOW_VALUES, on);
    }

    /** The environment / instance lists of the root folder and the remembered (or first) entry of each. */
    selection(): Selection {
        const layout = this.layout();
        const envs = environments(layout);
        const env = envs.length === 0 ? null : envs.includes(this.lastEnv) ? this.lastEnv : envs[0];
        const list = env === null ? [] : instances(layout, env);
        const instance = list.length === 0 ? null : list.includes(this.lastInstance) ? this.lastInstance : list[0];
        return { envs, env, instances: list, instance };
    }

    // ---- secrets ----

    async vaultUrl(): Promise<string> {
        return (await this.context.secrets.get(SECRET_VAULT_URL)) ?? '';
    }

    async setVaultUrl(url: string): Promise<void> {
        await this.context.secrets.store(SECRET_VAULT_URL, url);
        this.cache.clear();
    }

    async manualValues(): Promise<string> {
        return (await this.context.secrets.get(SECRET_MANUAL_VALUES)) ?? '';
    }

    async setManualValues(json: string): Promise<void> {
        await this.context.secrets.store(SECRET_MANUAL_VALUES, json);
    }

    async clearSecrets(): Promise<void> {
        await this.context.secrets.delete(SECRET_VAULT_URL);
        await this.context.secrets.delete(SECRET_MANUAL_VALUES);
        this.cache.clear();
    }

    dataField(): string {
        return this.text('dataField');
    }

    private async vaultProvider(): Promise<{ provider: PamHttpProvider; cacheKey: string }> {
        const url = await this.vaultUrl();
        const dataField = this.dataField();
        const truststore = this.pathSetting('truststore');
        const provider = new PamHttpProvider({
            url, dataField,
            connectTimeoutMs: this.integer('connectTimeoutMs', 5000, 1),
            readTimeoutMs: this.integer('readTimeoutMs', 15000, 1),
            truststore: truststore.length > 0 ? truststore : null,
        });
        // The cache key identifies the address without keeping the address itself around a second time.
        return { provider, cacheKey: createHash('sha256').update(url + '\u0000' + dataField).digest('hex') };
    }

    /** The key -> value map of the selected source. `refresh` ignores the cache. */
    async fetchSecrets(refresh: boolean): Promise<Map<string, string>> {
        if (this.manual) return new ManualJsonProvider(await this.manualValues(), this.dataField()).fetch();
        const { provider, cacheKey } = await this.vaultProvider();
        return this.cache.get(cacheKey, this.integer('cacheMinutes', 25, 0), refresh, () => provider.fetch());
    }

    /** Always asks the source; used by "Test Connection / Check Values". */
    async testSecrets(): Promise<Map<string, string>> {
        if (this.manual) return new ManualJsonProvider(await this.manualValues(), this.dataField()).fetch();
        return (await this.vaultProvider()).provider.fetch();
    }

    // ---- resolve and write ----

    private tableOverrides(): OverrideEntry[] {
        const rows = this.cfg().get<unknown>('overrides');
        if (!Array.isArray(rows)) return [];
        const out: OverrideEntry[] = [];
        for (const row of rows as unknown[]) {
            if (typeof row !== 'object' || row === null) continue;
            const r = row as Record<string, unknown>;
            const key = typeof r.key === 'string' ? r.key.trim() : '';
            if (key.length === 0) continue;
            const value = typeof r.value === 'string' ? r.value : r.value === undefined || r.value === null ? '' : String(r.value);
            const file = typeof r.file === 'string' ? r.file.trim() : '';
            out.push({ key, value, file: file.length > 0 ? file : null });
        }
        return out;
    }

    private protectedPatterns(): string[] {
        const rows = this.cfg().get<unknown>('protectedPatterns');
        return Array.isArray(rows) ? (rows as unknown[]).filter((p): p is string => typeof p === 'string') : [];
    }

    async resolve(env: string, instance: string | null, usePam: boolean, refresh: boolean): Promise<Resolution> {
        const extraWarnings: string[] = [];
        let local = new Map<string, string>();
        const overridesFile = this.pathSetting('overridesFile');
        if (overridesFile.length > 0) {
            if (isRegularFile(overridesFile)) local = parseProperties(fs.readFileSync(overridesFile, 'utf8'));
            else extraWarnings.push(`Overrides file not found: ${overridesFile}`);
        }
        const res = await resolve(
            {
                layout: this.layout(), env, instance, targetDir: this.targetDir(),
                protectedPatterns: this.protectedPatterns(), tableOverrides: this.tableOverrides(), localOverrides: local,
                addIfMissing: this.cfg().get<unknown>('addIfMissing') === true, usePam,
                valuesName: this.manual ? 'the manual values' : 'the vault',
            },
            () => this.fetchSecrets(refresh),
        );
        res.warnings.unshift(...extraWarnings);
        return res;
    }

    write(res: Resolution, backup: boolean): WriteReport {
        return write(res, backup);
    }
}
