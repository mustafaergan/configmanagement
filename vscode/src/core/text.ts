import { ConfigException } from './model';
import { escapeRegex } from './discovery';

// Files are processed byte-transparently: every byte maps to a single character (ISO-8859-1),
// so no untouched byte (CRLF, whitespace, unknown encoding) ever changes.
// Inserted values are converted to UTF-8 bytes and brought into the same representation.

export function raw(bytes: Uint8Array): string {
    return Buffer.from(bytes.buffer, bytes.byteOffset, bytes.byteLength).toString('latin1');
}

export function rawBytes(text: string): Buffer {
    return Buffer.from(text, 'latin1');
}

export function encodeValue(value: string): string {
    return Buffer.from(value, 'utf8').toString('latin1');
}

export function decodeValue(rawText: string): string {
    return Buffer.from(rawText, 'latin1').toString('utf8');
}

/** The UTF-8 byte order mark (EF BB BF) in the byte view, as a regular expression. */
const BOM = '\\u00EF\\u00BB\\u00BF';

/** Only the {{KEY}} form without spaces. */
const PLACEHOLDER = '\\{\\{([A-Za-z0-9_]+)\\}\\}';

export function placeholderRegex(): RegExp {
    return new RegExp(PLACEHOLDER, 'g');
}

export function placeholderKeys(rawText: string): string[] {
    const keys: string[] = [];
    for (const m of rawText.matchAll(placeholderRegex())) keys.push(m[1]);
    return keys;
}

function isNullOrEmpty(v: string | undefined): v is undefined | '' {
    return v === undefined || v === '';
}

export interface SubstituteResult {
    readonly text: string;
    readonly found: number;
    readonly replaced: number;
    readonly missing: Set<string>;
    readonly changedLines: number;
}

/**
 * Replaces only the matching {{...}} ranges. A key that is not in the vault (or is empty)
 * is left as is. The result is verified with a second, line-based computation and the size difference.
 */
export function substitute(rawText: string, secrets: ReadonlyMap<string, string>): SubstituteResult {
    const missing = new Set<string>();
    let found = 0;
    let replaced = 0;
    let delta = 0;
    // Replace with a function: $ and \ in the value are not interpreted.
    const whole = rawText.replace(placeholderRegex(), (match: string, key: string) => {
        found++;
        const v = secrets.get(key);
        if (isNullOrEmpty(v)) {
            missing.add(key);
            return match;
        }
        const e = encodeValue(v);
        replaced++;
        delta += e.length - match.length;
        return e;
    });

    let changedLines = 0;
    const joined = rawText
        .split('\n')
        .map(line => {
            const out = line.replace(placeholderRegex(), (match: string, key: string) => {
                const v = secrets.get(key);
                return isNullOrEmpty(v) ? match : encodeValue(v);
            });
            if (out !== line) changedLines++;
            return out;
        })
        .join('\n');
    if (whole !== joined || whole.length !== rawText.length + delta) {
        throw new ConfigException('Placeholder substitution verification failed (the expected size difference did not match).');
    }
    return { text: whole, found, replaced, missing, changedLines };
}

function keyRegex(key: string): RegExp {
    // Line starts are found by hand (after \n or \r) instead of the "m" flag, which would also treat
    // U+2028 / U+2029 as line breaks; in the byte view only CR and LF are line terminators.
    // The first group keeps a UTF-8 byte order mark at the start of the file, so the first line is found as well.
    return new RegExp('(^(?:' + BOM + ')?|[\\r\\n])([ \\t]*' + escapeRegex(key) + '[ \\t]*=)[^\\r\\n]*', 'g');
}

/** Overrides the value of KEY=... lines; the line ending (including \r) is preserved. Returns the new text + the number of overridden lines. */
export function applyOverride(rawText: string, key: string, value: string): { text: string; count: number } {
    let count = 0;
    const enc = encodeValue(value);
    const text = rawText.replace(keyRegex(key), (_match: string, lineStart: string, prefix: string) => {
        count++;
        return lineStart + prefix + enc;
    });
    return { text, count };
}

/** Appends at the end using the file's own line-ending style. */
export function appendOverride(rawText: string, key: string, value: string): string {
    const eol = rawText.includes('\r\n') ? '\r\n' : '\n';
    const base = rawText.length === 0 || rawText.endsWith('\n') ? rawText : rawText + eol;
    return base + key + '=' + encodeValue(value) + eol;
}

/** Simple KEY=VALUE file; lines starting with # or ! and empty lines are skipped. */
export function parseProperties(text: string): Map<string, string> {
    const map = new Map<string, string>();
    const body = text.startsWith('﻿') ? text.substring(1) : text;
    for (const line of body.split(/\r\n|\n|\r/)) {
        const t = line.trim();
        if (t.length === 0 || t.startsWith('#') || t.startsWith('!')) continue;
        const i = t.indexOf('=');
        if (i <= 0) continue;
        map.set(t.substring(0, i).trim(), t.substring(i + 1).trim());
    }
    return map;
}

// A UTF-8 byte order mark before the first key is skipped.
const KEY_VALUE_LINE = /^(?:ï»¿)?[ \t]*([A-Za-z0-9_.\-]+)[ \t]*=([^\r\n]*)$/;

/** The KEY=VALUE lines in the text (in order). */
export function parseKeyValues(rawText: string): Array<[string, string]> {
    const out: Array<[string, string]> = [];
    for (const l of rawText.split('\n')) {
        const m = KEY_VALUE_LINE.exec(l.endsWith('\r') ? l.substring(0, l.length - 1) : l);
        if (m) out.push([m[1], m[2]]);
    }
    return out;
}

/** (number of same lines, number of changed lines) - LCS based. */
export function lineDiffStats(oldBytes: Uint8Array, newBytes: Uint8Array): { same: number; changed: number } {
    const a = raw(oldBytes).split('\n');
    const b = raw(newBytes).split('\n');
    let pre = 0;
    while (pre < a.length && pre < b.length && a[pre] === b[pre]) pre++;
    let suf = 0;
    while (suf < a.length - pre && suf < b.length - pre && a[a.length - 1 - suf] === b[b.length - 1 - suf]) suf++;
    const n = a.length - pre - suf;
    const m = b.length - pre - suf;
    let lcs = 0;
    if (n > 0 && m > 0 && n * m <= 4_000_000) {
        let prev = new Int32Array(m + 1);
        let cur = new Int32Array(m + 1);
        for (let i = 1; i <= n; i++) {
            for (let j = 1; j <= m; j++) {
                cur[j] = a[pre + i - 1] === b[pre + j - 1] ? prev[j - 1] + 1 : Math.max(prev[j], cur[j - 1]);
            }
            const t = prev;
            prev = cur;
            cur = t;
        }
        lcs = prev[m];
    }
    const same = pre + suf + lcs;
    return { same, changed: Math.max(a.length, b.length) - same };
}
