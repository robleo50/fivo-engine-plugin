// Copyright Linkworks Inc.
// Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
// <https://polyformproject.org/licenses/strict/1.0.0>.
//
// Makes a test signing key and rule sets signed with it, for the plugin's unit tests:
//   node sign-test-rules.mjs <output folder>
// The byte rule is the contract's: Ed25519 over "fivo.rules.v1\n" + text (UTF-8), base64url.
// The key is made at run time and never leaves the output folder; nothing here is committed.
import { Buffer } from 'node:buffer';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import process from 'node:process';

const out = process.argv[2];
if (!out) {
  process.stderr.write('usage: node sign-test-rules.mjs <output folder>\n');
  process.exit(2);
}
fs.mkdirSync(out, { recursive: true });
const { publicKey, privateKey } = crypto.generateKeyPairSync('ed25519');
const other = crypto.generateKeyPairSync('ed25519');
const sign = (text, key = privateKey) =>
  crypto.sign(null, Buffer.from('fivo.rules.v1\n' + text, 'utf8'), key).toString('base64url');
const SERVER = 'server-test-1';
const set = (patch = {}) =>
  JSON.stringify({
    format: 1,
    version: 1,
    server_id: SERVER,
    issued_at: 1798761600000,
    mode: 'watch',
    rules: { outside_no_tls: 'on', retention_short: 'off' },
    inside: ['10.0.0.0/8', 'inside.example'],
    approved: [{ channel_id: null, host: 'partner.example', port: 6661 }],
    channels: { '11111111-1111-4111-8111-111111111111': { phi: false } },
    min_prune_days: 30,
    note: 'h\u00e9llo \u2713 "quoted"',
    ...patch,
  });
const body = (text, sig) => JSON.stringify({ text, sig });
const signed = (text, key) => body(text, sign(text, key));
const v1 = set();
const big = set({ version: 9, padding: 'x'.repeat(2 * 1024 * 1024) });
// In order: the tests send them one after the other to one plugin.
const cases = [
  { name: 'not JSON', body: 'not json', accepted: false, reason: 'bad_request' },
  {
    name: 'no signature field',
    body: JSON.stringify({ text: v1 }),
    accepted: false,
    reason: 'bad_request',
  },
  {
    name: 'signed by another key',
    body: signed(v1, other.privateKey),
    accepted: false,
    reason: 'bad_signature',
  },
  {
    name: 'text changed after signing',
    body: body(v1 + ' ', sign(v1)),
    accepted: false,
    reason: 'bad_signature',
  },
  {
    name: 'signed without the context line',
    body: body(v1, crypto.sign(null, Buffer.from(v1, 'utf8'), privateKey).toString('base64url')),
    accepted: false,
    reason: 'bad_signature',
  },
  {
    name: 'another engine',
    body: signed(set({ server_id: 'server-test-2' })),
    accepted: false,
    reason: 'wrong_server',
  },
  {
    name: 'a mode that refuses',
    body: signed(set({ mode: 'refuse' })),
    accepted: false,
    reason: 'bad_mode',
  },
  {
    name: 'unknown format',
    body: signed(set({ format: 2 })),
    accepted: false,
    reason: 'bad_format',
  },
  {
    name: 'signed text that is not a rule set',
    body: signed('[1,2]'),
    accepted: false,
    reason: 'bad_format',
  },
  { name: 'more than 2 MB', body: signed(big), accepted: false, reason: 'too_large' },
  { name: 'version 1', body: signed(v1), accepted: true, version: 1 },
  { name: 'version 1 again', body: signed(v1), accepted: false, reason: 'old_version' },
  { name: 'version 3', body: signed(set({ version: 3 })), accepted: true, version: 3 },
  {
    name: 'version 2 after 3',
    body: signed(set({ version: 2 })),
    accepted: false,
    reason: 'old_version',
  },
];
const jwk = publicKey.export({ format: 'jwk' });
fs.writeFileSync(path.join(out, 'public-key-raw.txt'), jwk.x + '\n');
fs.writeFileSync(
  path.join(out, 'public-key.pem'),
  publicKey.export({ type: 'spki', format: 'pem' }),
);
fs.writeFileSync(path.join(out, 'cases.json'), JSON.stringify(cases));
process.stdout.write(`signed ${cases.length} rule set cases for the tests\n`);
