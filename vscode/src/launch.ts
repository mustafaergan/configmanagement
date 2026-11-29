import * as vscode from 'vscode';
import { ConfigException, Resolution, WriteReport, parseConfigArgs, summaryLines } from './core';
import type { Controller } from './extension';

const PREFIX = 'MyDebug Config';

/**
 * Hooks into Java launch configurations (Run and Debug).
 * If "args" contains `--config env[:instance] [--no-pam] [--refresh]`, resolves and writes the config,
 * adds the JVM property and removes these arguments before they reach the application. Without `--config` nothing is touched.
 */
export class LaunchIntegration implements vscode.DebugConfigurationProvider {
    private pendingSummary: string[] | undefined;

    constructor(private readonly controller: Controller) {}

    resolveDebugConfigurationWithSubstitutedVariables(
        _folder: vscode.WorkspaceFolder | undefined, config: vscode.DebugConfiguration,
    ): Promise<vscode.DebugConfiguration | undefined> {
        return this.apply(config);
    }

    /** Returns the changed configuration, or undefined if the launch has to be cancelled. */
    async apply(config: vscode.DebugConfiguration): Promise<vscode.DebugConfiguration | undefined> {
        if (config.request !== 'launch') return config;
        const args: unknown = config.args;
        // "args" is either a list or one command-line string; a string keeps its own quoting for the parts that stay.
        let pieces: string[];
        let tokens: string[];
        if (Array.isArray(args)) {
            pieces = args.map(a => String(a));
            tokens = pieces;
        } else if (typeof args === 'string') {
            pieces = args.match(/(?:"[^"]*"|'[^']*'|[^\s"'])+/g) ?? [];
            tokens = pieces.map(p => p.replace(/^(["'])(.*)\1$/, '$2'));
        } else {
            return config;
        }
        const spec = parseConfigArgs(tokens);
        if (spec === null) return config;

        const service = this.controller.service;
        let res: Resolution;
        let branch: string | null;
        try {
            [res, branch] = await vscode.window.withProgress(
                { location: vscode.ProgressLocation.Notification, title: 'Resolving config…' },
                async () => [await service.resolve(spec.env, spec.instance, !spec.noPam, spec.refresh), await service.currentBranch()] as const,
            );
        } catch (e) {
            const text = e instanceof ConfigException ? e.message : 'could not read file: ' + (e instanceof Error ? e.message : String(e));
            void vscode.window.showErrorMessage(`${PREFIX}: ${text}`);
            return undefined;
        }
        this.controller.showResolution(res);

        let report: WriteReport = { written: [], backups: [] };
        if (res.hasChanges) {
            // If anything in the target is going to change, the preview is shown; nothing is written without confirmation.
            const decision = await this.controller.preview.open(res, branch, service.backup, service.manual);
            if (!decision.write) {
                void vscode.window.showErrorMessage(`${PREFIX}: writing was cancelled, the application was not started.`);
                return undefined;
            }
            try {
                report = service.write(res, decision.backup);
            } catch (e) {
                void vscode.window.showErrorMessage(`${PREFIX}: writing failed: ${e instanceof Error ? e.message : String(e)}`);
                return undefined;
            }
        }

        let jvmLine: string | null = null;
        const property = service.jvmProperty;
        const appDir = service.appDir();
        if (property.length > 0 && appDir.length > 0) {
            const vmArgs: unknown = config.vmArgs;
            const list = Array.isArray(vmArgs) ? vmArgs.map(v => String(v)) : null;
            const text = list !== null ? list.join(' ') : typeof vmArgs === 'string' ? vmArgs : '';
            if (!hasProperty(text, property)) {
                const option = `-D${property}=${appDir}`;
                if (list !== null) config.vmArgs = [...list, option];
                else config.vmArgs = `${text} ${/\s/.test(option) ? `"${option}"` : option}`.trim();
                jvmLine = option;
            }
        }

        config.args = Array.isArray(args)
            ? spec.remainingIndexes.map(i => args[i] as unknown)
            : spec.remainingIndexes.map(i => pieces[i]).join(' ');

        // The summary contains no values and can be pasted into a bug report.
        const lines = summaryLines(res, report, { branch, jvmProperty: jvmLine });
        for (const line of lines) this.controller.output.appendLine(line);
        this.pendingSummary = lines;
        return config;
    }

    /** Prints the summary of the launch that just started to the debug console. */
    sessionStarted(): void {
        const lines = this.pendingSummary;
        if (lines === undefined) return;
        this.pendingSummary = undefined;
        for (const line of lines) vscode.debug.activeDebugConsole.appendLine(line);
    }
}

function hasProperty(vmArgs: string, property: string): boolean {
    const escaped = property.replace(/[\\^$.*+?()[\]{}|]/g, '\\$&');
    return new RegExp(`(^|[\\s"'])-D${escaped}(=|\\s|"|'|$)`).test(vmArgs);
}
