import * as vscode from 'vscode';
import { randomBytes } from 'crypto';
import { Resolution, SettingsDiffRow } from './core';

const DIFF_SCHEME = 'mydebug-config-preview';

export function escapeHtml(text: string): string {
    return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;');
}

/** File contents are shown as UTF-8 when they are valid UTF-8, otherwise byte by byte. */
function display(bytes: Buffer | null): string {
    if (bytes === null) return '';
    try {
        return new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes);
    } catch {
        return bytes.toString('latin1');
    }
}

function page(webview: vscode.Webview, media: vscode.Uri, bodyClass: string, body: string, script?: string): string {
    const nonce = randomBytes(16).toString('hex');
    const css = webview.asWebviewUri(vscode.Uri.joinPath(media, 'main.css'));
    const js = script === undefined ? '' : `<script nonce="${nonce}" src="${webview.asWebviewUri(vscode.Uri.joinPath(media, script))}"></script>`;
    return `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src ${webview.cspSource}; script-src 'nonce-${nonce}';">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<link href="${css}" rel="stylesheet">
</head>
<body class="${bodyClass}">
${body}
${js}
</body>
</html>`;
}

export { page as webviewPage };

export interface PreviewDecision {
    readonly write: boolean;
    readonly backup: boolean;
}

/** What the open preview shows; contains no file contents and no values. */
export interface PendingPreview {
    readonly target: string;
    readonly env: string;
    readonly instance: string | null;
    readonly hasChanges: boolean;
    readonly files: Array<{ name: string; status: string; detail: string }>;
    readonly lines: string[];
    confirm(backup?: boolean): void;
    cancel(): void;
    showDiff(index: number): Thenable<unknown>;
}

interface OpenPreview {
    readonly id: string;
    readonly panel: vscode.WebviewPanel;
    readonly res: Resolution;
    readonly lines: string[];
    readonly backupDefault: boolean;
    finish(decision: PreviewDecision): void;
}

/**
 * Preview before writing. Nothing is written without confirmation: the promise returned by `open`
 * only resolves with `write: true` when the Write button is pressed.
 */
export class PreviewController implements vscode.TextDocumentContentProvider {
    private current: OpenPreview | undefined;
    private readonly contents = new Map<string, string>();
    private sequence = 0;

    constructor(private readonly context: vscode.ExtensionContext) {
        context.subscriptions.push(vscode.workspace.registerTextDocumentContentProvider(DIFF_SCHEME, this));
    }

    provideTextDocumentContent(uri: vscode.Uri): string {
        return this.contents.get(uri.toString()) ?? '';
    }

    open(res: Resolution, branch: string | null, backupDefault: boolean, manual: boolean): Promise<PreviewDecision> {
        // A new preview replaces the one that is still open; the old one counts as cancelled.
        this.current?.finish({ write: false, backup: false });

        const media = vscode.Uri.joinPath(this.context.extensionUri, 'media');
        const panel = vscode.window.createWebviewPanel(
            'mydebugConfig.preview', 'Changes to Write', { viewColumn: vscode.ViewColumn.Active, preserveFocus: false },
            { enableScripts: true, localResourceRoots: [media] },
        );
        const lines: string[] = [];
        const from = manual ? 'manual values' : 'PAM';
        lines.push(`Resolved from ${from}: ${res.resolvedKeys.size} keys   (${res.placeholderTotal} placeholders in the files)`);
        lines.push(`Overridden keys: ${res.overriddenKeys.size}`);
        const warnings: string[] = [];
        if (res.pamError !== null) warnings.push(`ERROR: ${res.pamError}  — placeholders will be left as is.`);
        for (const w of res.warnings) warnings.push(`WARNING: ${w}`);
        const tail = res.hasChanges ? [] : ['The target is already up to date; nothing to write.'];

        return new Promise<PreviewDecision>(resolve => {
            const id = String(++this.sequence);
            let done = false;
            const open: OpenPreview = {
                id, panel, res, backupDefault, lines: [...lines, ...warnings, ...tail],
                finish: decision => {
                    if (done) return;
                    done = true;
                    if (this.current === open) this.current = undefined;
                    for (const key of [...this.contents.keys()]) {
                        if (key.startsWith(`${DIFF_SCHEME}:/${id}/`)) this.contents.delete(key);
                    }
                    resolve(decision);
                    panel.dispose();
                },
            };
            this.current = open;
            panel.onDidDispose(() => open.finish({ write: false, backup: false }));
            panel.webview.onDidReceiveMessage((m: { type?: string; arg?: string; backup?: boolean }) => {
                if (m.type === 'write' && res.hasChanges) open.finish({ write: true, backup: m.backup === true });
                else if (m.type === 'cancel') open.finish({ write: false, backup: false });
                else if (m.type === 'diff') void this.showDiff(open, Number(m.arg));
            });

            const rows = res.files.map((f, i) => {
                const clickable = f.output !== null;
                const attrs = clickable ? ` class="clickable" data-cmd="diff" data-arg="${i}" tabindex="0" title="Show the diff"` : '';
                return `<tr${attrs}><td>${escapeHtml(f.name)}</td><td class="st-${f.status}">${f.statusLabel}</td>` +
                    `<td>${escapeHtml(f.detail)}</td></tr>`;
            }).join('\n');
            const environment = [res.env, res.instance].filter(x => x !== null).join(' / ') + (branch !== null ? `    Branch: ${branch}` : '');
            const body = `
<div class="head">
  <div>Target: ${escapeHtml(res.targetDir)}</div>
  <div>Environment: ${escapeHtml(environment)}</div>
</div>
<div class="scroll">
<table>
<thead><tr><th>FILE</th><th>STATUS</th><th>DETAILS</th></tr></thead>
<tbody>
${rows}
</tbody>
</table>
</div>
<div class="foot">
${lines.map(l => `  <div>${escapeHtml(l)}</div>`).join('\n')}
${warnings.map(l => `  <div class="warn">${escapeHtml(l)}</div>`).join('\n')}
${tail.map(l => `  <div>${escapeHtml(l)}</div>`).join('\n')}
  <label class="check"><input type="checkbox" id="backup"${backupDefault ? ' checked' : ''}> Create a .bak-{date} backup before writing</label>
  <div class="hint">Click a row to see the diff against the current target file. Nothing is written until you press Write.</div>
</div>
<div class="actions">
  <button class="primary" data-cmd="write"${res.hasChanges ? '' : ' disabled'}>Write</button>
  <button data-cmd="cancel">Cancel</button>
</div>`;
            panel.webview.html = page(panel.webview, media, 'panel', body, 'panel.js');
        });
    }

    private showDiff(open: OpenPreview, index: number): Thenable<unknown> {
        const f = open.res.files[index];
        if (f === undefined || f.output === null || this.current !== open) return Promise.resolve();
        const name = encodeURIComponent(f.name);
        const left = vscode.Uri.parse(`${DIFF_SCHEME}:/${open.id}/current/${name}`);
        const right = vscode.Uri.parse(`${DIFF_SCHEME}:/${open.id}/new/${name}`);
        this.contents.set(left.toString(), display(f.existing));
        this.contents.set(right.toString(), display(f.output));
        const title = `${f.name}: ${f.existing === null ? 'Not in target' : 'Current in target'} ↔ To be written`;
        return vscode.commands.executeCommand('vscode.diff', left, right, title, { preview: true });
    }

    /** The preview that is waiting for an answer, if any. */
    pending(): PendingPreview | undefined {
        const open = this.current;
        if (open === undefined) return undefined;
        return {
            target: open.res.targetDir,
            env: open.res.env,
            instance: open.res.instance,
            hasChanges: open.res.hasChanges,
            files: open.res.files.map(f => ({ name: f.name, status: f.statusLabel, detail: f.detail })),
            lines: [...open.lines],
            confirm: (backup?: boolean) => {
                if (open.res.hasChanges) open.finish({ write: true, backup: backup ?? open.backupDefault });
            },
            cancel: () => open.finish({ write: false, backup: false }),
            showDiff: (index: number) => this.showDiff(open, index),
        };
    }
}

/** Shows which settings changed after a branch switch (the areas to regression-test). */
export function showSettingsDiff(context: vscode.ExtensionContext, heading: string, rows: readonly SettingsDiffRow[]): vscode.WebviewPanel {
    const media = vscode.Uri.joinPath(context.extensionUri, 'media');
    const panel = vscode.window.createWebviewPanel(
        'mydebugConfig.settingsDiff', `Setting Differences (${rows.length})`,
        { viewColumn: vscode.ViewColumn.Active, preserveFocus: false }, { enableScripts: false, localResourceRoots: [media] },
    );
    const body = `
<div class="head"><div>${escapeHtml(heading)}</div></div>
<div class="scroll">
<table>
<thead><tr><th>SETTING</th><th>BEFORE</th><th>AFTER</th><th></th></tr></thead>
<tbody>
${rows.map(r => `<tr><td>${escapeHtml(r.key)}</td><td class="wrap">${escapeHtml(r.before ?? '-')}</td>` +
        `<td class="wrap">${escapeHtml(r.after ?? '-')}</td><td class="kind-${r.kind}">${r.kind}</td></tr>`).join('\n')}
</tbody>
</table>
</div>`;
    panel.webview.html = page(panel.webview, media, 'panel', body);
    return panel;
}
