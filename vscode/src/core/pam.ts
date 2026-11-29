import * as fs from 'fs';
import * as http from 'http';
import * as https from 'https';
import * as tls from 'tls';

/** A vault error that is shown to the user. Messages never contain the URL (or the token inside it). */
export class PamException extends Error {
    constructor(message: string) {
        super(message);
        this.name = 'PamException';
    }
}

/** If the vault product changes, only the implementation of this interface changes. */
export interface SecretProvider {
    fetch(): Promise<Map<string, string>>;
}

export interface PamSettings {
    /** Full address, including the token. Never split into parts. */
    readonly url: string;
    /** Response field holding the key->value map. If empty, the root object is used. */
    readonly dataField?: string;
    readonly connectTimeoutMs?: number;
    readonly readTimeoutMs?: number;
    /** PEM (.pem/.crt/.cer) certificate file with a custom CA. */
    readonly truststore?: string | null;
}

const MAX_REDIRECTS = 5;

const TLS_CODES = new Set([
    'UNABLE_TO_VERIFY_LEAF_SIGNATURE', 'UNABLE_TO_GET_ISSUER_CERT', 'UNABLE_TO_GET_ISSUER_CERT_LOCALLY',
    'SELF_SIGNED_CERT_IN_CHAIN', 'DEPTH_ZERO_SELF_SIGNED_CERT', 'CERT_HAS_EXPIRED', 'CERT_NOT_YET_VALID',
    'CERT_UNTRUSTED', 'CERT_REJECTED', 'CERT_REVOKED', 'CERT_SIGNATURE_FAILURE', 'CERT_CHAIN_TOO_LONG',
    'HOSTNAME_MISMATCH', 'INVALID_CA', 'INVALID_PURPOSE', 'UNABLE_TO_GET_CRL', 'EPROTO',
]);

const UNREACHABLE_CODES = new Set([
    'ETIMEDOUT', 'ESOCKETTIMEDOUT', 'ECONNREFUSED', 'ENOTFOUND', 'EAI_AGAIN', 'EAI_FAIL', 'EAI_NODATA', 'EAI_NONAME',
    'EHOSTUNREACH', 'ENETUNREACH', 'EHOSTDOWN', 'ENETDOWN', 'EADDRNOTAVAIL',
]);

class TimeoutError extends Error {
    readonly code = 'ETIMEDOUT';
}

interface RawResponse {
    readonly status: number;
    readonly body: Buffer;
    readonly location: string | undefined;
}

export class PamHttpProvider implements SecretProvider {
    requestCount = 0;

    private readonly dataField: string;
    private readonly connectTimeoutMs: number;
    private readonly readTimeoutMs: number;

    constructor(private readonly s: PamSettings) {
        this.dataField = s.dataField ?? '';
        this.connectTimeoutMs = s.connectTimeoutMs ?? 5000;
        this.readTimeoutMs = s.readTimeoutMs ?? 15000;
    }

    async fetch(): Promise<Map<string, string>> {
        if (this.s.url.trim().length === 0) throw new PamException('PAM URL is not set.');
        let url: URL;
        try {
            url = new URL(this.s.url.trim());
        } catch {
            throw new PamException('PAM URL is invalid.');
        }
        if (url.protocol !== 'http:' && url.protocol !== 'https:') throw new PamException('PAM URL is invalid.');
        const ca = url.protocol === 'https:' && this.s.truststore && this.s.truststore.trim().length > 0
            ? this.certificates(this.s.truststore.trim())
            : undefined;

        let response: RawResponse;
        try {
            response = await this.get(url, ca);
            // Redirects are followed like a browser would, but never from one protocol to the other.
            for (let i = 0; i < MAX_REDIRECTS && isRedirect(response); i++) {
                let next: URL;
                try {
                    next = new URL(response.location as string, url);
                } catch {
                    break;
                }
                if (next.protocol !== url.protocol) break;
                url = next;
                response = await this.get(url, ca);
            }
        } catch (e) {
            throw describe(e, this.connectTimeoutMs + this.readTimeoutMs);
        }
        const code = response.status;
        if (code === 401 || code === 403) throw new PamException('Token is invalid or has no access to this vault.');
        if (code === 404) throw new PamException('Vault address not found.');
        if (code < 200 || code > 299) throw new PamException(`The PAM server returned HTTP ${code}.`);
        return extractSecrets(response.body.toString('utf8'), this.dataField);
    }

    private get(url: URL, ca: string[] | undefined): Promise<RawResponse> {
        return new Promise<RawResponse>((resolve, reject) => {
            const options: https.RequestOptions = {
                method: 'GET',
                headers: { 'Content-Type': 'application/json', Accept: 'application/json', Connection: 'close' },
            };
            if (ca !== undefined) options.ca = ca;
            this.requestCount++;
            const lib = url.protocol === 'https:' ? https : http;
            let settled = false;
            const finish = (error: unknown, value?: RawResponse): void => {
                if (settled) return;
                settled = true;
                clearTimeout(connectTimer);
                if (error !== null) reject(error);
                else resolve(value as RawResponse);
            };
            const request = lib.request(url, options, response => {
                clearTimeout(connectTimer);
                const chunks: Buffer[] = [];
                response.on('data', (c: Buffer) => chunks.push(c));
                response.on('error', e => finish(e));
                response.on('aborted', () => finish(new Error('aborted')));
                response.on('end', () => finish(null, {
                    status: response.statusCode ?? 0,
                    body: Buffer.concat(chunks),
                    location: response.headers.location,
                }));
            });
            const connectTimer = setTimeout(() => request.destroy(new TimeoutError('connect timeout')), this.connectTimeoutMs);
            request.on('socket', socket => {
                const connected = (): void => {
                    clearTimeout(connectTimer);
                    socket.setTimeout(this.readTimeoutMs, () => request.destroy(new TimeoutError('read timeout')));
                };
                if (socket.connecting) socket.once('connect', connected);
                else connected();
            });
            request.on('error', e => finish(e));
            request.end();
        });
    }

    /** The custom CA is added to the default ones (bundled and, where the runtime offers them, the system store). */
    private certificates(file: string): string[] {
        let text: string;
        try {
            if (!fs.statSync(file).isFile()) throw new Error('not a file');
            text = fs.readFileSync(file, 'latin1');
        } catch {
            throw new PamException(`Truststore file not found: ${file}`);
        }
        const own = text.match(/-----BEGIN CERTIFICATE-----[\s\S]*?-----END CERTIFICATE-----/g);
        if (own === null) {
            throw new PamException('Could not read the truststore. Only PEM certificate files (.pem, .crt, .cer) are supported.');
        }
        const all = [...tls.rootCertificates];
        try {
            const getCACertificates = (tls as unknown as { getCACertificates?: (type: string) => string[] }).getCACertificates;
            if (typeof getCACertificates === 'function') all.push(...getCACertificates('system'));
        } catch {
            // the system store is optional
        }
        all.push(...own);
        return all;
    }
}

function isRedirect(r: RawResponse): boolean {
    return [301, 302, 303, 307, 308].includes(r.status) && typeof r.location === 'string' && r.location.length > 0;
}

/** Turns a network error into a message without the URL, the host or the raw error text. */
function describe(e: unknown, limitMs: number): PamException {
    if (e instanceof PamException) return e;
    const code = String((e as NodeJS.ErrnoException | undefined)?.code ?? '');
    if (TLS_CODES.has(code) || code.startsWith('ERR_TLS') || code.startsWith('ERR_SSL') || code.startsWith('ERR_OSSL')) {
        return new PamException('Certificate could not be verified. Set a truststore in the settings.');
    }
    if (UNREACHABLE_CODES.has(code)) {
        return new PamException(
            `Cannot reach the PAM server (${Math.floor(limitMs / 1000)} s limit). Check network / firewall access.`,
        );
    }
    return new PamException(`PAM request failed (${/^[A-Z0-9_]+$/.test(code) ? code : 'I/O error'}).`);
}

/**
 * Values entered by hand instead of fetched from the vault: a JSON object of key -> value.
 * A full vault response may be pasted as well: if the data field is present it is used, otherwise the root object.
 */
export class ManualJsonProvider implements SecretProvider {
    constructor(private readonly json: string, private readonly dataField: string = '') {}

    async fetch(): Promise<Map<string, string>> {
        return this.fetchSync();
    }

    fetchSync(): Map<string, string> {
        const text = this.json.startsWith('﻿') ? this.json.substring(1) : this.json;
        if (text.trim().length === 0) throw new PamException('Manual values are empty.');
        return extractSecrets(text, this.dataField, 'The manual input', true);
    }
}

/** A JSON number kept as it was written, so that long numbers do not lose digits. */
class RawNumber {
    constructor(readonly text: string) {}
}

function isObject(v: unknown): v is Record<string, unknown> {
    return typeof v === 'object' && v !== null && !Array.isArray(v) && !(v instanceof RawNumber);
}

export function extractSecrets(body: string, dataField: string, what = 'The response', fieldOptional = false): Map<string, string> {
    let root: unknown;
    try {
        const reviver = function (this: unknown, _key: string, value: unknown, context?: { source?: string }): unknown {
            return typeof value === 'number' && typeof context?.source === 'string' ? new RawNumber(context.source) : value;
        };
        root = JSON.parse(body, reviver as (this: unknown, key: string, value: unknown) => unknown);
    } catch {
        throw new PamException(`${what} is not valid JSON.`);
    }
    if (!isObject(root)) throw new PamException(`${what} is not a JSON object.`);
    const field = dataField.trim();
    const el = field.length === 0 || !Object.prototype.hasOwnProperty.call(root, field) ? undefined : root[field];
    let data: Record<string, unknown>;
    if (field.length === 0) data = root;
    else if (isObject(el)) data = el;
    else if (fieldOptional) data = root;
    else throw new PamException(`${what} has no '${field}' field. Fields received: [${Object.keys(root).join(', ')}]`);

    const map = new Map<string, string>();
    for (const k of Object.keys(data)) {
        const v = data[k];
        if (typeof v === 'string') map.set(k, v);
        else if (v instanceof RawNumber) map.set(k, v.text);
        else if (typeof v === 'number' || typeof v === 'boolean') map.set(k, String(v));
    }
    return map;
}

/** In-memory cache with a TTL. NOT reset when the branch changes: secrets belong to the environment. */
export class SecretCache {
    private readonly map = new Map<string, { at: number; data: Map<string, string> }>();

    constructor(private readonly clock: () => number = Date.now) {}

    async get(
        key: string, ttlMinutes: number, refresh: boolean, loader: () => Promise<Map<string, string>>,
    ): Promise<Map<string, string>> {
        const now = this.clock();
        if (!refresh && ttlMinutes > 0) {
            const hit = this.map.get(key);
            if (hit !== undefined && now - hit.at < ttlMinutes * 60_000) return hit.data;
        }
        const data = await loader();
        this.map.set(key, { at: now, data });
        return data;
    }

    clear(): void {
        this.map.clear();
    }
}
