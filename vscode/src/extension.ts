import * as vscode from 'vscode';
import * as fs from 'fs';
import {
    BranchInfo, ConfigException, GitException, ManualJsonProvider, PamException, Resolution, SettingRow, SettingsDiffRow,
    Source, WriteReport, repoSettings, settingsDiff, sortBranches, sourceLabel, summaryLines,
} from './core';
import { ConfigService } from './service';
import { PendingPreview, PreviewController, showSettingsDiff, webviewPage } from './panels';
import { LaunchIntegration } from './launch';

const TITLE = 'MyDebug Config';
const EMPTY_TEXT = 'Pick an environment and instance, then Resolve and Write';
const MASK = '••••••••';

export function message(e: unknown): string {
    return e instanceof Error ? e.message : String(e);
}

/** Errors the user is expected to run into; anything else is a bug and is reported with its text as well. */
function isExpected(e: unknown): boolean {
    return e instanceof ConfigException || e instanceof GitException || e instanceof PamException;
}

export interface DisplayRow {
    readonly key: string;
    readonly file: string;
    readonly source: string;
    readonly value: string;
    /** Source without the vault / manual wording; used for the colour only. */
    readonly kind: string;
}

export interface BranchSwitchResult {
    readonly what: string;
    readonly pulled: boolean;
    readonly pullWarning: string | null;
    readonly rows: SettingsDiffRow[];
}

export interface ResolveOutcome {
    readonly written: string[];
    readonly backups: string[];
    readonly lines: string[];
}

/** The working screen and everything the commands do. */
export class Controller implements vscode.WebviewViewProvider {
    readonly service: ConfigService;
    readonly preview: PreviewController;
    readonly output: vscode.OutputChannel;

    private view: vscode.WebviewView | undefined;
    private rows: SettingRow[] = [];
    private rowsManual = false;
    private status = '';
    private branch = '-';

    constructor(private readonly context: vscode.ExtensionContext) {
        this.service = new ConfigService(context);
        this.preview = new PreviewController(context);
        this.output = vscode.window.createOutputChannel(TITLE);
        context.subscriptions.push(this.output);
    }

    // ---- view ----

    resolveWebviewView(view: vscode.WebviewView): void {
        this.view = view;
        const media = vscode.Uri.joinPath(this.context.extensionUri, 'media');
        view.webview.options = { enableScripts: true, localResourceRoots: [media] };
        view.webview.html = webviewPage(view.webview, media, 'view', `
<div class="bar">
  <span id="branch">Branch: -</span>
  <button data-cmd="refreshBranch">Refresh / Branch…</button>
  <span class="gap"></span>
  <label for="env">Environment:</label> <select id="env"></select>
  <label for="instance">Instance:</label> <select id="instance"></select>
</div>
<div class="bar">
  <button class="primary" data-cmd="resolveAndWrite">Resolve and Write</button>
  <button data-cmd="resolveWithoutPam">Resolve Without PAM</button>
  <button data-cmd="refetch" title="Ignores the cache and fetches from the vault again">Refetch from PAM</button>
  <button data-cmd="openOutput">Open Output</button>
  <label class="check"><input type="checkbox" id="showValues"> Show values</label>
</div>
<div class="status" id="status"></div>
<div class="scroll">
<table>
<thead><tr><th class="sortable" data-title="SETTING">SETTING</th><th class="sortable" data-title="FILE">FILE</th><th class="sortable" data-title="SOURCE">SOURCE</th><th class="sortable" data-title="VALUE">VALUE</th></tr></thead>
<tbody id="rows"></tbody>
</table>
<div class="empty" id="empty">${EMPTY_TEXT}</div>
</div>`, 'view.js');
        view.webview.onDidReceiveMessage((m: { type?: string; command?: string; value?: unknown }) => {
            switch (m.type) {
                case 'ready':
                    void this.reload();
                    break;
                case 'command':
                    if (['refreshBranch', 'resolveAndWrite', 'resolveWithoutPam', 'refetch', 'openOutput'].includes(String(m.command))) {
                        void vscode.commands.executeCommand('mydebugConfig.' + m.command);
                    }
                    break;
                case 'env':
                    this.select(String(m.value), undefined).catch(() => this.post());
                    break;
                case 'instance':
                    this.select(undefined, String(m.value)).catch(() => this.post());
                    break;
                case 'showValues':
                    void this.setShowValues(m.value === true);
                    break;
            }
        });
        view.onDidDispose(() => {
            if (this.view === view) this.view = undefined;
        });
    }

    /** The rows as the view shows them: with "Show values" off, everything that is not a plain repository value is masked. */
    displayRows(): DisplayRow[] {
        const show = this.service.showValues;
        return this.rows.map(r => ({
            key: r.key,
            file: r.file,
            source: sourceLabel(r.source, this.rowsManual),
            kind: r.source,
            value: r.source === Source.PAM_MISSING ? `UNRESOLVED  (${r.value})` : !show && r.source !== Source.REPO ? MASK : r.value,
        }));
    }

    private post(): void {
        let envs: string[] = [];
        let env: string | null = null;
        let list: string[] = [];
        let instance: string | null = null;
        let status = this.status;
        try {
            const s = this.service.selection();
            ({ envs, env, instance } = s);
            list = s.instances;
            if (status.length === 0 && envs.length > 0) status = `${envs.length} environments found.`;
        } catch (e) {
            status = message(e);
        }
        void this.view?.webview.postMessage({
            type: 'state',
            state: {
                branch: this.branch, envs, env, instances: list, instance, status,
                showValues: this.service.showValues, rows: this.displayRows(),
            },
        });
    }

    /** Rescans the environment / instance lists from the root folder. */
    async reload(): Promise<void> {
        this.post();
        // The git process runs in the background; the label follows when it answers.
        this.branch = (await this.service.currentBranch()) ?? '-';
        this.post();
    }

    private setStatus(text: string): void {
        this.status = text;
        this.post();
    }

    async setShowValues(on: boolean): Promise<void> {
        await this.service.setShowValues(on);
        this.post();
    }

    /** Remembers the environment and / or the instance; an instance that does not exist in the environment falls back to the first one. */
    async select(env: string | undefined, instance: string | undefined): Promise<void> {
        const current = this.service.selection();
        const nextEnv = env ?? current.env ?? '';
        await this.service.remember(nextEnv, instance ?? (env === undefined ? current.instance ?? '' : ''));
        const after = this.service.selection();
        await this.service.remember(after.env ?? '', after.instance ?? '');
        this.status = '';
        this.post();
    }

    async pickSelection(): Promise<void> {
        let current;
        try {
            current = this.service.selection();
        } catch (e) {
            void vscode.window.showErrorMessage(`${TITLE}: ${message(e)}`);
            return;
        }
        if (current.envs.length === 0) {
            void vscode.window.showWarningMessage(`${TITLE}: no environments found in the root folder.`);
            return;
        }
        const env = await vscode.window.showQuickPick(
            current.envs.map(e => ({ label: e, description: e === current.env ? 'current' : undefined })),
            { title: `${TITLE}: Select Environment`, placeHolder: 'Environment' },
        );
        if (env === undefined) return;
        await this.select(env.label, env.label === current.env ? current.instance ?? undefined : undefined);
        const now = this.service.selection();
        if (now.instances.length === 0) return;
        const instance = await vscode.window.showQuickPick(
            now.instances.map(i => ({ label: i, description: i === now.instance ? 'current' : undefined })),
            { title: `${TITLE}: Select Instance (${env.label})`, placeHolder: 'Instance' },
        );
        if (instance !== undefined) await this.select(undefined, instance.label);
    }

    // ---- resolve and write ----

    async resolveAndWrite(usePam: boolean, refresh: boolean): Promise<ResolveOutcome | undefined> {
        let selection;
        try {
            selection = this.service.selection();
        } catch (e) {
            void vscode.window.showErrorMessage(`${TITLE}: ${message(e)}`);
            return undefined;
        }
        const env = selection.env;
        if (env === null) {
            void vscode.window.showWarningMessage(`${TITLE}: ${this.status || 'No environment selected.'}`);
            return undefined;
        }
        await this.service.remember(env, selection.instance ?? '');

        let res: Resolution;
        let branch: string | null;
        try {
            [res, branch] = await vscode.window.withProgress(
                { location: vscode.ProgressLocation.Notification, title: 'Resolving config…' },
                async () => [await this.service.resolve(env, selection.instance, usePam, refresh), await this.service.currentBranch()] as const,
            );
        } catch (e) {
            void vscode.window.showErrorMessage(
                `${TITLE}: ${e instanceof ConfigException ? e.message : 'Could not read file: ' + message(e)}`);
            return undefined;
        }
        this.showResolution(res);

        const decision = await this.preview.open(res, branch, this.service.backup, this.service.manual);
        if (!decision.write) {
            this.setStatus('Preview closed; nothing was written.');
            return undefined;
        }
        return this.write(res, branch, decision.backup);
    }

    /** Fills the table from a resolution. */
    showResolution(res: Resolution): void {
        this.rows = res.settings;
        this.rowsManual = this.service.manual;
        this.post();
    }

    private async write(res: Resolution, branch: string | null, backup: boolean): Promise<ResolveOutcome | undefined> {
        let report: WriteReport;
        try {
            report = await vscode.window.withProgress(
                { location: vscode.ProgressLocation.Notification, title: 'Writing config…' },
                async () => this.service.write(res, backup),
            );
        } catch (e) {
            void vscode.window.showErrorMessage(`${TITLE}: Write Failed. ${message(e)}`);
            return undefined;
        }
        const lines = summaryLines(res, report, { prefix: '', branch }).map(l => l.trim());
        for (const line of lines) this.output.appendLine(`[${TITLE}] ${line}`);
        this.setStatus(lines.slice(0, 4).join('  ·  '));
        const text = `${TITLE}: ${lines.join('  ·  ')}`;
        if (res.pamError !== null || res.warnings.length > 0) void vscode.window.showWarningMessage(text);
        else void vscode.window.showInformationMessage(text);
        return { written: report.written, backups: report.backups, lines };
    }

    async openOutput(): Promise<void> {
        try {
            const dir = this.service.targetDir();
            let exists = false;
            try {
                exists = fs.statSync(dir).isDirectory();
            } catch {
                exists = false;
            }
            if (exists) await vscode.env.openExternal(vscode.Uri.file(dir));
            else void vscode.window.showInformationMessage(`${TITLE}: The target folder does not exist yet: ${dir}`);
        } catch (e) {
            void vscode.window.showErrorMessage(`${TITLE}: ${message(e)}`);
        }
    }

    // ---- branches ----

    /** Fetch, dirty working copy question, branch selection, checkout, fast-forward pull, rescan, diff panel. */
    async refreshBranch(): Promise<void> {
        let info: { branches: BranchInfo[]; dirty: boolean; fetchWarning: string | null } | null;
        try {
            info = await vscode.window.withProgress(
                { location: vscode.ProgressLocation.Notification, title: 'Refreshing config repository…' },
                async progress => {
                    const git = this.service.git();
                    if (!git.isRepo()) return null;
                    progress.report({ message: 'git fetch --prune' });
                    let fetchWarning: string | null = null;
                    try {
                        await git.fetchPrune();
                    } catch (e) {
                        if (!(e instanceof GitException)) throw e;
                        fetchWarning = e.message;
                    }
                    return { dirty: await git.isDirty(), branches: await git.branches(), fetchWarning };
                },
            );
        } catch (e) {
            void this.reload();
            void vscode.window.showErrorMessage(`${TITLE}: ${message(e)}`);
            return;
        }
        void this.reload();
        if (info === null) {
            void vscode.window.showInformationMessage(
                `${TITLE}: The root folder is not a git repository; only the environment list was refreshed.`);
            return;
        }
        if (info.fetchWarning !== null) {
            void vscode.window.showWarningMessage(`${TITLE}: Fetch failed; showing local branch information. ${info.fetchWarning}`);
        }
        const target = await this.pickBranch(info.branches);
        if (target === undefined) return;
        let stash = false;
        if (info.dirty && !target.current) {
            const answer = await vscode.window.showWarningMessage(
                'Working Copy Is Dirty',
                {
                    modal: true,
                    detail: `The working copy of the config repository has uncommitted changes.\nSwitch to branch '${target.name}'?`,
                },
                'Stash', 'Continue Anyway',
            );
            if (answer === undefined) return;
            stash = answer === 'Stash';
        }
        await this.switchBranch(target.name, stash);
    }

    /** Branch picker with a search box: by group (release / feature / other), then newest to oldest by date. */
    private async pickBranch(branches: BranchInfo[]): Promise<BranchInfo | undefined> {
        interface Item extends vscode.QuickPickItem { branch: BranchInfo }
        const items: Item[] = sortBranches(branches).map(b => ({
            branch: b,
            label: (b.current ? '$(check) ' : '$(blank) ') + b.name,
            description: `${b.date}   [${b.group}]`,
            // Choosing the branch you are already on only pulls it.
            detail: b.current ? 'Pull — current branch, fast-forward only' : 'Switch',
        }));
        const pick = vscode.window.createQuickPick<Item>();
        pick.title = `Select Branch (${branches.length})`;
        pick.placeholder = 'Search branches; Enter switches to the branch, or pulls it if it is the current one';
        pick.matchOnDescription = true;
        pick.items = items;
        const current = items.find(i => i.branch.current);
        if (current !== undefined) pick.activeItems = [current];
        return new Promise<BranchInfo | undefined>(resolve => {
            let chosen: BranchInfo | undefined;
            pick.onDidAccept(() => {
                chosen = pick.selectedItems[0]?.branch;
                pick.hide();
            });
            pick.onDidHide(() => {
                pick.dispose();
                resolve(chosen);
            });
            pick.show();
        });
    }

    /** Checkout (unless it is the current branch), fast-forward pull, then the settings of the selected environment before / after. */
    async switchBranch(branch: string, stash: boolean): Promise<BranchSwitchResult | undefined> {
        const env = this.service.lastEnv;
        const instance = this.service.lastInstance;
        let result: BranchSwitchResult;
        try {
            result = await vscode.window.withProgress(
                { location: vscode.ProgressLocation.Notification, title: `Switching branch: ${branch}` },
                async () => {
                    const git = this.service.git();
                    const layout = this.service.layout();
                    const from = await git.currentBranch();
                    const snapshot = (): Map<string, string> =>
                        env.length === 0 ? new Map() : repoSettings(layout, env, instance.length > 0 ? instance : null);
                    const before = snapshot();
                    if (branch !== from) {
                        if (stash) await git.stash();
                        await git.checkout(branch);
                    }
                    // Selecting the current branch only pulls; a fast-forward that is not possible is reported, not forced.
                    let pulled = false;
                    let pullWarning: string | null = null;
                    try {
                        pulled = await git.fastForward();
                    } catch (e) {
                        if (!(e instanceof GitException)) throw e;
                        pullWarning = e.message;
                    }
                    const rows = settingsDiff(before, snapshot());
                    const what = branch !== from
                        ? `${from} → ${branch}` + (pulled ? ' (pulled)' : '')
                        : pulled ? `${branch}: pulled new commits` : `${branch}: already up to date`;
                    return { what, pulled, pullWarning, rows };
                },
            );
        } catch (e) {
            void this.reload();
            void vscode.window.showErrorMessage(`${TITLE}: Could Not Switch Branch. ${message(e)}`);
            return undefined;
        }
        this.status = '';
        void this.reload();
        // The secrets cache is deliberately not reset: secrets belong to the environment, not to the branch.
        if (result.pullWarning !== null) {
            void vscode.window.showWarningMessage(
                `${TITLE}: Could not pull '${branch}' (fast-forward only); the local copy is used as is. ${result.pullWarning}`);
        }
        if (result.rows.length === 0) {
            void vscode.window.showInformationMessage(
                `${TITLE}: ${result.what}; no setting differences in the selected environment. Use "Resolve and Write" to update the target.`);
        } else {
            showSettingsDiff(this.context, `${result.what}      environment: ${env} / ${instance}`, result.rows);
            void vscode.window.showInformationMessage(
                `${TITLE}: ${result.rows.length} settings changed. Use "Resolve and Write" to update the target.`);
        }
        return result;
    }

    // ---- secrets ----

    async testConnection(): Promise<void> {
        const manual = this.service.manual;
        try {
            const map = await vscode.window.withProgress(
                { location: vscode.ProgressLocation.Notification, title: manual ? 'Checking manual values…' : 'Testing PAM connection…' },
                () => this.service.testSecrets(),
            );
            // Key names only: the values are never shown here.
            const names = [...map.keys()].sort();
            void vscode.window.showInformationMessage(
                manual ? 'Manual Values Are Valid' : 'PAM Connection Successful',
                { modal: true, detail: `${names.length} keys received:\n\n${names.join('\n')}` },
            );
        } catch (e) {
            void vscode.window.showErrorMessage(
                manual ? 'Manual Values Are Not Valid' : 'PAM Connection Failed',
                { modal: true, detail: isExpected(e) ? message(e) : 'Unknown error' },
            );
        }
    }

    async setVaultUrl(arg?: unknown): Promise<void> {
        let url: string | undefined = typeof arg === 'string' ? arg : (arg as { url?: unknown } | undefined)?.url as string | undefined;
        const valid = (v: string): boolean => {
            try {
                return ['http:', 'https:'].includes(new URL(v.trim()).protocol);
            } catch {
                return false;
            }
        };
        if (typeof url !== 'string') {
            const stored = (await this.service.vaultUrl()).length > 0;
            url = await vscode.window.showInputBox({
                title: `${TITLE}: Set Vault URL`,
                prompt: 'PAM URL: full address, including the token. A single free-text value; it is never split into parts. ' +
                    'It is kept in the VS Code secret storage, not in a settings file.' + (stored ? ' A URL is already stored; this replaces it.' : ''),
                placeHolder: 'https://vault.example.test/path?token=...',
                password: true,
                ignoreFocusOut: true,
                validateInput: v => (v.trim().length === 0 || valid(v) ? undefined : 'Enter a full http:// or https:// address.'),
            });
            if (url === undefined || url.trim().length === 0) return;
        }
        if (!valid(url)) {
            void vscode.window.showErrorMessage(`${TITLE}: PAM URL is invalid.`);
            return;
        }
        await this.service.setVaultUrl(url.trim());
        this.output.appendLine(`[${TITLE}] Vault URL stored in the secret storage.`);
        if (this.service.manual) {
            void vscode.window.showInformationMessage(
                `${TITLE}: Vault URL stored. Values currently come from "Manual JSON".`, 'Use PAM Vault',
            ).then(answer => {
                if (answer !== undefined) void this.setValuesSource('vault');
            });
        } else {
            void vscode.window.showInformationMessage(`${TITLE}: Vault URL stored in the secret storage.`);
        }
    }

    async setManualValues(arg?: unknown): Promise<void> {
        const given = (arg ?? {}) as { file?: unknown; json?: unknown };
        let json: string | undefined = typeof given.json === 'string' ? given.json : undefined;
        let file: string | undefined = typeof given.file === 'string' ? given.file : undefined;
        if (json === undefined && file === undefined) {
            const how = await vscode.window.showQuickPick(
                [
                    { label: 'Paste JSON', id: 'paste', detail: 'A JSON object of key → value, for example {"DB_PASSWORD": "secret"}' },
                    { label: 'Load from File…', id: 'file', detail: 'Read the JSON from a file; a full vault response works as well' },
                ],
                { title: `${TITLE}: Set Manual Values`, placeHolder: 'Used instead of the vault when "Manual JSON" is selected' },
            );
            if (how === undefined) return;
            if (how.id === 'paste') {
                json = await vscode.window.showInputBox({
                    title: `${TITLE}: Manual values (JSON)`,
                    prompt: 'Paste a JSON object of key → value. Kept in the VS Code secret storage, not in a settings file.',
                    placeHolder: '{"DB_PASSWORD": "secret"}',
                    password: true,
                    ignoreFocusOut: true,
                });
                if (json === undefined || json.trim().length === 0) return;
            } else {
                const picked = await vscode.window.showOpenDialog({
                    title: 'JSON File', canSelectMany: false, canSelectFiles: true, canSelectFolders: false,
                    filters: { JSON: ['json'], 'All files': ['*'] },
                });
                if (picked === undefined || picked.length === 0) return;
                file = picked[0].fsPath;
            }
        }
        if (json === undefined && file !== undefined) {
            try {
                json = fs.readFileSync(file, 'utf8');
            } catch (e) {
                void vscode.window.showErrorMessage(`${TITLE}: Could not read file: ${(e as NodeJS.ErrnoException).code ?? 'I/O error'}`);
                return;
            }
        }
        const text = (json ?? '').replace(/^﻿/, '');
        let count: number;
        try {
            count = new ManualJsonProvider(text, this.service.dataField()).fetchSync().size;
        } catch (e) {
            void vscode.window.showErrorMessage(`${TITLE}: Manual Values Are Not Valid. ${isExpected(e) ? message(e) : 'Unknown error'}`);
            return;
        }
        await this.service.setManualValues(text);
        this.output.appendLine(`[${TITLE}] Manual values stored in the secret storage (${count} keys).`);
        if (!this.service.manual) {
            void vscode.window.showInformationMessage(
                `${TITLE}: Manual values stored (${count} keys). Values currently come from "PAM vault".`, 'Use Manual JSON',
            ).then(answer => {
                if (answer !== undefined) void this.setValuesSource('manual');
            });
        } else {
            void vscode.window.showInformationMessage(`${TITLE}: Manual values stored in the secret storage (${count} keys).`);
        }
    }

    private async setValuesSource(source: 'vault' | 'manual'): Promise<void> {
        await vscode.workspace.getConfiguration('mydebugConfig').update('valuesSource', source, vscode.ConfigurationTarget.Global);
    }

    async clearSecrets(arg?: unknown): Promise<void> {
        if ((arg as { confirmed?: unknown } | undefined)?.confirmed !== true) {
            const answer = await vscode.window.showWarningMessage(
                'Clear Stored Secrets',
                { modal: true, detail: 'Removes the vault URL and the manual values from the VS Code secret storage and empties the cache.' },
                'Clear',
            );
            if (answer !== 'Clear') return;
        }
        await this.service.clearSecrets();
        this.rows = [];
        this.setStatus('Stored secrets cleared.');
        void vscode.window.showInformationMessage(`${TITLE}: The vault URL and the manual values were removed from the secret storage.`);
    }
}

/** What other extensions (and the end-to-end test) can reach. It never hands out file contents or unmasked secrets. */
export interface Api {
    selection(): { envs: string[]; env: string | null; instances: string[]; instance: string | null };
    rows(): DisplayRow[];
    pendingPreview(): PendingPreview | undefined;
    switchBranch(branch: string, stash?: boolean): Promise<BranchSwitchResult | undefined>;
    resolveLaunchConfiguration(config: vscode.DebugConfiguration): Promise<vscode.DebugConfiguration | undefined>;
}

export function activate(context: vscode.ExtensionContext): Api {
    const controller = new Controller(context);
    const launch = new LaunchIntegration(controller);
    const command = (name: string, run: (...args: unknown[]) => unknown): vscode.Disposable =>
        vscode.commands.registerCommand('mydebugConfig.' + name, run);

    context.subscriptions.push(
        vscode.window.registerWebviewViewProvider('mydebugConfig.view', controller, { webviewOptions: { retainContextWhenHidden: true } }),
        vscode.debug.registerDebugConfigurationProvider('java', launch),
        vscode.debug.onDidStartDebugSession(() => launch.sessionStarted()),
        vscode.workspace.onDidChangeConfiguration(e => {
            if (e.affectsConfiguration('mydebugConfig')) void controller.reload();
        }),
        command('show', () => vscode.commands.executeCommand('mydebugConfig.view.focus')),
        command('select', (arg?: unknown) => {
            const a = arg as { env?: unknown; instance?: unknown } | undefined;
            if (typeof a?.env === 'string') return controller.select(a.env, typeof a.instance === 'string' ? a.instance : undefined);
            return controller.pickSelection();
        }),
        command('resolveAndWrite', () => controller.resolveAndWrite(true, false)),
        command('resolveWithoutPam', () => controller.resolveAndWrite(false, false)),
        command('refetch', () => controller.resolveAndWrite(true, true)),
        command('refreshBranch', () => controller.refreshBranch()),
        command('openOutput', () => controller.openOutput()),
        command('testConnection', () => controller.testConnection()),
        command('toggleShowValues', () => controller.setShowValues(!controller.service.showValues)),
        command('setVaultUrl', (arg?: unknown) => controller.setVaultUrl(arg)),
        command('setManualValues', (arg?: unknown) => controller.setManualValues(arg)),
        command('clearSecrets', (arg?: unknown) => controller.clearSecrets(arg)),
    );

    return {
        selection: () => controller.service.selection(),
        rows: () => controller.displayRows(),
        pendingPreview: () => controller.preview.pending(),
        switchBranch: (branch, stash) => controller.switchBranch(branch, stash === true),
        resolveLaunchConfiguration: config => launch.apply(config),
    };
}

export function deactivate(): void {
    // nothing to release: the secrets cache lives in memory only
}
