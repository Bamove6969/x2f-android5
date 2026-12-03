// Golden vectors for the Android trade chat codec (envelope v2), produced by the REAL web code:
// @x2f/protocol (chatV2.ts, envelope.ts, sealed.ts, payload.ts) and apps/web/src/chat/chatCrypto.ts.
// Every verdict below is the web's own (its seal/open/verify functions are called here), so the
// Android test (app/src/test/.../ChatV2GoldenVectorsTest.kt) asserts byte-for-byte parity in both
// directions: web -> Android (open/verify/unwrap of web-made data, including random nonces) and
// Android -> web (exact bytes for fixed nonces and fixed ephemeral keys).
//
// FIXED TEST KEYS ONLY: every key is SHA-256 of a public label (`seed`). None is, or may become, real.
//
// Run (from a Bamove6969/X2F checkout at origin/main with node_modules installed):
//   cp tools/chat-vectors/android-chat-v2-vectors.mts <X2F>/tools/
//   cd <X2F> && npx tsx tools/android-chat-v2-vectors.mts > chat-v2-vectors.json
// then copy the output to app/src/test/resources/chat-v2-vectors.json.
import { createHash } from 'node:crypto';
import sodium from 'libsodium-wrappers';
import {
  CHAT_KEY_RECORD_KEYS,
  ReplayGuard,
  canonicalJson,
  chatKeyHash,
  hsalsa20,
  makeChatKeyRecord,
  openChat,
  openChatKeyRecord,
  openSealed,
  sealChat,
  sealTo,
  signChatEnvelope,
  unwrapChatKey,
  verifyChatKeyRecord,
} from '@x2f/protocol';
import { pad, unpad } from '../packages/protocol/src/envelope.js';
import { encodePayload } from '../packages/protocol/src/payload.js';
import { chatIdentityProofBytes } from '@x2f/trade';
import {
  chatChannel,
  checkChatText,
  newChatState,
  openChatMessage,
  sealChatMessage,
  sealChatNotice,
  signChatIdentity,
  type ChatState,
} from '../apps/web/src/chat/chatCrypto.js';
import { CHAT_NOTICES } from '../apps/web/src/chat/notices.js';

await sodium.ready;

const hex = (b: Uint8Array): string => Buffer.from(b).toString('hex');
const unhex = (h: string): Uint8Array => new Uint8Array(Buffer.from(h, 'hex'));
const utf8 = (s: string): Uint8Array => new TextEncoder().encode(s);
const b64 = (b: Uint8Array): string => Buffer.from(b).toString('base64');
const unb64 = (s: string): Uint8Array => new Uint8Array(Buffer.from(s, 'base64'));
const seed = (label: string): Uint8Array => new Uint8Array(createHash('sha256').update(`x2f-android-chat-v2-vectors/v1/${label}`).digest());
const bytesOf = (label: string, n: number): Uint8Array => {
  const out = new Uint8Array(n);
  for (let i = 0, c = 0; i < n; c++) {
    const s = seed(`${label}/${c}`);
    out.set(s.subarray(0, Math.min(32, n - i)), i);
    i += 32;
  }
  return out;
};

function identityFrom(label: string) {
  const kp = sodium.crypto_sign_seed_keypair(seed(label));
  return {
    signPublic: hex(kp.publicKey),
    boxPublic: hex(sodium.crypto_sign_ed25519_pk_to_curve25519(kp.publicKey)),
    signSecret: kp.privateKey,
    boxSecret: sodium.crypto_sign_ed25519_sk_to_curve25519(kp.privateKey),
  };
}
const ids = { buyer: identityFrom('buyer'), seller: identityFrom('seller'), mod: identityFrom('mod'), stranger: identityFrom('stranger') };
const pub = (i: typeof ids.buyer) => ({ signPublic: i.signPublic, boxPublic: i.boxPublic });
const participants = { buyer: pub(ids.buyer), seller: pub(ids.seller), mod: pub(ids.mod) };

/** Runs `fn` with libsodium's randombytes_buf returning `fixed` (the envelope nonce). */
async function withFixedRandom<T>(fixed: Uint8Array, fn: () => Promise<T>): Promise<T> {
  const real = sodium.randombytes_buf;
  (sodium as { randombytes_buf: unknown }).randombytes_buf = (n: number) => {
    if (n !== fixed.length) throw new Error(`unexpected randombytes_buf(${n})`);
    return fixed.slice();
  };
  try {
    return await fn();
  } finally {
    (sodium as { randombytes_buf: unknown }).randombytes_buf = real;
  }
}

const errCode = (e: unknown): string => {
  const c = (e as { code?: unknown } | null)?.code;
  if (typeof c === 'string') return c;
  if (e instanceof TypeError) return 'type-error';
  throw e;
};

const CODE = 'ABCD-EFGH-JKMN-PQRS';
const OTHER_CODE = 'WXYZ-2345-6789-ABCD';
const channel = await chatChannel(CODE);
const otherChannel = await chatChannel(OTHER_CODE);
const tk = seed('tk');
const otherTk = seed('other-tk');
const tkh = await chatKeyHash(tk);

// ── primitives ─────────────────────────────────────────────────────────

const blake2b = [
  { outLen: 32, in: '', key: null },
  { outLen: 32, in: hex(utf8('abc')), key: null },
  { outLen: 24, in: hex(bytesOf('blake-in', 64)), key: null },
  { outLen: 64, in: hex(bytesOf('blake-in-long', 200)), key: null },
  { outLen: 32, in: hex(bytesOf('blake-in', 129)), key: hex(seed('blake-key')) },
].map((v) => ({ ...v, out: hex(sodium.crypto_generichash(v.outLen, unhex(v.in), v.key === null ? null : unhex(v.key))) }));

const xchacha = [0, 1, 64, 255, 300].map((n, i) => {
  const key = seed(`xc-key-${i}`);
  const nonce = bytesOf(`xc-nonce-${i}`, 24);
  const ad = i % 2 === 0 ? bytesOf(`xc-ad-${i}`, 7 + i) : new Uint8Array(0);
  const msg = bytesOf(`xc-msg-${i}`, n);
  return { key: hex(key), nonce: hex(nonce), ad: hex(ad), msg: hex(msg), ct: hex(sodium.crypto_aead_xchacha20poly1305_ietf_encrypt(msg, ad, null, nonce, key)) };
});

const hsalsa = [0, 1, 2].map((i) => {
  const key = seed(`hs-key-${i}`);
  const input = i === 0 ? new Uint8Array(16) : bytesOf(`hs-in-${i}`, 16);
  return { key: hex(key), input: hex(input), out: hex(hsalsa20(key, input)) };
});
// crypto_box_beforenm = HSalsa20(X25519(sk, pk), 0^16): the web's own hsalsa20 agrees with libsodium.
const beforenm = (() => {
  const shared = sodium.crypto_scalarmult(ids.buyer.boxSecret, unhex(ids.seller.boxPublic));
  const k = sodium.crypto_box_beforenm(unhex(ids.seller.boxPublic), ids.buyer.boxSecret);
  if (hex(hsalsa20(shared)) !== hex(k)) throw new Error('hsalsa20 disagrees with crypto_box_beforenm');
  return { secret: hex(ids.buyer.boxSecret), public: ids.seller.boxPublic, shared: hex(shared), k: hex(k) };
})();

const secretbox = [0, 32, 100].map((n, i) => {
  const key = seed(`sb-key-${i}`);
  const nonce = bytesOf(`sb-nonce-${i}`, 24);
  const msg = bytesOf(`sb-msg-${i}`, n);
  return { key: hex(key), nonce: hex(nonce), msg: hex(msg), ct: hex(sodium.crypto_secretbox_easy(msg, nonce, key)) };
});

const ed25519 = ['buyer', 'seller', 'mod', 'stranger'].map((label) => {
  const i = ids[label as keyof typeof ids];
  const msg = utf8(`x2f ed25519 vector ${label}`);
  return {
    label,
    seed: hex(seed(label)),
    signPublic: i.signPublic,
    signSecret: hex(i.signSecret),
    boxPublic: i.boxPublic,
    boxSecret: hex(i.boxSecret),
    msg: hex(msg),
    sig: hex(sodium.crypto_sign_detached(msg, i.signSecret)),
  };
});

// ── padding ─────────────────────────────────────────────────────────────

const padLengths = [0, 1, 254, 255, 256, 1022, 1023, 1024, 4095, 4096, 16383, 16384, 65534, 65535].map((n) => {
  let padded: number | null = null;
  let error: string | null = null;
  try {
    const p = pad(new Uint8Array(n).fill(0x41));
    padded = p.length;
    if (p[n] !== 0x80 || p.subarray(n + 1).some((b) => b !== 0)) throw new Error('pad layout');
  } catch (e) {
    error = errCode(e);
  }
  return { len: n, padded, error };
});
function unpadCase(name: string, bytes: Uint8Array) {
  try {
    return { name, padded: hex(bytes), ok: true, data: hex(unpad(bytes)) };
  } catch (e) {
    return { name, padded: hex(bytes), ok: false, code: errCode(e) };
  }
}
const mk = (len: number, data: number[], marker: number | null, extra?: [number, number]) => {
  const b = new Uint8Array(len);
  b.set(data);
  if (marker !== null) b[data.length] = marker;
  if (extra) b[extra[0]] = extra[1];
  return b;
};
const unpadCases = [
  unpadCase('valid-256', mk(256, [1, 2, 3, 0, 5], 0x80)),
  unpadCase('valid-empty', mk(256, [], 0x80)),
  unpadCase('valid-255-data', mk(256, new Array(255).fill(7), 0x80)),
  unpadCase('valid-1024', mk(1024, new Array(300).fill(9), 0x80)),
  unpadCase('data-ends-in-zero', mk(256, [0x80, 0, 0], 0x80)),
  unpadCase('no-marker', mk(256, [1, 2, 3], null)),
  unpadCase('all-zero', new Uint8Array(256)),
  unpadCase('marker-81', mk(256, [1, 2, 3], 0x81)),
  unpadCase('bucket-too-large', mk(1024, [1, 2, 3], 0x80)),
  unpadCase('not-a-bucket-300', mk(300, [1, 2, 3], 0x80)),
  unpadCase('not-a-bucket-255', mk(255, [1, 2, 3], 0x80)),
  unpadCase('junk-after-marker', mk(256, [1, 2, 3], 0x80, [200, 1])),
];

// ── chat text checks ───────────────────────────────────────────────────

const textCases = [
  'hello', '', '   ', '\n\t', '​', '​hi', 'a­b', 'tab\there', 'line\nbreak', 'cr\rhere',
  '‮evil', 'zwj \u{1F468}‍\u{1F469}‍\u{1F467}', 'rlm ‏ ok', 'alm ؜ ok', 'zwnj ‌ ok',
  'bom ﻿', 'nul \u0000', 'del \u007f', 'c1 \u0085', 'tag \u{E0041}', 'cgj ͏', 'hangul ㅤ',
  '\ud800 lone', 'lone \udc00', 'pair \u{1F600}', 'x'.repeat(2000), 'x'.repeat(2001), 'é'.repeat(1000), 'é'.repeat(1000) + 'x',
  'word joiner ⁠', 'lrm ‎', 'lre ‪', 'interlinear ￹',
].map((text) => {
  try {
    checkChatText(text);
    return { text, verdict: 'ok' };
  } catch (e) {
    return { text, verdict: errCode(e) };
  }
});

// ── envelope v2: seal (fixed nonce, exact bytes) ────────────────────────

const state0 = (): ChatState => newChatState(channel);
const stateWith = (nextSeq: number, seen: Partial<Record<'buyer' | 'seller' | 'mod', number>>): ChatState => {
  const g = new ReplayGuard(channel);
  for (const [r, s] of Object.entries(seen)) g.accept(r as 'buyer', s as number);
  return { channel, nextSeq, guard: g.toJSON() };
};
const overhead = canonicalJson({ type: 'chat.msg', payload: { text: '' } }).length;
const sealCases: Array<{ name: string; role: 'buyer' | 'seller'; state: ChatState; text?: string; notice?: string }> = [
  { name: 'buyer-hello', role: 'buyer', state: state0(), text: 'hello' },
  { name: 'seller-unicode', role: 'seller', state: state0(), text: 'Hi! \u{1F44B} Grüße — "quoted" \\ back / slash <tag> & é́' },
  { name: 'buyer-allowed-hidden', role: 'buyer', state: stateWith(1, { buyer: 0 }), text: 'tab\tline\nzwj \u{1F468}‍\u{1F469} rlm‏ zwnj‌ alm؜ lrm‎' },
  { name: 'buyer-bucket-edge-255', role: 'buyer', state: stateWith(2, {}), text: 'e'.repeat(255 - overhead) },
  { name: 'buyer-bucket-edge-256', role: 'buyer', state: stateWith(3, {}), text: 'f'.repeat(256 - overhead) },
  { name: 'seller-max-2000', role: 'seller', state: stateWith(5, { seller: 4, buyer: 9 }), text: 'é'.repeat(1000) },
  { name: 'seller-escapes-2000', role: 'seller', state: stateWith(6, {}), text: '"\\'.repeat(500) + '\n'.repeat(1000) },
  { name: 'buyer-seen-own-ahead', role: 'buyer', state: stateWith(2, { buyer: 7 }), text: 'seq from guard' },
  { name: 'buyer-notice', role: 'buyer', state: stateWith(9, {}), notice: 'proof-code-hidden' },
];
const sealVectors = [];
for (const [i, c] of sealCases.entries()) {
  const nonce = bytesOf(`seal-nonce-${c.name}`, 24);
  const me = ids[c.role];
  const r = await withFixedRandom(nonce, () =>
    c.notice !== undefined
      ? sealChatNotice({ role: c.role, me, participants, state: c.state, notice: c.notice as 'proof-code-hidden', tk })
      : sealChatMessage({ role: c.role, me, participants, state: c.state, text: c.text!, tk }),
  );
  const env = r.envelope as Record<string, unknown>;
  const payload = c.notice !== undefined ? { text: CHAT_NOTICES[c.notice as 'proof-code-hidden'], notice: c.notice } : { text: c.text! };
  const plaintext = canonicalJson({ type: 'chat.msg', payload: encodePayload(payload) });
  // The web opens what it sealed (as another member, a fresh state).
  const opened = await openChatMessage(env, { role: c.role === 'buyer' ? 'seller' : 'buyer', me: ids[c.role === 'buyer' ? 'seller' : 'buyer'], participants, state: state0(), tk });
  if (opened.message.text !== payload.text) throw new Error(`seal ${c.name}: does not reopen`);
  sealVectors.push({
    name: c.name,
    role: c.role,
    stateBefore: c.state,
    text: c.text ?? null,
    notice: c.notice ?? null,
    nonce: hex(nonce),
    plaintext,
    paddedLen: pad(utf8(plaintext)).length,
    envelope: env,
    envelopeJson: JSON.stringify(env),
    nextSeqAfter: r.state.nextSeq,
    signedMessage: `x2f/chat-envelope/v2\u0000${canonicalJson({ v: env.v, trade: env.trade, from: env.from, seq: env.seq, nonce: env.nonce, ct: env.ct })}`,
    ad: `x2f/chat/v2\u0000${channel}\u0000${c.role}\u0000${env.seq}`,
  });
  void i;
}
// The moderator's line (sealChat directly: the web's moderation service signs as `mod`).
const modNonce = bytesOf('seal-nonce-mod', 24);
const modEnv = await withFixedRandom(modNonce, () => sealChat({ trade: channel, from: 'mod', seq: 0, type: 'chat.msg', payload: { text: 'A moderator has joined.' }, tk, me: ids.mod }));

// ── envelope v2: open (web -> Android verdicts) ─────────────────────────

/** Encrypts `plaintextBytes` (already padded or not) under `key` with the AD for (trade, from, seq), signed by `signer`. */
async function forge(o: { trade?: string; from: 'buyer' | 'seller' | 'mod'; seq: number; padded: Uint8Array; key?: Uint8Array; adSeq?: number; adTrade?: string; signer: typeof ids.buyer; nonceLabel: string }) {
  const trade = o.trade ?? channel;
  const nonce = bytesOf(o.nonceLabel, 24);
  const ad = utf8(`x2f/chat/v2\u0000${o.adTrade ?? trade}\u0000${o.from}\u0000${o.adSeq ?? o.seq}`);
  const ct = sodium.crypto_aead_xchacha20poly1305_ietf_encrypt(o.padded, ad, null, nonce, o.key ?? tk);
  return signChatEnvelope({ v: 2, trade, from: o.from, seq: o.seq, nonce: b64(nonce), ct: b64(ct) }, o.signer);
}
const padText = (s: string): Uint8Array => pad(utf8(s));
const plain = (payload: unknown, type = 'chat.msg'): string => canonicalJson({ type, payload: encodePayload(payload) });

const base = sealVectors[0]!.envelope as Record<string, string | number>;
const flipB64 = (s: string, at = 0): string => {
  const b = unb64(s);
  b[at]! ^= 0x01;
  return b64(b);
};
const flipHex = (s: string, at = 0): string => {
  const b = unhex(s);
  b[at]! ^= 0x01;
  return hex(b);
};

type OpenCase = { name: string; envelope: unknown; state?: ChatState; modMayPost?: boolean; key?: 'tk' | 'other'; reader?: 'buyer' | 'seller' };
const randomBuyer = await sealChatMessage({ role: 'buyer', me: ids.buyer, participants, state: stateWith(20, {}), text: 'random nonce from the web \u{1F512}', tk });
const randomSeller = await sealChatMessage({ role: 'seller', me: ids.seller, participants, state: stateWith(21, {}), text: 'another random nonce', tk });
const openCases: OpenCase[] = [
  ...sealVectors.map((v) => ({ name: `sealed-${v.name}`, envelope: v.envelope })),
  { name: 'random-nonce-buyer', envelope: randomBuyer.envelope },
  { name: 'random-nonce-seller', envelope: randomSeller.envelope, reader: 'seller' as const },
  { name: 'own-line-reread', envelope: base, reader: 'buyer' as const },
  { name: 'mod-in-dispute', envelope: modEnv, modMayPost: true },
  { name: 'mod-outside-dispute', envelope: modEnv, modMayPost: false },
  { name: 'replay-same-seq', envelope: base, state: stateWith(0, { buyer: 0 }) },
  { name: 'replay-older-seq', envelope: base, state: stateWith(0, { buyer: 3 }) },
  { name: 'newer-than-seen', envelope: sealVectors[2]!.envelope, state: stateWith(0, { buyer: 0 }) },
  { name: 'sig-flipped', envelope: { ...base, sig: flipHex(base.sig as string, 5) } },
  { name: 'sig-uppercase', envelope: { ...base, sig: (base.sig as string).toUpperCase() } },
  { name: 'sig-short', envelope: { ...base, sig: (base.sig as string).slice(0, 126) } },
  { name: 'ct-flipped-unsigned', envelope: { ...base, ct: flipB64(base.ct as string, 40) } },
  { name: 'nonce-flipped-unsigned', envelope: { ...base, nonce: flipB64(base.nonce as string, 3) } },
  { name: 'seq-changed-unsigned', envelope: { ...base, seq: 1 } },
  { name: 'from-changed-unsigned', envelope: { ...base, from: 'seller' } },
  { name: 'ct-flipped-resigned', envelope: await signChatEnvelope({ v: 2, trade: base.trade, from: base.from, seq: base.seq, nonce: base.nonce, ct: flipB64(base.ct as string, 40) }, ids.buyer as never) },
  { name: 'wrong-ad-seq', envelope: await forge({ from: 'buyer', seq: 2, adSeq: 1, padded: padText(plain({ text: 'x' })), signer: ids.buyer, nonceLabel: 'f1' }) },
  { name: 'wrong-ad-trade', envelope: await forge({ from: 'buyer', seq: 2, adTrade: otherChannel, padded: padText(plain({ text: 'x' })), signer: ids.buyer, nonceLabel: 'f2' }) },
  { name: 'wrong-key', envelope: await forge({ from: 'buyer', seq: 2, key: otherTk, padded: padText(plain({ text: 'x' })), signer: ids.buyer, nonceLabel: 'f3' }) },
  { name: 'reader-wrong-key', envelope: base, key: 'other' as const },
  { name: 'wrong-trade', envelope: await forge({ trade: otherChannel, from: 'buyer', seq: 2, padded: padText(plain({ text: 'x' })), signer: ids.buyer, nonceLabel: 'f4' }) },
  { name: 'stranger-signed-as-buyer', envelope: await forge({ from: 'buyer', seq: 2, padded: padText(plain({ text: 'x' })), signer: ids.stranger, nonceLabel: 'f5' }) },
  { name: 'seller-signed-as-buyer', envelope: await forge({ from: 'buyer', seq: 2, padded: padText(plain({ text: 'x' })), signer: ids.seller, nonceLabel: 'f6' }) },
  { name: 'bad-padding-no-marker', envelope: await forge({ from: 'buyer', seq: 2, padded: (() => { const b = new Uint8Array(256); b.set(utf8(plain({ text: 'x' }))); return b; })(), signer: ids.buyer, nonceLabel: 'f7' }) },
  { name: 'bad-padding-bucket-too-large', envelope: await forge({ from: 'buyer', seq: 2, padded: (() => { const b = new Uint8Array(1024); const p = utf8(plain({ text: 'x' })); b.set(p); b[p.length] = 0x80; return b; })(), signer: ids.buyer, nonceLabel: 'f8' }) },
  { name: 'bad-padding-junk', envelope: await forge({ from: 'buyer', seq: 2, padded: (() => { const b = padText(plain({ text: 'x' })); b[250] = 7; return b; })(), signer: ids.buyer, nonceLabel: 'f9' }) },
  { name: 'non-canonical-whitespace', envelope: await forge({ from: 'buyer', seq: 2, padded: padText('{"payload": {"text":"x"},"type":"chat.msg"}'), signer: ids.buyer, nonceLabel: 'f10' }) },
  { name: 'non-canonical-key-order', envelope: await forge({ from: 'buyer', seq: 2, padded: padText('{"type":"chat.msg","payload":{"text":"x"}}'), signer: ids.buyer, nonceLabel: 'f11' }) },
  { name: 'non-canonical-escape', envelope: await forge({ from: 'buyer', seq: 2, padded: padText('{"payload":{"text":"\\u0078"},"type":"chat.msg"}'), signer: ids.buyer, nonceLabel: 'f12' }) },
  { name: 'not-json', envelope: await forge({ from: 'buyer', seq: 2, padded: padText('hello'), signer: ids.buyer, nonceLabel: 'f13' }) },
  { name: 'bad-utf8', envelope: await forge({ from: 'buyer', seq: 2, padded: pad(new Uint8Array([0x7b, 0xff, 0x7d])), signer: ids.buyer, nonceLabel: 'f14' }) },
  { name: 'extra-inner-key', envelope: await forge({ from: 'buyer', seq: 2, padded: padText(canonicalJson({ type: 'chat.msg', payload: { text: 'x' }, x: 1 })), signer: ids.buyer, nonceLabel: 'f15' }) },
  { name: 'other-type', envelope: await forge({ from: 'buyer', seq: 2, padded: padText(plain({ text: 'x' }, 'chat.other')), signer: ids.buyer, nonceLabel: 'f16' }) },
  { name: 'payload-extra-key', envelope: await forge({ from: 'buyer', seq: 2, padded: padText(plain({ text: 'x', y: 'z' })), signer: ids.buyer, nonceLabel: 'f17' }) },
  { name: 'payload-text-number', envelope: await forge({ from: 'buyer', seq: 2, padded: padText(plain({ text: 5 })), signer: ids.buyer, nonceLabel: 'f18' }) },
  { name: 'payload-forbidden-char', envelope: await forge({ from: 'buyer', seq: 2, padded: padText(plain({ text: 'pay 12​34' })), signer: ids.buyer, nonceLabel: 'f19' }) },
  { name: 'payload-empty-text', envelope: await forge({ from: 'buyer', seq: 2, padded: padText(plain({ text: ' ' })), signer: ids.buyer, nonceLabel: 'f20' }) },
  { name: 'payload-too-long-text', envelope: await forge({ from: 'buyer', seq: 2, padded: padText(plain({ text: 'y'.repeat(2001) })), signer: ids.buyer, nonceLabel: 'f21' }) },
  { name: 'notice-wrong-words', envelope: await forge({ from: 'buyer', seq: 2, padded: padText(plain({ text: 'Proof is fine', notice: 'proof-code-hidden' })), signer: ids.buyer, nonceLabel: 'f22' }) },
  { name: 'notice-unknown', envelope: await forge({ from: 'buyer', seq: 2, padded: padText(plain({ text: 'x', notice: 'toString' })), signer: ids.buyer, nonceLabel: 'f23' }) },
  { name: 'notice-from-mod', envelope: await forge({ from: 'mod', seq: 3, padded: padText(plain({ text: CHAT_NOTICES['proof-code-hidden'], notice: 'proof-code-hidden' })), signer: ids.mod, nonceLabel: 'f24' }), modMayPost: true },
  { name: 'payload-bigint-tag', envelope: await forge({ from: 'buyer', seq: 2, padded: padText(canonicalJson({ type: 'chat.msg', payload: { text: { __t: 'bigint', v: '5' } } })), signer: ids.buyer, nonceLabel: 'f25' }) },
  { name: 'v1-shaped', envelope: { v: 1, trade: channel, from: 'buyer', seq: 0, slots: { buyer: 'AA==', seller: 'AA==', mod: 'AA==' }, nonce: base.nonce, kh: '00'.repeat(32), ct: base.ct, ctNonce: base.nonce, sig: base.sig } },
  { name: 'v3-key', envelope: { ...base, v: 3 } },
  { name: 'extra-key', envelope: { ...base, to: 'buyer' } },
  { name: 'missing-key', envelope: (() => { const { sig: _s, ...rest } = base; return rest; })() },
  { name: 'seq-negative', envelope: { ...base, seq: -1 } },
  { name: 'seq-fraction', envelope: { ...base, seq: 1.5 } },
  { name: 'seq-string', envelope: { ...base, seq: '0' } },
  { name: 'from-unknown', envelope: { ...base, from: 'admin' } },
  { name: 'nonce-noncanonical-b64', envelope: (() => { const n = base.nonce as string; return { ...base, nonce: n.slice(0, -1) + (n.endsWith('A') ? 'B' : 'A') }; })() },
  { name: 'nonce-short', envelope: { ...base, nonce: b64(new Uint8Array(23)) } },
  { name: 'ct-not-a-bucket', envelope: { ...base, ct: b64(new Uint8Array(300)) } },
  { name: 'ct-url-b64', envelope: { ...base, ct: (base.ct as string).replace(/\+/g, '-').replace(/\//g, '_') } },
  { name: 'trade-other-channel-unsigned', envelope: { ...base, trade: otherChannel } },
];
const openVectors = [];
for (const c of openCases) {
  const reader = c.reader ?? 'seller';
  const state = c.state ?? state0();
  let expect: Record<string, unknown>;
  try {
    const r = await openChatMessage(structuredClone(c.envelope), { role: reader, me: ids[reader], participants, state, tk: c.key === 'other' ? otherTk : tk, modMayPost: c.modMayPost === true });
    expect = { ok: true, from: r.message.from, seq: r.message.seq, text: r.message.text, notice: r.message.notice ?? null, guardAfter: r.state.guard };
  } catch (e) {
    expect = { ok: false, code: errCode(e) };
  }
  openVectors.push({ name: c.name, reader, key: c.key ?? 'tk', modMayPost: c.modMayPost === true, stateBefore: state, envelopeJson: JSON.stringify(c.envelope), expect });
}
// Belt and braces: the protocol's openChat agrees with chatCrypto on the plain verdict of the base line.
await openChat(base, { tk, trade: channel, participants, guard: new ReplayGuard(channel) });

// ── key record (TK wraps) ───────────────────────────────────────────────

// Web-made (random ephemeral keys): Android must verify it and open both copies.
const webRecord = await makeChatKeyRecord({ chat: channel, by: 'buyer', tk, me: ids.buyer as never, participants });
// Exact bytes: crypto_box_seal with a FIXED ephemeral secret, i.e. epk || crypto_box_easy(m, blake2b-24(epk || pk), pk, esk),
// which is what crypto_box_seal does inside; checked by the web's own unwrap.
function sealFixed(recipientBoxPublic: string, m: Uint8Array, label: string) {
  const esk = seed(`eph-${label}`);
  const epk = sodium.crypto_scalarmult_base(esk);
  const pk = unhex(recipientBoxPublic);
  const nonce = sodium.crypto_generichash(24, new Uint8Array([...epk, ...pk]), null);
  const box = sodium.crypto_box_easy(m, nonce, pk, esk);
  return { esk: hex(esk), sealed: new Uint8Array([...epk, ...box]) };
}
const wrapB = sealFixed(ids.buyer.boxPublic, tk, 'buyer');
const wrapS = sealFixed(ids.seller.boxPublic, tk, 'seller');
const detBody = { v: 1, chat: channel, tkh, by: 'seller', wrapBuyer: b64(wrapB.sealed), wrapSeller: b64(wrapS.sealed) };
const detRecord = { ...detBody, sig: hex(sodium.crypto_sign_detached(utf8('x2f/chat-key-record/v1\u0000' + canonicalJson(detBody)), ids.seller.signSecret)) };
await verifyChatKeyRecord(detRecord, { chat: channel, participants });
for (const r of ['buyer', 'seller'] as const) {
  const got = await openChatKeyRecord(detRecord as never, r, ids[r] as never);
  if (hex(got) !== hex(tk)) throw new Error('deterministic record does not open');
}
const otherWrap = sealFixed(ids.buyer.boxPublic, otherTk, 'other');
async function recordVerdict(name: string, raw: unknown, reader: 'buyer' | 'seller') {
  try {
    const rec = await verifyChatKeyRecord(structuredClone(raw), { chat: channel, participants });
    const key = await openChatKeyRecord(rec, reader, ids[reader] as never);
    return { name, reader, recordJson: JSON.stringify(raw), expect: { ok: true, tk: hex(key) } };
  } catch (e) {
    return { name, reader, recordJson: JSON.stringify(raw), expect: { ok: false, code: errCode(e) } };
  }
}
const resign = (body: Record<string, unknown>, signer: typeof ids.buyer) => ({ ...body, sig: hex(sodium.crypto_sign_detached(utf8('x2f/chat-key-record/v1\u0000' + canonicalJson(body)), signer.signSecret)) });
const recordCases = [
  await recordVerdict('web-made-buyer-reads', webRecord, 'buyer'),
  await recordVerdict('web-made-seller-reads', webRecord, 'seller'),
  await recordVerdict('fixed-buyer-reads', detRecord, 'buyer'),
  await recordVerdict('fixed-seller-reads', detRecord, 'seller'),
  await recordVerdict('sig-flipped', { ...detRecord, sig: flipHex(detRecord.sig, 9) }, 'buyer'),
  await recordVerdict('by-switched-unsigned', { ...detRecord, by: 'buyer' }, 'buyer'),
  await recordVerdict('signed-by-stranger', resign({ ...detBody }, ids.stranger), 'buyer'),
  await recordVerdict('signed-by-mod-as-seller', resign({ ...detBody }, ids.mod), 'buyer'),
  await recordVerdict('other-chat', resign({ ...detBody, chat: otherChannel }, ids.seller), 'buyer'),
  await recordVerdict('wrap-of-other-key', resign({ ...detBody, wrapBuyer: b64(otherWrap.sealed) }, ids.seller), 'buyer'),
  await recordVerdict('wrap-for-other-reader', resign({ ...detBody, wrapBuyer: detBody.wrapSeller }, ids.seller), 'buyer'),
  await recordVerdict('wrap-truncated', resign({ ...detBody, wrapBuyer: b64(wrapB.sealed.subarray(0, 79)) }, ids.seller), 'buyer'),
  await recordVerdict('wrap-tampered', resign({ ...detBody, wrapBuyer: flipB64(detBody.wrapBuyer, 50) }, ids.seller), 'buyer'),
  await recordVerdict('tkh-uppercase', resign({ ...detBody, tkh: tkh.toUpperCase() }, ids.seller), 'buyer'),
  await recordVerdict('v2', resign({ ...detBody, v: 2 }, ids.seller), 'buyer'),
  await recordVerdict('extra-key', { ...detRecord, extra: 1 }, 'buyer'),
  await recordVerdict('by-mod', resign({ ...detBody, by: 'mod' }, ids.mod), 'buyer'),
];

// A web crypto_box_seal (random ephemeral) Android must open, and one it must refuse.
const webSealed = await sealTo(ids.seller.boxPublic, utf8('sealed by the web'));
if (new TextDecoder().decode(await openSealed(ids.seller as never, webSealed)) !== 'sealed by the web') throw new Error('sealTo');

// ── identity proof ─────────────────────────────────────────────────────

const identityProofs = await Promise.all((['buyer', 'seller'] as const).map(async (role) => ({
  chat: CODE,
  role,
  signPublic: ids[role].signPublic,
  boxPublic: ids[role].boxPublic,
  bytes: hex(chatIdentityProofBytes(CODE, role, ids[role].signPublic, ids[role].boxPublic)),
  proof: await signChatIdentity(ids[role] as never, CODE, role),
})));

const out = {
  about: 'Golden vectors for the Android chat codec (envelope v2), from the real web code at Bamove6969/X2F origin/main. Fixed test keys only (SHA-256 of public labels): never real keys.',
  chat: { code: CODE, channel, otherCode: OTHER_CODE, otherChannel, tk: hex(tk), otherTk: hex(otherTk), tkh },
  identities: ed25519,
  participants,
  primitives: { blake2b, xchacha20poly1305: xchacha, hsalsa20: hsalsa, beforenm, secretbox },
  padding: { lengths: padLengths, unpad: unpadCases },
  chatText: textCases,
  seal: sealVectors,
  modEnvelope: { nonce: hex(modNonce), text: 'A moderator has joined.', envelopeJson: JSON.stringify(modEnv) },
  open: openVectors,
  keyRecord: {
    fixed: { esk: { buyer: wrapB.esk, seller: wrapS.esk }, by: 'seller', recordJson: JSON.stringify(detRecord), signedMessage: 'x2f/chat-key-record/v1\u0000' + canonicalJson(detBody) },
    cases: recordCases,
    keys: CHAT_KEY_RECORD_KEYS,
  },
  sealedBox: { recipient: 'seller', sealed: hex(webSealed), plaintext: hex(utf8('sealed by the web')) },
  identityProofs,
  notices: CHAT_NOTICES,
};
process.stdout.write(JSON.stringify(out, null, 1) + '\n');
