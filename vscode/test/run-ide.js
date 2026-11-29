'use strict';
// End-to-end test in a real VS Code: `npm run test:ide` (package the .vsix first: `npm run package`).
//
// Installs the packaged .vsix into a separate profile (its own --user-data-dir and --extensions-dir, never the normal
// one), opens a temporary workspace and runs test/ide.js inside the editor through --extensionTestsPath.
// The demo data is only read: the test works on temporary copies.
//
//   MYDEBUG_VSCODE_TEST_DIR  profile folder        (default C:\tools\vscode-test\configmanagement, else the temp folder)
//   MYDEBUG_DEMO_DIR         demo data             (default C:\demo)
//   MYDEBUG_VSCODE_EXE       the editor executable (default: found next to `code` on the PATH)

const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawn, spawnSync, execFileSync } = require('child_process');

const here = path.resolve(__dirname, '..');
const pkg = JSON.parse(fs.readFileSync(path.join(here, 'package.json'), 'utf8'));
const vsix = path.join(here, `${pkg.name}-${pkg.version}.vsix`);
const windows = process.platform === 'win32';
const base = process.env.MYDEBUG_VSCODE_TEST_DIR
    || (windows ? 'C:\\tools\\vscode-test\\configmanagement' : path.join(os.tmpdir(), 'mydebug-config-vscode-test'));
const demo = process.env.MYDEBUG_DEMO_DIR || (windows ? 'C:\\demo' : path.join(os.homedir(), 'demo'));
const userDir = path.join(base, 'user');
const extDir = path.join(base, 'ext');

function fail(text) {
    console.error(text);
    process.exit(1);
}

function findCode() {
    if (process.env.MYDEBUG_VSCODE_EXE) return process.env.MYDEBUG_VSCODE_EXE;
    const found = spawnSync(windows ? 'where' : 'which', ['code'], { encoding: 'utf8' });
    const first = (found.stdout || '').split(/\r?\n/).map(s => s.trim()).filter(Boolean)[0];
    if (!first) fail('`code` is not on the PATH; set MYDEBUG_VSCODE_EXE.');
    if (!windows) return first;
    const exe = path.join(path.dirname(first), '..', 'Code.exe');
    if (!fs.existsSync(exe)) fail('Code.exe not found next to ' + first + '; set MYDEBUG_VSCODE_EXE.');
    return exe;
}

function editorEnv(extra) {
    const env = { ...process.env, ...extra };
    delete env.ELECTRON_RUN_AS_NODE;
    return env;
}

if (!fs.existsSync(vsix)) fail(`${vsix} not found. Run "npm run package" first.`);
for (const p of ['config-repo', 'config-origin.git', 'tools/manual.json', 'tools/vault.json']) {
    if (!fs.existsSync(path.join(demo, p))) fail(`Demo data not found: ${path.join(demo, p)}`);
}

// A clean profile for every run.
fs.rmSync(userDir, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
fs.rmSync(extDir, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
fs.mkdirSync(userDir, { recursive: true });
fs.mkdirSync(extDir, { recursive: true });

// Temporary copies of the demo data.
const work = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'mydebug-config-e2e-')));
const repo = path.join(work, 'config-repo');
const origin = path.join(work, 'config-origin.git');
fs.cpSync(path.join(demo, 'config-repo'), repo, { recursive: true });
fs.cpSync(path.join(demo, 'config-origin.git'), origin, { recursive: true });
execFileSync('git', ['remote', 'set-url', 'origin', origin], { cwd: repo });
execFileSync('git', ['checkout', '--force', 'main'], { cwd: repo, stdio: 'pipe' });
fs.mkdirSync(path.join(work, 'tools'));
fs.copyFileSync(path.join(demo, 'tools', 'manual.json'), path.join(work, 'tools', 'manual.json'));
fs.copyFileSync(path.join(demo, 'tools', 'vault.json'), path.join(work, 'tools', 'vault.json'));

// The target already holds hand-edited files: two that are protected and one that is going to be replaced.
const target = path.join(work, 'app-home', 'config');
fs.mkdirSync(target, { recursive: true });
fs.writeFileSync(path.join(target, 'datasource.properties'), 'DATASOURCE_URL=jdbc:postgresql://localhost:5432/orders\r\nDATASOURCE_USER=me\r\n');
fs.writeFileSync(path.join(target, 'logging-local.xml'), '<Configuration status="debug"/>\n');
fs.writeFileSync(path.join(target, 'mailer.cfg'), 'HOST=old.example.test\nPORT=25\n');

const workspace = path.join(work, 'ws');
fs.mkdirSync(path.join(workspace, '.vscode'), { recursive: true });
fs.writeFileSync(path.join(workspace, '.vscode', 'settings.json'), JSON.stringify({
    'mydebugConfig.rootFolder': repo,
    'mydebugConfig.excludedFolders': '.git, .idea, prod',
    'mydebugConfig.applicationFolder': path.join(work, 'app-home'),
    'mydebugConfig.configSubPath': 'config',
    'mydebugConfig.protectedPatterns': ['datasource.properties', 'LOGGING*'],
}, null, 2));

const code = findCode();
console.log('editor:    ' + code);
console.log('profile:   ' + base);
console.log('work copy: ' + work);

// Install the packaged extension into the separate profile.
const cli = windows ? path.join(path.dirname(code), 'bin', 'code.cmd') : code;
const install = spawnSync(
    `"${cli}" --user-data-dir "${userDir}" --extensions-dir "${extDir}" --install-extension "${vsix}" --force`,
    { shell: true, encoding: 'utf8', env: editorEnv({}) },
);
process.stdout.write(install.stdout || '');
if (install.status !== 0) fail('Installing the .vsix failed:\n' + (install.stderr || ''));

const result = path.join(work, 'result.json');
const child = spawn(code, [
    workspace,
    '--user-data-dir', userDir,
    '--extensions-dir', extDir,
    '--extensionDevelopmentPath=' + path.join(__dirname, 'host'),
    '--extensionTestsPath=' + path.join(__dirname, 'ide.js'),
    '--disable-workspace-trust', '--skip-welcome', '--skip-release-notes', '--disable-updates', '--new-window',
], {
    stdio: 'ignore',
    env: editorEnv({ MYDEBUG_E2E_RESULT: result, MYDEBUG_E2E_WORK: work, MYDEBUG_E2E_EXT_DIR: extDir, MYDEBUG_E2E_USER_DIR: userDir }),
});

const timer = setTimeout(() => {
    console.error('Timed out after 240 s; closing the editor.');
    child.kill();
}, 240000);

child.on('exit', exitCode => {
    clearTimeout(timer);
    let outcome = null;
    try {
        outcome = JSON.parse(fs.readFileSync(result, 'utf8'));
    } catch {
        outcome = null;
    }
    if (outcome === null) fail(`The editor exited with code ${exitCode} without a result file.`);
    for (const step of outcome.steps) console.log('  ok  ' + step);
    if (!outcome.ok) {
        console.error('\nFAILED after ' + outcome.steps.length + ' steps:\n' + outcome.error);
        console.error('The work copy was kept: ' + work);
        process.exit(1);
    }
    console.log(`\nPASSED: ${outcome.steps.length} steps, ${outcome.assertions} assertions (editor exit code ${exitCode}).`);
    fs.rmSync(work, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
    process.exit(exitCode === 0 ? 0 : 1);
});
