// Golden vectors for the Android escrow signals codec and channel (core/crypto/EscrowEnvelopeV1.kt,
// core/escrow/EscrowSignals.kt, core/network/RelayTransport.kt), produced by the REAL web code:
//  - packages/protocol/src/envelope.ts  seal / open (envelope v1: crypto_box slots, secretbox ct, Ed25519)
//  - packages/protocol/src/payload.ts   encodePayload / decodePayload (bigint tags, ~__t escapes)
//  - packages/protocol/src/replay.ts    ReplayGuard
//  - packages/protocol/src/join.ts      joinMessage (the relay's signed join challenge)
//  - packages/trade/src/signals.ts      signalPayloadOk / parseSignalDeal (the payload schema)
//  - packages/trade/src/channels.ts     channelFor(code, 'signals' | 'escrow')
//  - apps/web/src/escrow/signals.ts     runSignals (terms exchange, resends, answers, acks, user signals)
//  - apps/moderation/src/signals.ts     sealAck (the moderator's ack, sealed to the sender alone)
//
// Every verdict below is the web's own. Randomness is a deterministic stream (sha256 of a public label
// and a counter) swapped in for libsodium's randombytes_buf, so the Android test asserts the exact bytes
// of every envelope it seals (web -> Android and Android -> web), and every accept/reject verdict.
//
// FIXED TEST KEYS ONLY: every key is SHA-256 of a public label (`seed`). None is, or may become, real.
//
// Run (from a Bamove6969/X2F checkout at origin/main with node_modules installed):
//   cp tools/signals-vectors/android-signals-vectors.mts <X2F>/tools/
//   cd <X2F> && npx tsx tools/android-signals-vectors.mts > signals-vectors.json
// then copy the output to app/src/test/resources/signals-vectors.json. The output is deterministic: a rerun
// at the same X2F commit gives the same file byte for byte. (Where node_modules lacks esbuild's platform
// binary or @babel/runtime, point ESBUILD_BINARY_PATH at an esbuild binary of the same version and
// NODE_PATH at a node_modules holding @babel/runtime.)
import { createHash } from 'node:crypto';
import sodium from 'libsodium-wrappers';
import { ROLES, type Role } from '@x2f/core';
import { ReplayGuard, canonicalJson, joinMessage, open, seal, type Identity, type Participants } from '@x2f/protocol';
import { decodePayload, encodePayload } from '../packages/protocol/src/payload.js';
import { pad } from '../packages/protocol/src/envelope.js';
import { SIGNAL_TYPES, channelFor, parseSignalDeal, signalPayloadOk, type SignalType } from '@x2f/trade';
import { runSignals, type SignalsState } from '../apps/web/src/escrow/signals.js';
import { sealAck } from '../apps/moderation/src/signals.js';

await sodium.ready;

const hex = (b: Uint8Array): string => Buffer.from(b).toString('hex');
const b64 = (b: Uint8Array): string => Buffer.from(b).toString('base64');
const unb64 = (s: string): Uint8Array => new Uint8Array(Buffer.from(s, 'base64'));
const utf8 = (s: string): Uint8Array => new TextEncoder().encode(s);
const seed = (label: string): Uint8Array => new Uint8Array(createHash('sha256').update(`x2f-android-signals-vectors/v1/${label}`).digest());
const bytesOf = (label: string, n: number): Uint8Array => {
  const out = new Uint8Array(n);
  for (let i = 0, c = 0; i < n; c++) {
    const s = seed(`${label}/${c}`);
    out.set(s.subarray(0, Math.min(32, n - i)), i);
    i += 32;
  }
  return out;
};

/** The deterministic randomness: call i of stream `label` gives bytesOf(`rng/<label>/<i>`, n). */
let rngLabel: string | null = null;
let rngCount = 0;
const realRandom = sodium.randombytes_buf;
(sodium as { randombytes_buf: unknown }).randombytes_buf = (n: number) => {
  if (rngLabel === null) throw new Error('randombytes_buf outside a fixed stream');
  return bytesOf(`rng/${rngLabel}/${rngCount++}`, n);
};
function stream(label: string): void {
  rngLabel = label;
  rngCount = 0;
}
void realRandom;

function identityFrom(label: string): Identity {
  const kp = sodium.crypto_sign_seed_keypair(seed(label));
  return {
    signPublic: hex(kp.publicKey),
    boxPublic: hex(sodium.crypto_sign_ed25519_pk_to_curve25519(kp.publicKey)),
    signSecret: kp.privateKey,
    boxSecret: sodium.crypto_sign_ed25519_sk_to_curve25519(kp.privateKey),
  };
}
const ids = { buyer: identityFrom('buyer'), seller: identityFrom('seller'), mod: identityFrom('mod'), stranger: identityFrom('stranger') };
const pub = (i: Identity) => ({ signPublic: i.signPublic, boxPublic: i.boxPublic });
const participants: Participants = { buyer: pub(ids.buyer), seller: pub(ids.seller), mod: pub(ids.mod) };

const errCode = (e: unknown): string => {
  const c = (e as { code?: unknown } | null)?.code;
  if (typeof c === 'string') return c;
  if (e instanceof TypeError) return 'type-error';
  throw e;
};

const CODE = 'ABCD-EFGH-JKMN-PQRS';
const OTHER_CODE = 'WXYZ-2345-6789-ABCD';
const channel = await channelFor(CODE, 'signals');
const escrowChannel = await channelFor(CODE, 'escrow');
const otherChannel = await channelFor(OTHER_CODE, 'signals');

const ADDR = { buyer: '4BuyerPayoutAddressForTheVectorsOnly', seller: '4SellerRefundAddressForTheVectorsOnly' } as const;
const DEAL = { poster: 'seller' as const, takeAmountAtomic: 250_000_000_000n, currency: 'USD', centsPerXmr: 15_234n, maxFiatCents: 4_000n };
const wire = (v: unknown): unknown => encodePayload(v);

// ── crypto_box_easy (the slots' primitive) ────────────────────────────

const box = [0, 1, 32, 100].map((n, i) => {
  const a = identityFrom(`box-a-${i}`);
  const b = identityFrom(`box-b-${i}`);
  const nonce = bytesOf(`box-nonce-${i}`, 24);
  const m = bytesOf(`box-m-${i}`, n);
  return { senderSecret: hex(a.boxSecret), recipientPublic: b.boxPublic, recipientSecret: hex(b.boxSecret), senderPublic: a.boxPublic, nonce: hex(nonce), m: hex(m), c: hex(sodium.crypto_box_easy(m, nonce, sodium.from_hex(b.boxPublic), a.boxSecret)) };
});

// ── payload codec ─────────────────────────────────────────────────────

const payloadValues: Array<[string, unknown]> = [
  ['empty', {}],
  ['bigints', { a: 1n, b: -5n, c: 0n, d: 123456789012345678901234567890n }],
  ['tag-escape', { __t: 'x', '~__t': 1, '~~__t': [true, null], ___t: 'not escaped' }],
  ['nested', { deal: { ...DEAL }, list: [1, 2.5, -3, 'x', false, null, [{ y: 7n }]] }],
  ['strings', { s: 'é "q" \\ \n\t \u0001   😀', e: '' }],
  ['numbers', { big: 1e21, small: 1e-7, frac: 0.1, neg: -0.5, max: 9007199254740991 }],
];
const payloadEncode = payloadValues.map(([name, v]) => ({ name, wire: canonicalJson(encodePayload(v)) }));
const payloadDecode = [
  '{"__t":"bigint","v":"01"}',
  '{"__t":"bigint","v":"-0"}',
  '{"__t":"bigint","v":"1","x":1}',
  '{"__t":"date","v":"1"}',
  '{"__t":"bigint","v":1}',
  '{"__t":"bigint","v":"-12"}',
  '{"a":{"__t":"bigint","v":"0"}}',
  '{"~__t":"bigint","v":"1"}',
  '[' .repeat(64) + ']'.repeat(64),
  '['.repeat(65) + ']'.repeat(65),
  '{"a":' .repeat(64) + '1' + '}'.repeat(64),
  '{"a":'.repeat(65) + '1' + '}'.repeat(65),
  '{"a":' .repeat(63) + '{"__t":"bigint","v":"1"}' + '}'.repeat(63),
].map((text) => {
  try {
    const v = decodePayload(JSON.parse(text));
    return { text, ok: true, reencoded: canonicalJson(encodePayload(v)) };
  } catch {
    return { text, ok: false };
  }
});

// ── seal (exact bytes for fixed randomness) ───────────────────────────

type SealCase = { name: string; trade: string; from: Role; seq: number; type: string; payload: unknown; to: readonly Role[] };
const sealCases: SealCase[] = [
  { name: 'buyer-terms', trade: channel, from: 'buyer', seq: 1, type: 'trade.terms', payload: { payoutAddress: ADDR.buyer, deal: DEAL }, to: ROLES },
  { name: 'seller-terms', trade: channel, from: 'seller', seq: 1, type: 'trade.terms', payload: { refundAddress: ADDR.seller, deal: DEAL }, to: ROLES },
  { name: 'buyer-paid', trade: channel, from: 'buyer', seq: 7, type: 'trade.paid', payload: { amountAtomic: 250_000_000_000n, fiatCents: 3_809n }, to: ROLES },
  { name: 'buyer-cancel', trade: channel, from: 'buyer', seq: 0, type: 'trade.cancel', payload: {}, to: ROLES },
  { name: 'seller-extend', trade: channel, from: 'seller', seq: 9007199254740991, type: 'trade.extend', payload: {}, to: ROLES },
  { name: 'seller-refund-request', trade: channel, from: 'seller', seq: 42, type: 'trade.refund-request', payload: {}, to: ROLES },
  { name: 'mod-ack-to-buyer', trade: channel, from: 'mod', seq: 3, type: 'trade.ack', payload: { of: 'trade.terms' }, to: ['buyer'] },
  { name: 'mod-ack-to-seller', trade: channel, from: 'mod', seq: 4, type: 'trade.ack', payload: { of: 'trade.paid' }, to: ['seller'] },
  { name: 'escrow-channel-two-recipients', trade: escrowChannel, from: 'seller', seq: 2, type: 'msig.prepare', payload: { info: 'MultisigV1' + 'a'.repeat(300) }, to: ['buyer', 'mod'] },
  { name: 'bucket-1024', trade: channel, from: 'buyer', seq: 5, type: 'x', payload: { s: 'b'.repeat(500) }, to: ROLES },
  { name: 'bucket-4096', trade: channel, from: 'buyer', seq: 6, type: 'x', payload: { s: 'ü'.repeat(1500), n: [1, 2.5, -1e21] }, to: ROLES },
  { name: 'odd-trade', trade: 'S1GN-ALSC-HANN-EL00', from: 'seller', seq: 11, type: 'trade.terms', payload: { refundAddress: ADDR.seller, deal: DEAL }, to: ['buyer', 'seller', 'mod'] },
];
const seals = [];
for (const c of sealCases) {
  stream(`seal/${c.name}`);
  const env = await seal({ trade: c.trade, from: c.from, seq: c.seq, type: c.type, payload: c.payload, to: c.to, me: ids[c.from], participants });
  seals.push({ name: c.name, trade: c.trade, from: c.from, seq: c.seq, type: c.type, payload: canonicalJson(wire(c.payload)), to: [...c.to], rng: `seal/${c.name}`, randomCalls: rngCount, frame: JSON.stringify(env) });
}
const sealErrors: Array<{ name: string; trade: unknown; from: string; seq: unknown; to: string[]; identity: string; payloadBytes?: number; code: string }> = [];
for (const [name, a] of [
  ['bad-trade-space', { trade: 'a b', from: 'buyer', seq: 1, to: ROLES, me: ids.buyer }],
  ['bad-trade-empty', { trade: '', from: 'buyer', seq: 1, to: ROLES, me: ids.buyer }],
  ['bad-trade-long', { trade: 'x'.repeat(257), from: 'buyer', seq: 1, to: ROLES, me: ids.buyer }],
  ['negative-seq', { trade: channel, from: 'buyer', seq: -1, to: ROLES, me: ids.buyer }],
  ['unsafe-seq', { trade: channel, from: 'buyer', seq: 9007199254740992, to: ROLES, me: ids.buyer }],
  ['no-recipients', { trade: channel, from: 'buyer', seq: 1, to: [], me: ids.buyer }],
  ['identity-mismatch', { trade: channel, from: 'buyer', seq: 1, to: ROLES, me: ids.seller }],
  ['stranger-identity', { trade: channel, from: 'seller', seq: 1, to: ROLES, me: ids.stranger }],
] as const) {
  stream(`seal-error/${name}`);
  try {
    await seal({ ...(a as never as { trade: string; from: Role; seq: number; to: Role[]; me: Identity }), type: 'trade.cancel', payload: {}, participants });
    throw new Error(`seal accepted ${name}`);
  } catch (e) {
    const who = a.me === ids.buyer ? 'buyer' : a.me === ids.seller ? 'seller' : 'stranger';
    sealErrors.push({ name, trade: a.trade, from: a.from, seq: a.seq, to: [...a.to], identity: who, code: errCode(e) });
  }
}
for (const [name, n] of [['plaintext-65535', 65504], ['plaintext-65536', 65505]] as const) {
  // {"payload":{"s":"<n>"},"type":"x"} is n + 31 bytes; pad() needs room for the 0x80 marker in 65536.
  stream(`seal-size/${name}`);
  try {
    const env = await seal({ trade: channel, from: 'buyer', seq: 1, type: 'x', payload: { s: 'a'.repeat(n) }, to: ROLES, me: ids.buyer, participants });
    sealErrors.push({ name, trade: channel, from: 'buyer', seq: 1, to: [...ROLES], identity: 'buyer', payloadBytes: n, code: `ok:${env.ct.length}` });
  } catch (e) {
    sealErrors.push({ name, trade: channel, from: 'buyer', seq: 1, to: [...ROLES], identity: 'buyer', payloadBytes: n, code: errCode(e) });
  }
}

// ── open (accept / reject, the web's verdict for each opener) ─────────

const SIG_DOMAIN = 'x2f/envelope/v1\0';
type Env = Record<string, unknown> & { slots: Record<string, string> };
const unsignedBody = (e: Env) => ({ v: e.v, trade: e.trade, from: e.from, seq: e.seq, slots: { buyer: e.slots.buyer, seller: e.slots.seller, mod: e.slots.mod }, nonce: e.nonce, kh: e.kh, ct: e.ct, ctNonce: e.ctNonce });
function resign(e: Env, signer: Identity): Env {
  const sig = hex(sodium.crypto_sign_detached(utf8(SIG_DOMAIN + canonicalJson(unsignedBody(e))), signer.signSecret));
  return { ...e, sig };
}
/** Builds an envelope by hand around an arbitrary padded plaintext (to reach the checks past the signature). */
function handmade(o: { trade: string; from: Role; seq: number; padded: Uint8Array; to: readonly Role[]; key?: Uint8Array; kh?: string; label: string }): Env {
  const me = ids[o.from as 'buyer' | 'seller' | 'mod'];
  const key = o.key ?? bytesOf(`${o.label}/key`, 32);
  const ctNonce = bytesOf(`${o.label}/ctNonce`, 24);
  const nonce = bytesOf(`${o.label}/nonce`, 24);
  const slots: Record<string, string> = {};
  for (const r of ROLES) slots[r] = b64(o.to.includes(r) ? sodium.crypto_box_easy(key, nonce, sodium.from_hex(participants[r].boxPublic), me.boxSecret) : bytesOf(`${o.label}/slot/${r}`, 48));
  const e = { v: 1, trade: o.trade, from: o.from, seq: o.seq, slots, nonce: b64(nonce), kh: o.kh ?? hex(sodium.crypto_generichash(32, key, null)), ct: b64(sodium.crypto_secretbox_easy(o.padded, ctNonce, key)), ctNonce: b64(ctNonce), sig: '' } as Env;
  return resign(e, me);
}
const padText = (s: string): Uint8Array => pad(utf8(s));
const rawPad = (s: string, size: number): Uint8Array => {
  const out = new Uint8Array(size);
  const b = utf8(s);
  out.set(b);
  out[b.length] = 0x80;
  return out;
};

stream('open/base');
const sellerTerms = (await seal({ trade: channel, from: 'seller', seq: 5, type: 'trade.terms', payload: { refundAddress: ADDR.seller, deal: DEAL }, to: ROLES, me: ids.seller, participants })) as unknown as Env;
const buyerPaid = (await seal({ trade: channel, from: 'buyer', seq: 8, type: 'trade.paid', payload: { amountAtomic: 1n, fiatCents: 2n }, to: ROLES, me: ids.buyer, participants })) as unknown as Env;
const ackBuyer = (await sealAck({ channel, me: ids.mod, participants, seq: 2, to: 'buyer', of: 'trade.terms' })) as unknown as Env;
const otherTrade = (await seal({ trade: otherChannel, from: 'seller', seq: 5, type: 'trade.cancel', payload: {}, to: ROLES, me: ids.seller, participants })) as unknown as Env;
const sellerOnly = (await seal({ trade: channel, from: 'buyer', seq: 3, type: 'trade.cancel', payload: {}, to: ['seller'], me: ids.buyer, participants })) as unknown as Env;
const json = (e: unknown): string => JSON.stringify(e);
const flipHex = (h: string): string => (h[0] === '0' ? '1' : '0') + h.slice(1);
const flipB64 = (s: string): string => {
  const b = unb64(s);
  b[0] ^= 1;
  return b64(b);
};

type OpenCase = { name: string; frame: string; as: Role; guardSeen?: Partial<Record<Role, number>>; guardTrade?: string; trade?: string; allowSelf?: boolean };
const openCases: OpenCase[] = [
  { name: 'ok-seller-terms-as-buyer', frame: json(sellerTerms), as: 'buyer' },
  { name: 'ok-seller-terms-as-mod', frame: json(sellerTerms), as: 'mod' },
  { name: 'self-seller-terms-as-seller', frame: json(sellerTerms), as: 'seller' },
  { name: 'self-allowed', frame: json(sellerTerms), as: 'seller', allowSelf: true },
  { name: 'ok-buyer-paid-as-seller', frame: json(buyerPaid), as: 'seller' },
  { name: 'ok-ack-as-buyer', frame: json(ackBuyer), as: 'buyer' },
  { name: 'ack-for-buyer-as-seller', frame: json(ackBuyer), as: 'seller' },
  { name: 'seller-only-as-buyer-self', frame: json(sellerOnly), as: 'buyer' },
  { name: 'seller-only-as-mod', frame: json(sellerOnly), as: 'mod' },
  { name: 'seller-only-as-seller', frame: json(sellerOnly), as: 'seller' },
  { name: 'replay-equal-seq', frame: json(sellerTerms), as: 'buyer', guardSeen: { seller: 5 } },
  { name: 'replay-older-seq', frame: json(sellerTerms), as: 'buyer', guardSeen: { seller: 6 } },
  { name: 'newer-than-seen', frame: json(sellerTerms), as: 'buyer', guardSeen: { seller: 4, buyer: 100, mod: 9 } },
  { name: 'other-sender-seen', frame: json(sellerTerms), as: 'buyer', guardSeen: { mod: 50 } },
  { name: 'wrong-trade', frame: json(otherTrade), as: 'buyer' },
  { name: 'guard-for-other-trade', frame: json(sellerTerms), as: 'buyer', guardTrade: otherChannel },
  { name: 'sig-flipped', frame: json({ ...sellerTerms, sig: flipHex(sellerTerms.sig as string) }), as: 'buyer' },
  { name: 'sig-uppercase', frame: json({ ...sellerTerms, sig: (sellerTerms.sig as string).toUpperCase() }), as: 'buyer' },
  { name: 'sig-by-stranger', frame: json(resign(sellerTerms, ids.stranger)), as: 'buyer' },
  { name: 'sig-by-buyer-claims-seller', frame: json(resign(sellerTerms, ids.buyer)), as: 'mod' },
  { name: 'sig-by-opener-claims-seller', frame: json(resign(sellerTerms, ids.buyer)), as: 'buyer' },
  { name: 'sig-by-mod-claims-seller', frame: json(resign(sellerTerms, ids.mod)), as: 'buyer' },
  { name: 'sig-of-other-envelope', frame: json({ ...sellerTerms, sig: buyerPaid.sig }), as: 'mod' },
  { name: 'from-relabelled', frame: json({ ...sellerTerms, from: 'mod' }), as: 'buyer' },
  { name: 'from-unknown', frame: json({ ...sellerTerms, from: 'admin' }), as: 'buyer' },
  { name: 'from-long', frame: json({ ...sellerTerms, from: 'x'.repeat(17) }), as: 'buyer' },
  { name: 'from-number', frame: json({ ...sellerTerms, from: 1 }), as: 'buyer' },
  { name: 'seq-changed', frame: json({ ...sellerTerms, seq: 6 }), as: 'buyer' },
  { name: 'seq-negative', frame: json({ ...sellerTerms, seq: -5 }), as: 'buyer' },
  { name: 'seq-string', frame: json({ ...sellerTerms, seq: '5' }), as: 'buyer' },
  { name: 'seq-fraction', frame: json({ ...sellerTerms, seq: 5.5 }), as: 'buyer' },
  { name: 'seq-written-5.0', frame: json(sellerTerms).replace('"seq":5,', '"seq":5.0,'), as: 'buyer' },
  { name: 'seq-written-5e0', frame: json(sellerTerms).replace('"seq":5,', '"seq":5e0,'), as: 'buyer' },
  { name: 'seq-unsafe', frame: json({ ...sellerTerms, seq: 9007199254740992 }), as: 'buyer' },
  { name: 'v-2', frame: json({ ...sellerTerms, v: 2 }), as: 'buyer' },
  { name: 'v-written-1.0', frame: json(sellerTerms).replace('{"v":1,', '{"v":1.0,'), as: 'buyer' },
  { name: 'v-string', frame: json({ ...sellerTerms, v: '1' }), as: 'buyer' },
  { name: 'extra-key', frame: json({ ...sellerTerms, extra: 1 }), as: 'buyer' },
  { name: 'missing-key', frame: json({ ...sellerTerms, kh: undefined }), as: 'buyer' },
  { name: 'duplicate-key-last-wins', frame: json(sellerTerms).replace('{"v":1,', '{"v":7,"v":1,'), as: 'buyer' },
  { name: 'not-an-object', frame: json([sellerTerms]), as: 'buyer' },
  { name: 'null', frame: 'null', as: 'buyer' },
  { name: 'slots-extra', frame: json({ ...sellerTerms, slots: { ...sellerTerms.slots, admin: sellerTerms.slots.mod } }), as: 'buyer' },
  { name: 'slots-missing', frame: json({ ...sellerTerms, slots: { buyer: sellerTerms.slots.buyer, seller: sellerTerms.slots.seller } }), as: 'buyer' },
  { name: 'slot-flipped-mine', frame: json({ ...sellerTerms, slots: { ...sellerTerms.slots, buyer: flipB64(sellerTerms.slots.buyer) } }), as: 'buyer' },
  { name: 'slot-flipped-resigned', frame: json(resign({ ...sellerTerms, slots: { ...sellerTerms.slots, buyer: flipB64(sellerTerms.slots.buyer) } } as Env, ids.seller)), as: 'buyer' },
  { name: 'slot-other-resigned', frame: json(resign({ ...sellerTerms, slots: { ...sellerTerms.slots, mod: flipB64(sellerTerms.slots.mod) } } as Env, ids.seller)), as: 'buyer' },
  { name: 'slot-short', frame: json(resign({ ...sellerTerms, slots: { ...sellerTerms.slots, mod: b64(new Uint8Array(47)) } } as Env, ids.seller)), as: 'buyer' },
  { name: 'slot-noncanonical-b64', frame: json(resign({ ...sellerTerms, slots: { ...sellerTerms.slots, mod: (sellerTerms.slots.mod as string).slice(0, 63) + '=' } } as Env, ids.seller)), as: 'buyer' },
  { name: 'nonce-short', frame: json(resign({ ...sellerTerms, nonce: b64(new Uint8Array(23)) } as Env, ids.seller)), as: 'buyer' },
  { name: 'ctNonce-flipped-resigned', frame: json(resign({ ...sellerTerms, ctNonce: flipB64(sellerTerms.ctNonce as string) } as Env, ids.seller)), as: 'buyer' },
  { name: 'kh-flipped-resigned', frame: json(resign({ ...sellerTerms, kh: flipHex(sellerTerms.kh as string) } as Env, ids.seller)), as: 'buyer' },
  { name: 'kh-uppercase', frame: json(resign({ ...sellerTerms, kh: (sellerTerms.kh as string).toUpperCase() } as Env, ids.seller)), as: 'buyer' },
  { name: 'ct-flipped-resigned', frame: json(resign({ ...sellerTerms, ct: flipB64(sellerTerms.ct as string) } as Env, ids.seller)), as: 'buyer' },
  { name: 'ct-bad-length', frame: json(resign({ ...sellerTerms, ct: b64(new Uint8Array(270)) } as Env, ids.seller)), as: 'buyer' },
  { name: 'ct-whitespace-b64', frame: json({ ...sellerTerms, ct: ' ' + (sellerTerms.ct as string) }), as: 'buyer' },
  { name: 'pt-ok-handmade', frame: json(handmade({ label: 'h1', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: padText('{"payload":{},"type":"trade.extend"}') })), as: 'buyer' },
  { name: 'pt-key-order', frame: json(handmade({ label: 'h2', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: padText('{"type":"trade.extend","payload":{}}') })), as: 'buyer' },
  { name: 'pt-whitespace', frame: json(handmade({ label: 'h3', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: padText('{"payload": {},"type":"trade.extend"}') })), as: 'buyer' },
  { name: 'pt-extra-key', frame: json(handmade({ label: 'h4', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: padText('{"a":1,"payload":{},"type":"trade.extend"}') })), as: 'buyer' },
  { name: 'pt-type-number', frame: json(handmade({ label: 'h5', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: padText('{"payload":{},"type":1}') })), as: 'buyer' },
  { name: 'pt-bad-tag', frame: json(handmade({ label: 'h6', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: padText('{"payload":{"a":{"__t":"bigint","v":"01"}},"type":"trade.paid"}') })), as: 'buyer' },
  { name: 'pt-escaped-u', frame: json(handmade({ label: 'h7', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: padText('{"payload":{"a":"\\u0041"},"type":"x"}') })), as: 'buyer' },
  { name: 'pt-number-form', frame: json(handmade({ label: 'h8', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: padText('{"payload":{"a":1.0},"type":"x"}') })), as: 'buyer' },
  { name: 'pt-big-number-ok', frame: json(handmade({ label: 'h8b', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: padText('{"payload":{"a":1e+21,"b":1e-7,"c":-0.5},"type":"x"}') })), as: 'buyer' },
  { name: 'pt-bom', frame: json(handmade({ label: 'h9', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: padText('﻿{"payload":{},"type":"x"}') })), as: 'buyer' },
  { name: 'pt-bad-utf8', frame: json(handmade({ label: 'h10', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: (() => { const p = padText('{"payload":{"a":"xx"},"type":"x"}'); p[18] = 0xff; return p; })() })), as: 'buyer' },
  { name: 'pt-no-marker', frame: json(handmade({ label: 'h11', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: new Uint8Array(256) })), as: 'buyer' },
  { name: 'pt-bucket-too-large', frame: json(handmade({ label: 'h12', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: rawPad('{"payload":{},"type":"x"}', 1024) })), as: 'buyer' },
  { name: 'pt-not-bucket', frame: json(handmade({ label: 'h13', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: rawPad('{"payload":{},"type":"x"}', 300) })), as: 'buyer' },
  { name: 'pt-kh-of-other-key', frame: json(handmade({ label: 'h14', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: padText('{"payload":{},"type":"x"}'), kh: hex(sodium.crypto_generichash(32, seed('other-key'), null)) })), as: 'buyer' },
  { name: 'pt-escaped-tag-key', frame: json(handmade({ label: 'h15', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: padText('{"payload":{"~__t":"bigint","v":"1"},"type":"x"}') })), as: 'buyer' },
  { name: 'pt-duplicate-inner-key', frame: json(handmade({ label: 'h16', trade: channel, from: 'seller', seq: 9, to: ROLES, padded: padText('{"payload":{"a":1,"a":1},"type":"x"}') })), as: 'buyer' },
];
const opens = [];
for (const c of openCases) {
  const trade = c.trade ?? channel;
  const guard = ReplayGuard.from({ trade: c.guardTrade ?? trade, seen: c.guardSeen ?? {} });
  const base = { name: c.name, frame: c.frame, as: c.as, trade, guardTrade: c.guardTrade ?? trade, guardSeen: c.guardSeen ?? {}, allowSelf: c.allowSelf === true };
  try {
    const o = await open(JSON.parse(c.frame), { me: ids[c.as], myRole: c.as, participants, trade, guard, allowSelf: c.allowSelf });
    opens.push({ ...base, ok: true, type: o.type, from: o.from, payload: canonicalJson(encodePayload(o.payload)), guardAfter: guard.toJSON().seen });
  } catch (e) {
    opens.push({ ...base, ok: false, code: errCode(e), guardAfter: guard.toJSON().seen });
  }
}
const openArgErrors = [];
for (const [name, parts] of [
  ['shared-sign-key', { ...participants, mod: participants.seller }],
  ['shared-box-key-case', { ...participants, mod: { signPublic: participants.mod.signPublic, boxPublic: participants.buyer.boxPublic.toUpperCase() } }],
] as const) {
  try {
    await open(sellerTerms, { me: ids.buyer, myRole: 'buyer', participants: parts as Participants, trade: channel, guard: new ReplayGuard(channel) });
    openArgErrors.push({ name, code: 'ok' });
  } catch (e) {
    openArgErrors.push({ name, participants: parts, code: errCode(e) });
  }
}

// ── relay join ─────────────────────────────────────────────────────────

const joins = [];
for (const [i, role] of (['buyer', 'seller', 'mod'] as const).entries()) {
  const challenge = b64(bytesOf(`challenge-${i}`, 32));
  const msg = joinMessage(channel, role, challenge);
  const sig = sodium.crypto_sign_detached(msg, ids[role].signSecret);
  joins.push({ code: channel, role, challenge, message: hex(msg), frame: JSON.stringify({ role, sig: b64(sig) }) });
}
const joinErrors = [];
for (const [name, code, role, challenge] of [
  ['short-challenge', channel, 'buyer', b64(new Uint8Array(31))],
  ['long-challenge', channel, 'buyer', b64(new Uint8Array(33))],
  ['noncanonical-challenge', channel, 'buyer', b64(new Uint8Array(32)).slice(0, 42) + 'B='],
  ['url-safe-challenge', channel, 'buyer', '-'.repeat(42) + 'A='],
  ['nul-in-code', 'AB\0CD', 'buyer', b64(new Uint8Array(32))],
  ['bad-role', channel, 'admin', b64(new Uint8Array(32))],
] as const) {
  try {
    joinMessage(code, role as Role, challenge);
    joinErrors.push({ name, code, role, challenge, ok: true });
  } catch (e) {
    joinErrors.push({ name, code, role, challenge, ok: false, error: errCode(e) });
  }
}

// ── signal schema ─────────────────────────────────────────────────────

const dealWire = canonicalJson(wire(DEAL));
const schemaCases: Array<[string, string, string]> = [];
const add = (type: string, from: string, p: unknown) => schemaCases.push([type, from, canonicalJson(wire(p))]);
for (const from of ['buyer', 'seller', 'mod']) {
  add('trade.terms', from, { payoutAddress: ADDR.buyer, deal: DEAL });
  add('trade.terms', from, { refundAddress: ADDR.seller, deal: DEAL });
  add('trade.paid', from, { amountAtomic: 1n, fiatCents: 1n });
  for (const t of ['trade.cancel', 'trade.extend', 'trade.refund-request']) add(t, from, {});
  add('trade.ack', from, { of: 'trade.terms' });
}
for (const of of [...SIGNAL_TYPES, 'trade.unknown', 1]) add('trade.ack', 'mod', { of });
add('trade.ack', 'mod', { of: 'trade.terms', extra: 1 });
add('trade.ack', 'mod', {});
add('trade.terms', 'buyer', { payoutAddress: 'a'.repeat(256), deal: DEAL });
add('trade.terms', 'buyer', { payoutAddress: 'a'.repeat(257), deal: DEAL });
add('trade.terms', 'buyer', { payoutAddress: '😀'.repeat(128), deal: DEAL });
add('trade.terms', 'buyer', { payoutAddress: '😀'.repeat(129), deal: DEAL });
add('trade.terms', 'buyer', { payoutAddress: '', deal: DEAL });
add('trade.terms', 'buyer', { payoutAddress: 5, deal: DEAL });
add('trade.terms', 'buyer', { payoutAddress: ADDR.buyer, deal: DEAL, extra: null });
add('trade.terms', 'buyer', { payoutAddress: ADDR.buyer });
add('trade.terms', 'buyer', { payoutAddress: ADDR.buyer, deal: { ...DEAL, poster: 'buyer' } });
add('trade.terms', 'buyer', { payoutAddress: ADDR.buyer, deal: { ...DEAL, poster: 'mod' } });
add('trade.terms', 'buyer', { payoutAddress: ADDR.buyer, deal: { ...DEAL, currency: 'usd' } });
add('trade.terms', 'buyer', { payoutAddress: ADDR.buyer, deal: { ...DEAL, currency: 'USDT' } });
add('trade.terms', 'buyer', { payoutAddress: ADDR.buyer, deal: { ...DEAL, currency: 'ÜSD' } });
add('trade.terms', 'buyer', { payoutAddress: ADDR.buyer, deal: { ...DEAL, takeAmountAtomic: 0n } });
add('trade.terms', 'buyer', { payoutAddress: ADDR.buyer, deal: { ...DEAL, centsPerXmr: -1n } });
add('trade.terms', 'buyer', { payoutAddress: ADDR.buyer, deal: { ...DEAL, maxFiatCents: 4000 } });
add('trade.terms', 'buyer', { payoutAddress: ADDR.buyer, deal: { ...DEAL, maxFiatCents: '4000' } });
add('trade.terms', 'buyer', { payoutAddress: ADDR.buyer, deal: { ...DEAL, lienRecoveryAtomic: 1n } });
add('trade.terms', 'buyer', { payoutAddress: ADDR.buyer, deal: [] });
add('trade.terms', 'buyer', { payoutAddress: ADDR.buyer, deal: 1n });
add('trade.paid', 'buyer', { amountAtomic: 0n, fiatCents: 1n });
add('trade.paid', 'buyer', { amountAtomic: 1n, fiatCents: -1n });
add('trade.paid', 'buyer', { amountAtomic: 1, fiatCents: 1n });
add('trade.paid', 'buyer', { amountAtomic: 1n });
add('trade.paid', 'buyer', { amountAtomic: 1n, fiatCents: 1n, more: 1n });
add('trade.paid', 'buyer', {});
add('trade.cancel', 'buyer', { x: 1 });
add('trade.cancel', 'buyer', { __t: 'x' });
add('trade.cancel', 'buyer', []);
add('trade.cancel', 'buyer', null);
add('trade.cancel', 'buyer', 'x');
add('trade.cancel', 'buyer', 5n);
add('trade.unknown', 'buyer', {});
const schema = schemaCases.map(([type, from, payloadWire]) => {
  const p = decodePayload(JSON.parse(payloadWire)) as Record<string, unknown>;
  const known = (SIGNAL_TYPES as readonly string[]).includes(type);
  const ok = known && signalPayloadOk(type as SignalType, from as Role, p);
  const dealOk = typeof p === 'object' && p !== null && !Array.isArray(p) && 'deal' in p ? parseSignalDeal(p.deal) !== null : null;
  return { type, from, payload: payloadWire, ok, dealOk };
});

// ── runSignals traces ─────────────────────────────────────────────────

type Ev = Record<string, unknown>;
const stateWire = (s: SignalsState): string => canonicalJson(encodePayload({ ...s, guard: { trade: s.guard.trade, seen: { ...s.guard.seen } } }));

/** Inbound frames, sealed before the trace runs (each from its own fixed stream). */
async function inbound(label: string, o: { trade?: string; from: Role | 'stranger-as-seller'; seq: number; type: string; payload: unknown; to?: readonly Role[] }): Promise<string> {
  stream(`inbound/${label}`);
  const from: Role = o.from === 'stranger-as-seller' ? 'seller' : o.from;
  const env = await seal({ trade: o.trade ?? channel, from, seq: o.seq, type: o.type, payload: o.payload, to: o.to ?? ROLES, me: ids[from], participants });
  if (o.from === 'stranger-as-seller') return JSON.stringify(resign(env as unknown as Env, ids.stranger));
  return JSON.stringify(env);
}

type Step =
  | { kind: 'frame'; frame: string }
  | { kind: 'reconnect' }
  | { kind: 'send'; type: string; amountAtomic?: string; fiatCents?: string }
  | { kind: 'transport-end' };

async function trace(name: string, role: 'buyer' | 'seller', answerMs: number, stepsIn: Step[], state0?: SignalsState) {
  const events: Ev[] = [];
  const queue: unknown[] = [];
  const waiters: Array<(v: unknown) => void> = [];
  let reconnect: (() => void) | null = null;
  const transport = {
    send(e: unknown) {
      events.push({ kind: 'send', frame: JSON.stringify(e) });
    },
    next() {
      if (queue.length > 0) return Promise.resolve(queue.shift());
      return new Promise((resolve) => waiters.push(resolve));
    },
    onReconnect(cb: () => void) {
      reconnect = cb;
    },
    close() {},
  };
  const settle = async () => {
    for (let i = 0; i < 40; i++) await new Promise((r) => setImmediate(r));
  };
  const peer = role === 'buyer' ? 'seller' : 'buyer';
  const initial: SignalsState = state0 ?? { guard: { trade: channel, seen: {} }, seq: 0, theirAddress: null, theirDeal: null, termsAcked: false };
  stream(`trace/${name}`);
  const h = runSignals({
    channel,
    role,
    me: ids[role],
    participants,
    transport: transport as never,
    state: structuredClone(initial),
    ownAddress: ADDR[role],
    deal: DEAL,
    attestedTheirAddress: ADDR[peer],
    save: async (s) => void events.push({ kind: 'save', state: stateWire(s) }),
    absorb: (type, from, p) => void events.push({ kind: 'absorb', type, from, payload: canonicalJson(encodePayload(p)) }),
    onSignal: (type, from, p) => void events.push({ kind: 'signal', type, from, payload: canonicalJson(encodePayload(p)) }),
    onIgnored: (reason) => void events.push({ kind: 'ignored', reason }),
    resendMs: 1e9,
    answerMs,
  });
  await settle();
  const out: Array<{ step: Step | { kind: 'start' }; events: Ev[] }> = [{ step: { kind: 'start' }, events: events.splice(0) }];
  for (const step of stepsIn) {
    if (step.kind === 'frame') {
      const raw = JSON.parse(step.frame);
      const w = waiters.shift();
      if (w) w(raw);
      else queue.push(raw);
    } else if (step.kind === 'reconnect') {
      reconnect?.();
    } else if (step.kind === 'send') {
      const payload = step.type === 'trade.paid' ? { amountAtomic: BigInt(step.amountAtomic!), fiatCents: BigInt(step.fiatCents!) } : undefined;
      await h.send(step.type as never, payload).catch((e: unknown) => events.push({ kind: 'rejected', code: errCode(e) }));
    }
    await settle();
    out.push({ step, events: events.splice(0) });
  }
  h.stop();
  rngLabel = null;
  return { name, role, answerMs, initialState: stateWire(initial), rng: `trace/${name}`, steps: out };
}

const B = {
  terms1: await inbound('b-terms1', { from: 'seller', seq: 1, type: 'trade.terms', payload: { refundAddress: ADDR.seller, deal: DEAL } }),
  terms2: await inbound('b-terms2', { from: 'seller', seq: 2, type: 'trade.terms', payload: { refundAddress: ADDR.seller, deal: DEAL } }),
  terms3: await inbound('b-terms3', { from: 'seller', seq: 3, type: 'trade.terms', payload: { refundAddress: ADDR.seller, deal: DEAL } }),
  attacker4: await inbound('b-attacker4', { from: 'seller', seq: 4, type: 'trade.terms', payload: { refundAddress: '4Attacker', deal: DEAL } }),
  paid5: await inbound('b-paid5', { from: 'seller', seq: 5, type: 'trade.paid', payload: { amountAtomic: 1n, fiatCents: 1n } }),
  ack1: await inbound('b-ack1', { from: 'mod', seq: 1, type: 'trade.ack', payload: { of: 'trade.terms' }, to: ['buyer'] }),
  stranger: await inbound('b-stranger', { from: 'stranger-as-seller', seq: 50, type: 'trade.extend', payload: {} }),
  otherTrade: await inbound('b-other', { trade: otherChannel, from: 'seller', seq: 51, type: 'trade.extend', payload: {} }),
  extend6: await inbound('b-extend6', { from: 'seller', seq: 6, type: 'trade.extend', payload: {} }),
  ackSeller: await inbound('b-ack-seller', { from: 'mod', seq: 2, type: 'trade.ack', payload: { of: 'trade.terms' }, to: ['seller'] }),
  unknown7: await inbound('b-unknown7', { from: 'seller', seq: 7, type: 'trade.foo', payload: {} }),
  ackPaid3: await inbound('b-ack-paid3', { from: 'mod', seq: 3, type: 'trade.ack', payload: { of: 'trade.paid' }, to: ['buyer'] }),
  extendExtra8: await inbound('b-extend-extra8', { from: 'seller', seq: 8, type: 'trade.extend', payload: { x: 1 } }),
};
const S = {
  dealMismatch1: await inbound('s-deal1', { from: 'buyer', seq: 1, type: 'trade.terms', payload: { payoutAddress: ADDR.buyer, deal: { ...DEAL, centsPerXmr: 15_235n } } }),
  terms2: await inbound('s-terms2', { from: 'buyer', seq: 2, type: 'trade.terms', payload: { payoutAddress: ADDR.buyer, deal: DEAL } }),
  terms3: await inbound('s-terms3', { from: 'buyer', seq: 3, type: 'trade.terms', payload: { payoutAddress: ADDR.buyer, deal: DEAL } }),
  terms4: await inbound('s-terms4', { from: 'buyer', seq: 4, type: 'trade.terms', payload: { payoutAddress: ADDR.buyer, deal: DEAL } }),
  terms5: await inbound('s-terms5', { from: 'buyer', seq: 5, type: 'trade.terms', payload: { payoutAddress: ADDR.buyer, deal: DEAL } }),
  paid6: await inbound('s-paid6', { from: 'buyer', seq: 6, type: 'trade.paid', payload: { amountAtomic: 250_000_000_000n, fiatCents: 3_809n } }),
  ackPaid: await inbound('s-ack-paid', { from: 'mod', seq: 1, type: 'trade.ack', payload: { of: 'trade.paid' }, to: ['seller'] }),
  ackTerms: await inbound('s-ack-terms', { from: 'mod', seq: 4, type: 'trade.ack', payload: { of: 'trade.terms' }, to: ['seller'] }),
  modTerms: await inbound('s-mod-terms', { from: 'mod', seq: 3, type: 'trade.terms', payload: { refundAddress: ADDR.seller, deal: DEAL } }),
  wrongKey: await inbound('s-wrong-key', { from: 'buyer', seq: 7, type: 'trade.terms', payload: { refundAddress: ADDR.buyer, deal: DEAL } }),
};
const f = (frame: string): Step => ({ kind: 'frame', frame });
const traces = [
  await trace('buyer-full', 'buyer', 0, [
    f(B.terms1), f(B.terms2), f(B.terms3), f(B.terms3), f(B.attacker4), f(B.paid5), { kind: 'reconnect' }, f(B.ack1), { kind: 'reconnect' },
    { kind: 'send', type: 'trade.paid', amountAtomic: '250000000000', fiatCents: '3809' }, { kind: 'send', type: 'trade.cancel' },
    { kind: 'send', type: 'trade.extend' }, { kind: 'send', type: 'trade.terms' }, { kind: 'send', type: 'trade.ack' }, { kind: 'send', type: 'trade.paid', amountAtomic: '0', fiatCents: '1' },
    f(B.stranger), f(B.otherTrade), f(B.extend6), f(B.ackSeller), f(B.unknown7), f(B.ackPaid3), f(B.extendExtra8),
  ]),
  await trace('seller-slow-answers', 'seller', 1e9, [
    { kind: 'reconnect' }, f(S.dealMismatch1), f(S.terms2), f(S.terms3), f(S.terms4), f(S.terms5), f(S.paid6), f(S.ackPaid), { kind: 'reconnect' },
    f(S.modTerms), f(S.wrongKey), f(S.modTerms), f(S.ackTerms), { kind: 'reconnect' },
    { kind: 'send', type: 'trade.extend' }, { kind: 'send', type: 'trade.refund-request' }, { kind: 'send', type: 'trade.cancel' },
  ]),
  // A reload: the stored state (guard, seq, adopted terms, ack) is resumed; the old frames are replays.
  await trace('buyer-resumed', 'buyer', 0, [f(B.terms1), f(B.terms3), f(B.ack1), f(B.extend6), { kind: 'reconnect' }], {
    guard: { trade: channel, seen: { seller: 3, mod: 1 } },
    seq: 4,
    theirAddress: ADDR.seller,
    theirDeal: { ...DEAL },
    termsAcked: true,
  }),
];

const out = {
  generator: 'tools/signals-vectors/android-signals-vectors.mts',
  source: 'Bamove6969/X2F origin/main: packages/protocol (envelope, payload, replay, join), packages/trade/src/{signals,channels}.ts, apps/web/src/escrow/signals.ts, apps/moderation/src/signals.ts',
  seedLabel: 'sha256("x2f-android-signals-vectors/v1/" + label); bytesOf(label, n) = concat(seed(label + "/" + i)) truncated; rng stream call i = bytesOf("rng/" + stream + "/" + i, n)',
  code: CODE,
  otherCode: OTHER_CODE,
  channels: { signals: channel, escrow: escrowChannel, otherSignals: otherChannel },
  identities: Object.fromEntries(Object.entries(ids).map(([k, v]) => [k, { seedLabel: k, signPublic: v.signPublic, boxPublic: v.boxPublic }])),
  addresses: ADDR,
  deal: dealWire,
  box,
  payloadEncode,
  payloadDecode,
  seals,
  sealErrors,
  opens,
  openArgErrors,
  joins,
  joinErrors,
  schema,
  traces,
};
process.stdout.write(JSON.stringify(out, null, 1) + '\n');
