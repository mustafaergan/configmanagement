'use strict';
// Tests of the editor-independent core (out/core), run with plain Node: `npm test`.
// The first 24 tests are the port of CoreTest.kt; the rest cover what the TypeScript port adds.

const { test, beforeEach, afterEach } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const http = require('http');
const https = require('https');
const crypto = require('crypto');
const { execFileSync } = require('child_process');

const core = require('../out/core');
const {
    ConfigException, PamException, FileStatus, Source, repoLayout, environments, instances, resolve, write,
    placeholderKeys, lineDiffStats, parseConfigArgs, PamHttpProvider, ManualJsonProvider, SecretCache, runCli, GitClient,
} = core;

let tmp;
let root;
let target;
let layout;

const nasty = 'p{a}s$1\\2(x)@#*\\\\${y}';
const secrets = new Map([['WS_PASSWORD', 'ws-secret'], ['LDAP_PASSWORD', nasty], ['MAIL_PASSWORD', 'şifre']]);

const services = 'A_URL=http://a\r\nA_PASSWORD={{WS_PASSWORD}}\r\n  B_PASSWORD={{WS_PASSWORD}}  \r\n' +
    '#C_PASSWORD={{ WS_PASSWORD }}\r\nD_KEY={{UNKNOWN_KEY}}\r\n';
const app01 = 'URL=http://dev01\r\nLDAP_PASSWORD={{LDAP_PASSWORD}}\r\nDATASOURCE_IP=10.0.0.1:1521\r\n';
const app02 = 'URL=http://dev02\r\nLDAP_PASSWORD={{LDAP_PASSWORD}}\r\n';
const mailer = 'HOST=mail\nCLIENT_PASSWORD={{MAIL_PASSWORD}}\n';
const pool = '<pool-config>\r\n  <pool name="a" x="{{NOT_TOUCHED_IF_ABSENT}}"/>\r\n</pool-config>\r\n';
const db = 'DB=repo\r\n';

function put(p, content) {
    fs.mkdirSync(path.dirname(p), { recursive: true });
    fs.writeFileSync(p, Buffer.isBuffer(content) ? content : Buffer.from(content, 'latin1'));
}

beforeEach(() => {
    tmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'mydebug-config-')));
    root = path.join(tmp, 'repo');
    target = path.join(tmp, 'appdir', 'app', 'conf');
    put(path.join(root, 'dev/common/services.txt'), services);
    put(path.join(root, 'dev/common/mailer.cfg'), mailer);
    put(path.join(root, 'dev/common/pool.xml'), pool);
    put(path.join(root, 'dev/common/db.txt'), db);
    put(path.join(root, 'dev/dev01/app.txt'), app01);
    put(path.join(root, 'dev/dev02/app.txt'), app02);
    put(path.join(root, 'test/common/services.txt'), services);
    put(path.join(root, 'prod/common/services.txt'), services);
    put(path.join(root, '.git/config'), 'x');
    fs.mkdirSync(path.join(root, 'emptyenv/common'), { recursive: true });
    layout = repoLayout(root, ['prod', '.git'], 'common');
});

afterEach(() => {
    fs.rmSync(tmp, { recursive: true, force: true, maxRetries: 5, retryDelay: 100 });
});

function req(o = {}) {
    return {
        layout, env: 'dev', instance: o.instance === undefined ? 'dev01' : o.instance, targetDir: target,
        protectedPatterns: o.protect ?? [], tableOverrides: o.table ?? [], localOverrides: o.local ?? new Map(),
        addIfMissing: o.add ?? false, usePam: o.usePam ?? true,
    };
}

const read = name => fs.readFileSync(path.join(target, name)).toString('latin1');

function walk(dir) {
    const out = [];
    for (const n of fs.readdirSync(dir).sort()) {
        const p = path.join(dir, n);
        out.push(p);
        if (fs.statSync(p).isDirectory()) out.push(...walk(p));
    }
    return out;
}

function treeHash(dir) {
    const md = crypto.createHash('sha256');
    for (const p of walk(dir)) {
        md.update(path.relative(dir, p));
        if (fs.statSync(p).isFile()) md.update(fs.readFileSync(p));
    }
    return md.digest('hex');
}

async function rejectsWith(type, fn) {
    try {
        await fn();
    } catch (e) {
        assert.ok(e instanceof type, `expected ${type.name}, got ${e && e.stack}`);
        return e;
    }
    throw new assert.AssertionError({ message: `expected ${type.name} to be thrown` });
}

test('N9 environment and instance list', () => {
    assert.deepEqual(environments(layout), ['dev', 'test']);
    assert.deepEqual(instances(layout, 'dev'), ['dev01', 'dev02']);
});

test('P1 P2 B1 B2 B3 B5 resolve and write - byte integrity', async () => {
    const before = treeHash(root);
    let calls = 0;
    const res = await resolve(req(), () => { calls++; return secrets; });
    const report = write(res, true);
    assert.equal(calls, 1);
    assert.equal(report.written.length, 5);
    assert.equal(treeHash(root), before, 'the repository must not change');

    // B1: only the {{}} ranges differ, CRLF and trailing whitespace are preserved
    assert.equal(
        read('services.txt'),
        'A_URL=http://a\r\nA_PASSWORD=ws-secret\r\n  B_PASSWORD=ws-secret  \r\n' +
        '#C_PASSWORD={{ WS_PASSWORD }}\r\nD_KEY={{UNKNOWN_KEY}}\r\n',
    );
    // B5: special characters are plain text
    assert.equal(read('app.txt'), `URL=http://dev01\r\nLDAP_PASSWORD=${nasty}\r\nDATASOURCE_IP=10.0.0.1:1521\r\n`);
    // B2: LF is preserved, the non-ASCII value is UTF-8
    assert.deepEqual(fs.readFileSync(path.join(target, 'mailer.cfg')), Buffer.from('HOST=mail\nCLIENT_PASSWORD=şifre\n', 'utf8'));
    // B3: the XML is byte-for-byte identical (a key that is not in the vault is left as is)
    assert.deepEqual(fs.readFileSync(path.join(target, 'pool.xml')), Buffer.from(pool, 'latin1'));
    // N5: missing-key warning, the run was not aborted
    assert.ok(res.missingKeys.has('UNKNOWN_KEY') && res.missingKeys.has('NOT_TOUCHED_IF_ABSENT'));
    assert.ok(res.warnings.some(w => w.includes('are not in the vault')));
    assert.equal(res.settings.find(s => s.key === 'A_PASSWORD').source, Source.PAM);
    assert.equal(res.settings.find(s => s.key === 'D_KEY').source, Source.PAM_MISSING);
    assert.equal(res.settings.find(s => s.key === 'A_URL').source, Source.REPO);
    assert.equal(res.settings.find(s => s.key === 'CLIENT_PASSWORD').value, 'şifre');
    assert.ok(!fs.readdirSync(target).some(n => n.endsWith('.tmp')));
});

test('second run writes nothing', async () => {
    write(await resolve(req(), () => secrets), true);
    const res = await resolve(req(), () => secrets);
    assert.equal(res.hasChanges, false);
    const report = write(res, true);
    assert.ok(report.written.length === 0 && report.backups.length === 0);
});

test('P3 instance selection and default instance', async () => {
    write(await resolve(req({ instance: 'dev02' }), () => secrets), false);
    assert.ok(read('app.txt').startsWith('URL=http://dev02'));
    assert.equal((await resolve(req({ instance: null }), () => secrets)).instance, 'dev01');
});

test('no-pam does not contact the vault and placeholders stay', async () => {
    const res = await resolve(req({ usePam: false }), () => { throw new assert.AssertionError({ message: 'the vault must not be contacted' }); });
    write(res, false);
    assert.equal(read('services.txt'), services);
    assert.equal(res.pamUsed, false);
});

test('vault error does not abort the run', async () => {
    const res = await resolve(req(), () => { throw new PamException('Token is invalid'); });
    assert.equal(res.pamError, 'Token is invalid');
    write(res, false);
    assert.equal(read('services.txt'), services);
});

test('empty vault value is not written', async () => {
    const res = await resolve(req(), () => new Map([...secrets, ['WS_PASSWORD', '']]));
    write(res, false);
    assert.ok(read('services.txt').includes('A_PASSWORD={{WS_PASSWORD}}'));
    assert.ok(res.missingKeys.has('WS_PASSWORD'));
});

test('K1 K3 K7 protected files and files not in the repository are not touched', async () => {
    const localDb = 'DB=local\r\nEXTRA=mine\r\n';
    put(path.join(target, 'db.txt'), localDb);
    put(path.join(target, 'pool_mine.xml'), 'keep');
    put(path.join(target, 'sub/keep.txt'), 'keep');
    const stamp = fs.statSync(path.join(target, 'pool_mine.xml')).mtimeMs;
    const res = await resolve(req({ protect: ['db.txt', 'POOL*'] }), () => secrets);
    write(res, true);
    assert.equal(read('db.txt'), localDb);
    assert.ok(!fs.existsSync(path.join(target, 'pool.xml')));
    assert.equal(read('pool_mine.xml'), 'keep');
    assert.equal(fs.statSync(path.join(target, 'pool_mine.xml')).mtimeMs, stamp);
    assert.equal(res.count(FileStatus.PROTECTED), 2);
    assert.equal(res.files.find(f => f.name === 'db.txt').output, null);
    assert.ok(!fs.readdirSync(target).some(n => n.includes('.bak-')));
});

test('K2 if everything is protected the vault is not contacted and nothing is written', async () => {
    const res = await resolve(req({ protect: ['*'] }), () => { throw new assert.AssertionError({ message: 'the vault must not be contacted' }); });
    write(res, true);
    assert.ok(!fs.existsSync(target));
});

test('P4 P5 K4 override priority and typo warning', async () => {
    const res = await resolve(
        req({
            table: [
                { key: 'URL', value: 'http://table' }, { key: 'DATASOURCE_IP', value: 'localhost:1521' },
                { key: 'DATASOURE_IP', value: 'x' }, { key: 'A_URL', value: 'nope', file: 'app.txt' },
                { key: 'LDAP_PASSWORD', value: 'overridden' },
            ],
            local: new Map([['URL', 'http://local'], ['HOST', 'localhost']]),
        }),
        () => secrets,
    );
    write(res, false);
    assert.equal(read('app.txt'), 'URL=http://local\r\nLDAP_PASSWORD=overridden\r\nDATASOURCE_IP=localhost:1521\r\n');
    assert.equal(fs.readFileSync(path.join(target, 'mailer.cfg'), 'utf8'), 'HOST=localhost\nCLIENT_PASSWORD=şifre\n');
    assert.ok(read('services.txt').startsWith('A_URL=http://a\r\n'));
    assert.deepEqual([...res.overriddenKeys].sort(), ['DATASOURCE_IP', 'HOST', 'LDAP_PASSWORD', 'URL']);
    assert.equal(res.warnings.filter(w => w.includes('is not in any file (typo?)')).length, 2);
    assert.equal(res.settings.find(s => s.key === 'URL').source, Source.LOCAL);
    assert.equal(res.settings.find(s => s.key === 'DATASOURCE_IP').source, Source.TABLE);
    assert.equal(res.settings.find(s => s.key === 'LDAP_PASSWORD').source, Source.TABLE);
});

test('K5 add if missing', async () => {
    const res = await resolve(
        req({ table: [{ key: 'NEW_ONE', value: '1' }, { key: 'NEW_TWO', value: '2', file: 'mailer.cfg' }], add: true }),
        () => secrets,
    );
    write(res, false);
    assert.ok(read('app.txt').endsWith('DATASOURCE_IP=10.0.0.1:1521\r\nNEW_ONE=1\r\n'));
    assert.ok(read('mailer.cfg').endsWith('\nNEW_TWO=2\n'));
    assert.ok(!read('mailer.cfg').includes('\r'));
});

test('K6 backup holds the previous content', async () => {
    put(path.join(target, 'app.txt'), 'old content\r\n');
    const report = write(await resolve(req(), () => secrets), true, new Date(2030, 0, 2, 3, 4));
    const bak = path.join(target, 'app.txt.bak-20300102-0304');
    assert.deepEqual(report.backups, [bak]);
    assert.equal(fs.readFileSync(bak).toString('latin1'), 'old content\r\n');
});

test('N6 N7 root and target checks', async () => {
    await rejectsWith(ConfigException, () => resolve({ layout, env: 'dev', instance: 'dev01', targetDir: path.join(root, 'dev/out') }, () => secrets));
    await rejectsWith(ConfigException, () => resolve({ layout, env: 'dev', instance: 'dev01', targetDir: root }, () => secrets));
    assert.throws(() => environments(repoLayout(path.join(tmp, 'missing'))), ConfigException);
    const e = await rejectsWith(ConfigException, () => resolve({ layout, env: 'prod', instance: null, targetDir: target }, () => secrets));
    assert.ok(e.message.includes('Available: dev, test'));
});

test('placeholder regex matches only the form without spaces', () => {
    assert.deepEqual(placeholderKeys('x={{A_1}} {{ C }} {{b}} {{d-e}} {A}'), ['A_1', 'b']);
});

test('line diff counting', () => {
    const { same, changed } = lineDiffStats(Buffer.from('a\nb\nc\nd'), Buffer.from('a\nX\nc\nd\ne'));
    assert.equal(same, 3);
    assert.equal(changed, 2);
});

test('argument parsing', () => {
    assert.equal(parseConfigArgs(['--no-pam', 'x']), null);
    const s = parseConfigArgs(['a', '--config', 'dev:dev02', '--refresh', 'b']);
    assert.equal(s.env, 'dev');
    assert.equal(s.instance, 'dev02');
    assert.ok(s.refresh);
    assert.ok(!s.noPam);
    assert.deepEqual(s.remaining, ['a', 'b']);
    assert.equal(parseConfigArgs(['--config=dev', '--no-pam']).instance, null);
});

// ---- PAM HTTP ----

async function withServer(status, body, block, headers = {}) {
    let hits = 0;
    const seen = [];
    const server = http.createServer((request, response) => {
        if (!request.url.startsWith('/vault')) {
            response.writeHead(500).end();
            return;
        }
        hits++;
        seen.push(request);
        const bytes = Buffer.from(body, 'utf8');
        response.writeHead(status, { 'Content-Length': bytes.length, ...headers });
        response.end(bytes);
    });
    await new Promise(r => server.listen(0, '127.0.0.1', r));
    try {
        await block(`http://127.0.0.1:${server.address().port}/vault?token=TOPSECRET`, () => hits, seen);
    } finally {
        server.closeAllConnections();
        await new Promise(r => server.close(r));
    }
}

test('B4 P6 P7 single request and cache', async () => {
    const body = '{"meta":1,"data":{"WS_PASSWORD":"ws-secret","LDAP_PASSWORD":"l","N":5,"O":{"x":1}}}';
    await withServer(200, body, async (url, hits, seen) => {
        const provider = new PamHttpProvider({ url, dataField: 'data' });
        const cache = new SecretCache();
        const res = await resolve(req(), () => cache.get(url, 25, false, () => provider.fetch()));
        assert.equal(hits(), 1);
        assert.deepEqual([...res.resolvedKeys].sort(), ['LDAP_PASSWORD', 'WS_PASSWORD']);
        await resolve(req(), () => cache.get(url, 25, false, () => provider.fetch()));
        assert.equal(hits(), 1, 'must come from the cache');
        await resolve(req(), () => cache.get(url, 25, true, () => provider.fetch()));
        assert.equal(hits(), 2, '--refresh must fetch again');
        assert.equal((await provider.fetch()).get('N'), '5');
        assert.equal((await provider.fetch()).get('O'), undefined);
        assert.equal(provider.requestCount, 4);
        assert.equal(seen[0].method, 'GET');
        assert.equal(seen[0].url, '/vault?token=TOPSECRET');
        assert.equal(seen[0].headers['accept'], 'application/json');
        assert.equal(seen[0].headers['content-type'], 'application/json');
    });
});

test('N1 N2 N4 vault error messages', async () => {
    assert.equal((await rejectsWith(PamException, () => new PamHttpProvider({ url: '' }).fetch())).message, 'PAM URL is not set.');
    await withServer(401, 'raw body MUST NOT LEAK', async url => {
        const e = await rejectsWith(PamException, () => new PamHttpProvider({ url, dataField: 'data' }).fetch());
        assert.equal(e.message, 'Token is invalid or has no access to this vault.');
    });
    await withServer(404, '', async url => {
        assert.equal((await rejectsWith(PamException, () => new PamHttpProvider({ url }).fetch())).message, 'Vault address not found.');
    });
    await withServer(200, '{"a":{},"b":1}', async url => {
        const e = await rejectsWith(PamException, () => new PamHttpProvider({ url, dataField: 'data' }).fetch());
        assert.equal(e.message, "The response has no 'data' field. Fields received: [a, b]");
        assert.ok(!e.message.includes('TOPSECRET'));
    });
});

test('N3 unreachable vault', async () => {
    const e = await rejectsWith(PamException, () =>
        new PamHttpProvider({ url: 'http://127.0.0.1:1/x?token=TOPSECRET', connectTimeoutMs: 1000, readTimeoutMs: 1000 }).fetch());
    assert.ok(e.message.startsWith('Cannot reach the PAM server'), e.message);
    assert.ok(!e.message.includes('TOPSECRET'));
});

test('CLI end to end', async () => {
    let out = '';
    const code = await runCli(
        [
            '--root', root, '--env', 'dev', '--instance', 'dev01', '--appdir', path.join(tmp, 'appdir'),
            '--subpath', 'app/conf', '--no-pam', '--exclude', 'prod', '--protect', 'db.txt', '--set', 'app.txt:URL=http://x',
        ],
        t => { out += t; },
    );
    assert.equal(code, 0);
    assert.ok(read('app.txt').startsWith('URL=http://x\r\nLDAP_PASSWORD={{LDAP_PASSWORD}}\r\n'));
    assert.ok(!fs.existsSync(path.join(target, 'db.txt')));
    assert.ok(out.includes('Settings overridden: 1'));
});

// ---- manual JSON ----

test('manual JSON is used as given and may also be a full vault response', async () => {
    assert.deepEqual([...await new ManualJsonProvider('﻿{\n"A":"1",\n"B":"x y"\n}').fetch()], [['A', '1'], ['B', 'x y']]);
    assert.deepEqual([...await new ManualJsonProvider('{"data":{"A":"1"},"meta":1}', 'data').fetch()], [['A', '1']]);
    // The data field is optional for manual values: a flat object still works.
    assert.deepEqual([...await new ManualJsonProvider('{"A":"1"}', 'data').fetch()], [['A', '1']]);
});

test('manual JSON errors are reported', async () => {
    assert.equal((await rejectsWith(PamException, () => new ManualJsonProvider('  ').fetch())).message, 'Manual values are empty.');
    assert.equal(
        (await rejectsWith(PamException, () => new ManualJsonProvider('{oops').fetch())).message,
        'The manual input is not valid JSON.',
    );
});

test('CLI fills placeholders from a values file', async () => {
    const values = path.join(tmp, 'values.json');
    fs.writeFileSync(values, '{"LDAP_PASSWORD":"p@ss"}');
    await runCli(
        [
            '--root', root, '--env', 'dev', '--instance', 'dev01', '--appdir', path.join(tmp, 'appdir'),
            '--subpath', 'app/conf', '--exclude', 'prod', '--values', values,
        ],
        () => {},
    );
    assert.ok(read('app.txt').includes('LDAP_PASSWORD=p@ss\r\n'));
});

// ---- git ----

function git(dir, ...args) {
    execFileSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@example.com', '-c', 'commit.gpgsign=false', ...args],
        { cwd: dir, stdio: 'pipe' });
}

test('fast-forward pulls new commits of the current branch and reports when there is nothing to pull', async () => {
    const origin = path.join(tmp, 'origin.git');
    fs.mkdirSync(origin);
    git(origin, 'init', '--bare', '-b', 'main');
    const a = path.join(tmp, 'a');
    const b = path.join(tmp, 'b');
    git(tmp, 'clone', origin, a);
    fs.writeFileSync(path.join(a, 'f.txt'), '1');
    git(a, 'add', '.');
    git(a, 'commit', '-m', 'one');
    git(a, 'push', '-u', 'origin', 'HEAD:main');
    git(tmp, 'clone', origin, b);
    fs.writeFileSync(path.join(a, 'f.txt'), '2');
    git(a, 'commit', '-am', 'two');
    git(a, 'push', 'origin', 'HEAD:main');

    const client = new GitClient(b);
    assert.equal(await client.fastForward(), false);
    await client.fetchPrune();
    assert.equal(await client.fastForward(), true);
    assert.equal(fs.readFileSync(path.join(b, 'f.txt'), 'utf8'), '2');
    assert.equal(await client.fastForward(), false);
});

// ---- beyond CoreTest.kt ----

test('bytes that are not valid UTF-8 pass through untouched and values are inserted as UTF-8', async () => {
    // 0x85 and 0xA0 are line breaks / spaces for some regex engines; here they are ordinary bytes.
    const head = Buffer.from([0xff, 0xfe, 0x00, 0x80, 0x85, 0xa0, 0x0d, 0x0a]);
    const latin = Buffer.concat([Buffer.from('NAME=', 'latin1'), Buffer.from([0xe7, 0xf6, 0xfc, 0x85]), Buffer.from('\r\n', 'latin1')]);
    const tail = Buffer.from('PW={{MAIL_PASSWORD}}\tX={{LDAP_PASSWORD}}\r\nLAST={{WS_PASSWORD}}', 'latin1');
    put(path.join(root, 'dev/dev01/bin.dat'), Buffer.concat([head, latin, tail]));
    const res = await resolve(req({ table: [{ key: 'NAME', value: 'né' }] }), () => secrets);
    write(res, false);
    const expected = Buffer.concat([
        head, Buffer.from('NAME=né\r\n', 'utf8'),
        Buffer.from(`PW=şifre\tX=${nasty}\r\nLAST=ws-secret`, 'utf8'),
    ]);
    assert.deepEqual(fs.readFileSync(path.join(target, 'bin.dat')), expected);
    // No BOM is added and a file without a final newline keeps it that way.
    assert.notEqual(fs.readFileSync(path.join(target, 'mailer.cfg'))[0], 0xef);
});

test('special characters in override values and keys are literal', async () => {
    put(path.join(root, 'dev/dev01/app.txt'), 'A.B=1\r\nAxB=2\r\n\tK = old  \r\nK2=x\n');
    const res = await resolve(
        req({ table: [{ key: 'A.B', value: '$1\\n$&{{X}}' }, { key: 'K', value: '$$' }], usePam: false }),
        () => secrets,
    );
    write(res, false);
    assert.equal(read('app.txt'), 'A.B=$1\\n$&{{X}}\r\nAxB=2\r\n\tK =$$\r\nK2=x\n');
});

test('XML files are never changed by overrides, unless they are named', async () => {
    put(path.join(root, 'dev/common/pool.xml'), 'URL=in-xml\r\n<a/>\r\n');
    const res = await resolve(req({ table: [{ key: 'URL', value: 'new' }] }), () => secrets);
    write(res, false);
    assert.equal(read('pool.xml'), 'URL=in-xml\r\n<a/>\r\n');
    assert.ok(read('app.txt').startsWith('URL=new\r\n'));
    assert.ok(!res.settings.some(s => s.file === 'pool.xml'));
});

test('instance file wins over the common file of the same name', async () => {
    put(path.join(root, 'dev/dev01/DB.txt'), 'DB=instance\r\n');
    const res = await resolve(req(), () => secrets);
    write(res, false);
    assert.ok(res.warnings.some(w => w === "'DB.txt' exists in both common and dev01; dev01 was used."));
    assert.equal(fs.readFileSync(path.join(target, 'DB.txt')).toString('latin1'), 'DB=instance\r\n');
    assert.equal(res.files.filter(f => f.name.toLowerCase() === 'db.txt').length, 1);
});

test('a failed write leaves no temporary file and the previous content in place', async () => {
    const res = await resolve(req(), () => secrets);
    // A folder with the name of a target file makes the move fail.
    fs.mkdirSync(path.join(target, 'app.txt', 'x'), { recursive: true });
    assert.throws(() => write(res, false));
    assert.ok(!fs.readdirSync(target).some(n => n.endsWith('.tmp')));
});

test('vault numbers keep their digits and other non-text values are handled', () => {
    const map = core.extractSecrets('{"A":12345678901234567890,"B":1.50,"C":true,"D":null,"E":[1],"F":"x"}', '');
    assert.deepEqual([...map], [['A', '12345678901234567890'], ['B', '1.50'], ['C', 'true'], ['F', 'x']]);
    assert.throws(() => core.extractSecrets('[1]', ''), { message: 'The response is not a JSON object.' });
});

test('overrides file parsing and settings diff', () => {
    const map = core.parseProperties('﻿# c\r\n! c\r\n\r\n A = 1 \nB=x=y\r=bad\nnoeq\n');
    assert.deepEqual([...map], [['A', '1'], ['B', 'x=y']]);
    const rows = core.settingsDiff(new Map([['f/A', '1'], ['f/B', '2'], ['f/C', '3']]), new Map([['f/A', '1'], ['f/B', '9'], ['f/D', '4']]));
    assert.deepEqual(rows.map(r => [r.key, r.before, r.after, r.kind]), [
        ['f/B', '2', '9', 'CHANGED'], ['f/C', '3', null, 'REMOVED'], ['f/D', null, '4', 'ADDED'],
    ]);
});

test('summary lines contain no values', async () => {
    const res = await resolve(req({ table: [{ key: 'URL', value: 'http://table' }] }), () => secrets);
    const report = write(res, true);
    const lines = core.summaryLines(res, report, { branch: 'main' });
    assert.equal(lines[0], '[MyDebug Config] dev / dev01 / main');
    assert.equal(lines[1], '[MyDebug Config] Files written: 5, already up to date: 0, protected (skipped): 0');
    assert.equal(lines[2], '[MyDebug Config] Placeholders: 6, keys resolved: 3');
    assert.equal(lines[3], '[MyDebug Config] Settings overridden: 1');
    const text = lines.join('\n');
    for (const v of secrets.values()) assert.ok(!text.includes(v));
});

test('branch list, checkout and repository settings before / after', async () => {
    const origin = path.join(tmp, 'o.git');
    fs.mkdirSync(origin);
    git(origin, 'init', '--bare', '-b', 'main');
    git(root, 'init', '-b', 'main');
    fs.rmSync(path.join(root, '.git', 'config.bak'), { force: true });
    git(root, 'add', '.');
    git(root, 'commit', '-m', 'one');
    git(root, 'remote', 'add', 'origin', origin);
    git(root, 'push', '-u', 'origin', 'main');
    git(root, 'checkout', '-b', 'release/1.0');
    put(path.join(root, 'dev/dev01/app.txt'), app01.replace('http://dev01', 'http://rel') + 'NEW=1\r\n');
    git(root, 'commit', '-am', 'two');
    git(root, 'push', '-u', 'origin', 'release/1.0');
    git(root, 'checkout', 'main');
    git(root, 'branch', '-D', 'release/1.0');

    const client = new GitClient(root);
    assert.ok(client.isRepo());
    assert.equal(await client.currentBranch(), 'main');
    assert.equal(await client.isDirty(), false);
    const branches = await client.branches();
    assert.deepEqual(branches.map(b => b.name).sort(), ['main', 'release/1.0']);
    assert.equal(branches.find(b => b.current).name, 'main');
    assert.deepEqual(core.sortBranches(branches).map(b => b.group), ['release', 'other']);

    const before = core.repoSettings(layout, 'dev', 'dev01');
    await client.checkout('release/1.0');
    assert.equal(await client.fastForward(), false);
    const after = core.repoSettings(layout, 'dev', 'dev01');
    assert.deepEqual(core.settingsDiff(before, after).map(r => [r.key, r.before, r.after, r.kind]), [
        ['app.txt/NEW', null, '1', 'ADDED'], ['app.txt/URL', 'http://dev01', 'http://rel', 'CHANGED'],
    ]);
    const e = await rejectsWith(core.GitException, () => client.checkout('no-such-branch'));
    assert.ok(e.message.startsWith('git checkout failed: '));
});

test('redirects are followed and a redirect to another protocol is not', async () => {
    await withServer(200, '{"A":"1"}', async (url, hits) => {
        const redirector = http.createServer((request, response) => {
            response.writeHead(302, { Location: request.url === '/cross' ? 'https://127.0.0.1:1/x' : url }).end();
        });
        await new Promise(r => redirector.listen(0, '127.0.0.1', r));
        try {
            const base = `http://127.0.0.1:${redirector.address().port}`;
            assert.deepEqual([...await new PamHttpProvider({ url: base + '/go' }).fetch()], [['A', '1']]);
            assert.equal(hits(), 1);
            const e = await rejectsWith(PamException, () => new PamHttpProvider({ url: base + '/cross' }).fetch());
            assert.equal(e.message, 'The PAM server returned HTTP 302.');
        } finally {
            redirector.closeAllConnections();
            await new Promise(r => redirector.close(r));
        }
    });
});

test('read timeout is reported as unreachable', async () => {
    const server = http.createServer(() => { /* never answers */ });
    await new Promise(r => server.listen(0, '127.0.0.1', r));
    try {
        const url = `http://127.0.0.1:${server.address().port}/vault?token=TOPSECRET`;
        const e = await rejectsWith(PamException, () => new PamHttpProvider({ url, connectTimeoutMs: 1000, readTimeoutMs: 300 }).fetch());
        assert.equal(e.message, 'Cannot reach the PAM server (1 s limit). Check network / firewall access.');
    } finally {
        server.closeAllConnections();
        await new Promise(r => server.close(r));
    }
});

/** True if something between client and server (TLS inspection) replaces the certificate, even on loopback. */
function intercepted(port, certPem) {
    return new Promise(resolve => {
        const socket = require('tls').connect({ port, host: '127.0.0.1', servername: 'localhost', rejectUnauthorized: false }, () => {
            const seen = socket.getPeerCertificate().fingerprint256;
            socket.destroy();
            resolve(seen !== new crypto.X509Certificate(certPem).fingerprint256);
        });
        socket.on('error', () => resolve(true));
    });
}

test('HTTPS: an unknown certificate is refused, a PEM truststore makes it trusted', async t => {
    const dir = path.join(tmp, 'tls');
    fs.mkdirSync(dir);
    try {
        execFileSync('openssl', [
            'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '2', '-subj', '/CN=localhost',
            '-addext', 'subjectAltName=DNS:localhost,IP:127.0.0.1',
            '-keyout', path.join(dir, 'key.pem'), '-out', path.join(dir, 'cert.pem'),
        ], { stdio: 'pipe' });
    } catch (e) {
        t.skip('openssl is not available: ' + String(e.message).split('\n')[0]);
        return;
    }
    const cert = fs.readFileSync(path.join(dir, 'cert.pem'));
    const server = https.createServer(
        { key: fs.readFileSync(path.join(dir, 'key.pem')), cert },
        (request, response) => response.end('{"data":{"A":"tls"}}'),
    );
    await new Promise(r => server.listen(0, '127.0.0.1', r));
    try {
        const url = `https://localhost:${server.address().port}/vault?token=TOPSECRET`;
        await t.test('refused without a truststore, and the truststore file is checked', async () => {
            const refused = await rejectsWith(PamException, () => new PamHttpProvider({ url, dataField: 'data' }).fetch());
            assert.equal(refused.message, 'Certificate could not be verified. Set a truststore in the settings.');
            const missing = await rejectsWith(PamException, () =>
                new PamHttpProvider({ url, truststore: path.join(dir, 'nope.pem') }).fetch());
            assert.ok(missing.message.startsWith('Truststore file not found: '));
            const notPem = await rejectsWith(PamException, () =>
                new PamHttpProvider({ url, truststore: path.join(dir, 'key.pem') }).fetch());
            assert.ok(notPem.message.startsWith('Could not read the truststore.'));
        });
        const skip = (await intercepted(server.address().port, cert))
            ? 'TLS inspection on this machine replaces the certificate of loopback connections'
            : false;
        await t.test('trusted with the PEM truststore', { skip }, async () => {
            const trusted = new PamHttpProvider({ url, dataField: 'data', truststore: path.join(dir, 'cert.pem') });
            assert.deepEqual([...await trusted.fetch()], [['A', 'tls']]);
        });
    } finally {
        server.closeAllConnections();
        await new Promise(r => server.close(r));
    }
});

test('a UTF-8 byte order mark does not hide the first key', () => {
    const raw = 'ï»¿A=1\r\nB=2\r\n';
    assert.deepEqual(core.parseKeyValues(raw), [['A', '1'], ['B', '2']]);
    assert.deepEqual(core.applyOverride(raw, 'A', '9'), { text: 'ï»¿A=9\r\nB=2\r\n', count: 1 });
});

test('CLI rejects an unknown flag and a missing value', async () => {
    await assert.rejects(core.runCli(['--root', 'x', '--dryrun'], () => {}), { message: 'Unknown argument: --dryrun' });
    await assert.rejects(core.runCli(['--root', 'x', '--env'], () => {}), { message: 'Missing value for --env' });
});
