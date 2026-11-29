'use strict';
// Runs inside a real VS Code (see test/run-ide.js) against the installed .vsix and temporary copies of the demo data.
// Writes the outcome to the file named by MYDEBUG_E2E_RESULT.

const vscode = require('vscode');
const nodeAssert = require('assert/strict');
const fs = require('fs');
const http = require('http');
const path = require('path');
const { execFileSync } = require('child_process');

const work = process.env.MYDEBUG_E2E_WORK;
const repo = path.join(work, 'config-repo');
const target = path.join(work, 'app-home', 'config');
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

let assertions = 0;
const assert = {
    ok: (value, text) => { assertions++; nodeAssert.ok(value, text); },
    equal: (actual, expected, text) => { assertions++; nodeAssert.equal(actual, expected, text); },
    deepEqual: (actual, expected, text) => { assertions++; nodeAssert.deepEqual(actual, expected, text); },
};

async function waitFor(what, check, timeout = 20000) {
    const until = Date.now() + timeout;
    while (Date.now() < until) {
        const value = await check();
        if (value) return value;
        await sleep(100);
    }
    throw new Error('timed out waiting for ' + what);
}

const exec = (command, ...args) => vscode.commands.executeCommand('mydebugConfig.' + command, ...args);
const targetFile = name => fs.readFileSync(path.join(target, name));
const sourceFile = relative => fs.readFileSync(path.join(repo, relative));

/** What the output has to be, computed without the extension: only the {{KEY}} ranges change, as UTF-8 bytes. */
function filled(bytes, values) {
    const text = bytes.toString('latin1').replace(/\{\{([A-Za-z0-9_]+)\}\}/g, (all, key) =>
        typeof values[key] === 'string' && values[key] !== '' ? Buffer.from(values[key], 'utf8').toString('latin1') : all);
    return Buffer.from(text, 'latin1');
}

function snapshot(dir) {
    const out = {};
    if (!fs.existsSync(dir)) return out;
    for (const name of fs.readdirSync(dir).sort()) {
        const p = path.join(dir, name);
        const stat = fs.statSync(p);
        out[name] = stat.isFile() ? fs.readFileSync(p).toString('base64') + '@' + stat.mtimeMs : 'dir';
    }
    return out;
}

const statuses = preview => Object.fromEntries(preview.files.map(f => [f.name, f.status]));
const row = (api, key) => api.rows().find(r => r.key === key);

exports.run = async function () {
    const steps = [];
    const report = error => {
        fs.writeFileSync(process.env.MYDEBUG_E2E_RESULT,
            JSON.stringify({ ok: !error, error: error ? String(error.stack || error) : null, steps, assertions }, null, 2));
    };
    let server;
    try {
        const settings = () => vscode.workspace.getConfiguration('mydebugConfig');
        const manual = JSON.parse(fs.readFileSync(path.join(work, 'tools', 'manual.json'), 'utf8'));
        const vaultBody = fs.readFileSync(path.join(work, 'tools', 'vault.json'));
        const vault = JSON.parse(vaultBody.toString('utf8')).data;

        // ---- activation ----
        const extension = vscode.extensions.getExtension('optona.mydebug-config-management');
        assert.ok(extension, 'extension not found');
        assert.ok(extension.extensionPath.toLowerCase().startsWith(process.env.MYDEBUG_E2E_EXT_DIR.toLowerCase()),
            'the installed .vsix must be under test, not the sources: ' + extension.extensionPath);
        assert.equal(extension.packageJSON.version, '0.2.0');
        const api = await extension.activate();
        assert.ok(extension.isActive);
        const commands = await vscode.commands.getCommands(true);
        for (const name of ['show', 'select', 'resolveAndWrite', 'resolveWithoutPam', 'refetch', 'refreshBranch', 'openOutput',
            'testConnection', 'toggleShowValues', 'setVaultUrl', 'setManualValues', 'clearSecrets']) {
            assert.ok(commands.includes('mydebugConfig.' + name), 'command not registered: ' + name);
        }
        steps.push(`activated ${extension.id} ${extension.packageJSON.version} from the installed .vsix, 12 commands registered`);

        // ---- discovery ----
        let selection = api.selection();
        assert.deepEqual(selection.envs, ['dev', 'staging', 'test']);
        assert.equal(selection.env, 'dev');
        assert.deepEqual(selection.instances, ['dev01', 'dev02']);
        await exec('select', { env: 'staging' });
        selection = api.selection();
        assert.deepEqual([selection.env, selection.instance, selection.instances], ['staging', 'staging01', ['staging01', 'staging02']]);
        await exec('select', { env: 'dev', instance: 'dev01' });
        selection = api.selection();
        assert.deepEqual([selection.env, selection.instance], ['dev', 'dev01']);
        steps.push('environments dev, staging, test found (prod excluded), instances dev01, dev02; selection remembered');

        // ---- manual values, kept in the secret storage ----
        await settings().update('valuesSource', 'manual', vscode.ConfigurationTarget.Global);
        await exec('setManualValues', { file: path.join(work, 'tools', 'manual.json') });
        await exec('show');
        await sleep(1500);

        const before = snapshot(target);
        let run = exec('resolveAndWrite');
        let preview = await waitFor('the preview', () => api.pendingPreview());
        assert.deepEqual(snapshot(target), before, 'nothing may be written before the confirmation');
        assert.equal(preview.target, target);
        assert.deepEqual([preview.env, preview.instance, preview.hasChanges], ['dev', 'dev01', true]);
        assert.deepEqual(statuses(preview), {
            'application.properties': 'WRITE', 'datasource.properties': 'SKIP', 'logging.xml': 'SKIP',
            'mailer.cfg': 'WRITE', 'pool.xml': 'WRITE', 'services.properties': 'WRITE',
        });
        assert.equal(preview.files.find(f => f.name === 'application.properties').detail, 'new file');
        assert.equal(preview.files.find(f => f.name === 'datasource.properties').detail, '(protected)');
        assert.equal(preview.files.find(f => f.name === 'mailer.cfg').detail, '1 lines same, 3 changed');
        assert.ok(preview.lines.includes('Resolved from manual values: 3 keys   (7 placeholders in the files)'), preview.lines.join(' | '));
        assert.ok(preview.lines.includes('WARNING: These keys are not in the manual values: LEGACY_API_KEY, PAYMENT_SECRET, REPORT_API_KEY. ' +
            'They were left as placeholders in the files.'), preview.lines.join(' | '));
        steps.push('preview: 4 files WRITE, 2 protected files SKIP, summary and missing-key warning shown; nothing written yet');

        // The diff of a file against the current target file.
        await preview.showDiff(preview.files.findIndex(f => f.name === 'mailer.cfg'));
        const tab = await waitFor('the diff editor', () => {
            const input = vscode.window.tabGroups.activeTabGroup.activeTab && vscode.window.tabGroups.activeTabGroup.activeTab.input;
            return input instanceof vscode.TabInputTextDiff ? input : undefined;
        });
        const expectedMailer = filled(sourceFile('dev/common/mailer.cfg'), manual);
        assert.equal((await vscode.workspace.openTextDocument(tab.original)).getText(), 'HOST=old.example.test\nPORT=25\n');
        assert.equal((await vscode.workspace.openTextDocument(tab.modified)).getText(), expectedMailer.toString('utf8'));
        assert.deepEqual(snapshot(target), before, 'opening the diff writes nothing');
        steps.push('diff opened: current target file against the content to be written');

        preview.confirm(true);
        let outcome = await run;
        assert.deepEqual([...outcome.written].sort(), ['application.properties', 'mailer.cfg', 'pool.xml', 'services.properties']);
        assert.equal(outcome.backups.length, 1);
        assert.equal(api.pendingPreview(), undefined);

        // ---- bytes on disk ----
        assert.ok(targetFile('application.properties').equals(filled(sourceFile('dev/dev01/application.properties'), manual)));
        assert.ok(targetFile('services.properties').equals(filled(sourceFile('dev/common/services.properties'), manual)));
        assert.ok(targetFile('mailer.cfg').equals(expectedMailer));
        assert.ok(targetFile('pool.xml').equals(sourceFile('dev/common/pool.xml')), 'XML is copied byte for byte');
        const services = targetFile('services.properties').toString('latin1');
        assert.ok(services.includes('ORDER_SERVICE_PASSWORD=manual-ws-1\r\n') && services.includes('LEGACY_API_KEY={{LEGACY_API_KEY}}\r\n'));
        assert.ok(!services.replace(/\r\n/g, '').includes('\n') && !services.replace(/\r\n/g, '').includes('\r'), 'CRLF preserved');
        assert.ok(!targetFile('mailer.cfg').includes(0x0d), 'LF preserved');
        assert.ok(targetFile('application.properties').toString('latin1').includes('LDAP_PASSWORD=manual-ldap-2\r\n'));
        // protected files: never opened, never written
        assert.equal(snapshot(target)['datasource.properties'], before['datasource.properties']);
        assert.equal(snapshot(target)['logging-local.xml'], before['logging-local.xml']);
        assert.ok(!fs.existsSync(path.join(target, 'logging.xml')), 'the protected logging.xml must not be written');
        const names = fs.readdirSync(target);
        const backups = names.filter(n => /^mailer\.cfg\.bak-\d{8}-\d{4}$/.test(n));
        assert.equal(backups.length, 1);
        assert.equal(targetFile(backups[0]).toString('latin1'), 'HOST=old.example.test\nPORT=25\n');
        assert.ok(!names.some(n => n.endsWith('.tmp')));
        assert.equal(names.length, 7, names.join(', '));
        steps.push('written after confirmation: 4 files byte-exact (CRLF/LF kept, placeholders filled from the manual values), ' +
            'protected datasource.properties untouched, logging.xml not created, 1 backup of the replaced file');

        // ---- the table of the view ----
        assert.deepEqual(row(api, 'ORDER_SERVICE_PASSWORD'),
            { key: 'ORDER_SERVICE_PASSWORD', file: 'services.properties', source: 'MANUAL', kind: 'PAM', value: 'manual-ws-1' });
        assert.deepEqual([row(api, 'LEGACY_API_KEY').source, row(api, 'LEGACY_API_KEY').value], ['MANUAL ✗', 'UNRESOLVED  ({{LEGACY_API_KEY}})']);
        assert.deepEqual([row(api, 'SERVER_URL').source, row(api, 'SERVER_URL').value], ['REPO', 'https://dev01.example.test']);
        assert.ok(!api.rows().some(r => r.file.endsWith('.xml') || r.file === 'datasource.properties'));
        await exec('toggleShowValues');
        assert.equal(row(api, 'ORDER_SERVICE_PASSWORD').value, '••••••••');
        assert.equal(row(api, 'SERVER_URL').value, 'https://dev01.example.test');
        assert.ok(!JSON.stringify(api.rows()).includes('manual-'), 'masked rows must not carry the values');
        await exec('toggleShowValues');
        assert.equal(row(api, 'ORDER_SERVICE_PASSWORD').value, 'manual-ws-1');
        steps.push('view rows: sources MANUAL / MANUAL ✗ / REPO, "show values" off masks everything that is not a repository value');

        // ---- second run: nothing to write ----
        const afterFirst = snapshot(target);
        run = exec('resolveAndWrite');
        preview = await waitFor('the second preview', () => api.pendingPreview());
        assert.equal(preview.hasChanges, false);
        assert.deepEqual(statuses(preview), {
            'application.properties': 'UNCHANGED', 'datasource.properties': 'SKIP', 'logging.xml': 'SKIP',
            'mailer.cfg': 'UNCHANGED', 'pool.xml': 'UNCHANGED', 'services.properties': 'UNCHANGED',
        });
        assert.ok(preview.lines.includes('The target is already up to date; nothing to write.'));
        preview.confirm(true);
        assert.ok(api.pendingPreview(), 'Write is not available when nothing changes');
        preview.cancel();
        assert.equal(await run, undefined);
        assert.deepEqual(snapshot(target), afterFirst, 'unchanged files are not rewritten and not backed up');
        steps.push('second run: everything UNCHANGED, nothing rewritten, no backup');

        // ---- overrides, without the values source ----
        await settings().update('overrides',
            [{ key: 'CACHE_TTL_SECONDS', value: '5' }, { key: 'NO_SUCH_KEY', value: 'x' }], vscode.ConfigurationTarget.Workspace);
        run = exec('resolveWithoutPam');
        preview = await waitFor('the override preview', () => api.pendingPreview());
        assert.equal(statuses(preview)['application.properties'], 'WRITE');
        assert.ok(preview.lines.includes("WARNING: 'NO_SUCH_KEY' is not in any file (typo?)"), preview.lines.join(' | '));
        assert.ok(preview.lines.includes('Overridden keys: 1'));
        preview.confirm(false);
        outcome = await run;
        assert.equal(outcome.backups.length, 0);
        assert.ok(targetFile('application.properties').equals(Buffer.from(
            sourceFile('dev/dev01/application.properties').toString('latin1').replace('CACHE_TTL_SECONDS=300', 'CACHE_TTL_SECONDS=5'), 'latin1')));
        assert.ok(targetFile('services.properties').equals(sourceFile('dev/common/services.properties')), 'placeholders stay without PAM');
        assert.equal(row(api, 'CACHE_TTL_SECONDS').source, 'OVERRIDE');
        assert.equal(row(api, 'LDAP_PASSWORD').source, 'MANUAL ✗');
        await settings().update('overrides', undefined, vscode.ConfigurationTarget.Workspace);
        steps.push('override table applied (source OVERRIDE), unknown key warned, "Resolve Without PAM" leaves the placeholders');

        // ---- vault: one GET, cached, refetch ----
        let hits = 0;
        let lastRequest;
        server = http.createServer((request, response) => {
            hits++;
            lastRequest = request;
            response.writeHead(200, { 'Content-Type': 'application/json', 'Content-Length': vaultBody.length });
            response.end(vaultBody);
        });
        await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
        const token = 'E2E-TOKEN-7f3a';
        await settings().update('valuesSource', 'vault', vscode.ConfigurationTarget.Global);
        await settings().update('dataField', 'data', vscode.ConfigurationTarget.Global);
        await exec('setVaultUrl', { url: `http://127.0.0.1:${server.address().port}/vault?token=${token}` });
        run = exec('resolveAndWrite');
        preview = await waitFor('the vault preview', () => api.pendingPreview());
        assert.equal(hits, 1);
        assert.deepEqual([lastRequest.method, lastRequest.url], ['GET', '/vault?token=' + token]);
        assert.ok(preview.lines.includes('Resolved from PAM: 5 keys   (7 placeholders in the files)'), preview.lines.join(' | '));
        assert.ok(preview.lines.some(l => l.startsWith('WARNING: These keys are not in the vault: LEGACY_API_KEY.')));
        preview.confirm(false);
        await run;
        assert.ok(targetFile('application.properties').equals(filled(sourceFile('dev/dev01/application.properties'), vault)));
        assert.ok(targetFile('application.properties').toString('latin1').includes('LDAP_PASSWORD=t{e}s$t(x)@#*\r\n'), 'special characters are literal');
        assert.ok(targetFile('services.properties').equals(filled(sourceFile('dev/common/services.properties'), vault)));
        assert.ok(targetFile('mailer.cfg').equals(filled(sourceFile('dev/common/mailer.cfg'), vault)));
        assert.deepEqual([row(api, 'PAYMENT_SERVICE_SECRET').source, row(api, 'LEGACY_API_KEY').source], ['PAM', 'PAM ✗']);

        run = exec('resolveAndWrite');
        preview = await waitFor('the cached preview', () => api.pendingPreview());
        assert.equal(hits, 1, 'the second resolve must come from the cache');
        assert.equal(preview.hasChanges, false);
        preview.cancel();
        await run;
        run = exec('refetch');
        preview = await waitFor('the refetch preview', () => api.pendingPreview());
        assert.equal(hits, 2, '"Refetch from PAM" must ignore the cache');
        preview.cancel();
        await run;
        steps.push('vault: one GET with the stored URL and data field "data", 5 keys resolved, second resolve from the cache, refetch asks again');

        // ---- secrets are not in any settings file ----
        const secretTexts = [token, ...Object.values(manual), ...Object.values(vault)];
        for (const file of [
            path.join(process.env.MYDEBUG_E2E_USER_DIR, 'User', 'settings.json'), path.join(work, 'ws', '.vscode', 'settings.json'),
        ]) {
            const text = fs.existsSync(file) ? fs.readFileSync(file, 'utf8') : '';
            for (const secret of secretTexts) assert.ok(!text.includes(secret), 'secret found in ' + file);
        }
        assert.ok(fs.readFileSync(path.join(process.env.MYDEBUG_E2E_USER_DIR, 'User', 'settings.json'), 'utf8').includes('"mydebugConfig.valuesSource"'));
        steps.push('neither the vault URL nor any value is in the user or workspace settings.json');

        // ---- branch switch with the settings diff ----
        const git = (...args) => execFileSync('git', args, { cwd: repo, encoding: 'utf8' }).trim();
        const there = (await api.switchBranch('release/2.5')) || {};
        assert.equal(there.what, 'main → release/2.5');
        assert.equal(git('rev-parse', '--abbrev-ref', 'HEAD'), 'release/2.5');
        assert.ok(Array.isArray(there.rows));
        const back = (await api.switchBranch('main')) || {};
        assert.equal(back.what, 'release/2.5 → main');
        assert.equal(git('rev-parse', '--abbrev-ref', 'HEAD'), 'main');
        assert.deepEqual(back.rows.map(r => r.key), there.rows.map(r => r.key));
        const again = (await api.switchBranch('main')) || {};
        assert.equal(again.what, 'main: already up to date');
        assert.deepEqual(again.rows, []);
        run = exec('resolveAndWrite');
        preview = await waitFor('the preview after the branch switch', () => api.pendingPreview());
        assert.equal(hits, 2, 'the secrets cache is not reset by a branch change');
        preview.cancel();
        await run;
        steps.push(`branch main → release/2.5 → main with git checkout + fast-forward: ${there.rows.length} setting differences ` +
            `(${there.rows.map(r => r.key + ' ' + r.kind).join(', ') || 'none'}); picking the current branch only pulls; cache kept`);

        // ---- launch integration ----
        const untouched = { type: 'java', request: 'launch', name: 'App', mainClass: 'demo.App', args: '--no-pam x' };
        assert.deepEqual(await api.resolveLaunchConfiguration({ ...untouched }), untouched);
        const launching = api.resolveLaunchConfiguration({
            type: 'java', request: 'launch', name: 'App', mainClass: 'demo.App',
            args: '--port 8080 --config dev:dev02 --no-pam "keep me"', vmArgs: '-Xmx64m',
        });
        preview = await waitFor('the launch preview', () => api.pendingPreview());
        assert.deepEqual([preview.env, preview.instance], ['dev', 'dev02']);
        preview.confirm(false);
        const launched = await launching;
        assert.equal(launched.args, '--port 8080 "keep me"');
        assert.equal(launched.vmArgs, '-Xmx64m -Dapp.dir=' + path.join(work, 'app-home'));
        assert.ok(targetFile('application.properties').equals(sourceFile('dev/dev02/application.properties')));
        const listed = await api.resolveLaunchConfiguration({
            type: 'java', request: 'launch', name: 'App', mainClass: 'demo.App',
            args: ['--config=dev:dev02', '--no-pam', 'a b'], vmArgs: ['-Dapp.dir=elsewhere'],
        });
        assert.deepEqual([listed.args, listed.vmArgs], [['a b'], ['-Dapp.dir=elsewhere']]);
        const cancelling = api.resolveLaunchConfiguration({ type: 'java', request: 'launch', name: 'App', args: ['--config', 'dev:dev01', '--no-pam'] });
        preview = await waitFor('the second launch preview', () => api.pendingPreview());
        preview.cancel();
        assert.equal(await cancelling, undefined, 'a cancelled preview cancels the launch');
        assert.ok(targetFile('application.properties').equals(sourceFile('dev/dev02/application.properties')));
        steps.push('launch: --config dev:dev02 --no-pam resolved and written after confirmation, arguments removed, ' +
            '-Dapp.dir added once; cancelling the preview cancels the launch');

        // ---- clearing the stored secrets ----
        await exec('clearSecrets', { confirmed: true });
        run = exec('resolveAndWrite');
        preview = await waitFor('the preview without secrets', () => api.pendingPreview());
        assert.ok(preview.lines.includes('ERROR: PAM URL is not set.  — placeholders will be left as is.'), preview.lines.join(' | '));
        assert.equal(hits, 2);
        preview.cancel();
        await run;
        steps.push('stored secrets cleared: the next resolve reports "PAM URL is not set." and asks nobody');

        await vscode.commands.executeCommand('workbench.action.closeAllEditors');
        report(null);
    } catch (e) {
        report(e);
        throw e;
    } finally {
        if (server) server.close();
    }
};
