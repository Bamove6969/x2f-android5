// Golden vectors for the Android private moderator lanes (envelope v3, lane records) and the dispute
// statements a trader checks (grants, grant acceptances, dispute notices), produced by the REAL web code:
//  - packages/protocol/src/chatV2.ts   privateKeyHash, wrap/unwrapPrivateKey, make/verify/openPrivateLaneRecord,
//                                      encryptPrivate / signPrivateEnvelope / sealPrivate / openPrivate,
//                                      makeChatGrant / verifyChatGrant, verifyGrantAccepted, verifyDisputeNotice
//  - apps/web/src/chat/chatCrypto.ts   laneKeyOf, newLaneState, sealLaneMessage, openLaneMessage
//
// Every verdict below is the web's own (its functions are called here), so the Android test
// (app/src/test/.../ChatLanesGoldenVectorsTest.kt) asserts parity both ways: web -> Android (verify / open
// of web-made data, random nonces and ephemeral keys included, and the web's error code for each tampered
// one) and Android -> web (exact bytes for fixed nonces and fixed ephemeral keys).
//
// FIXED TEST KEYS ONLY: every key is SHA-256 of a public label (`seed`), the same labels as
// android-chat-v2-vectors.mts (so the identities, channel and TK are that file's). None is, or may become, real.
//
// Run (from a Bamove6969/X2F checkout at origin/main with node_modules installed):
//   cp tools/chat-vectors/android-chat-lanes-vectors.mts <X2F>/tools/
//   cd <X2F> && npx tsx tools/android-chat-lanes-vectors.mts > chat-lanes-vectors.json
// then copy the output to app/src/test/resources/chat-lanes-vectors.json. The output is deterministic but for
// the `web*` items (random nonces and ephemeral keys, as the web makes them). (Where node_modules lacks
// esbuild's platform binary or @babel/runtime, point ESBUILD_BINARY_PATH at an esbuild binary of the same
// version and NODE_PATH at a node_modules holding @babel/runtime.)
import { createHash } from 'node:crypto';
import sodium from 'libsodium-wrappers';
import {
  CHAT_ENVELOPE_V3_KEYS,
  CHAT_GRANT_KEYS,
  DISPUTE_NOTICE_KEYS,
  GRANT_ACCEPTED_KEYS,
  PRIVATE_LANE_KEYS,
  ReplayGuard,
  canonicalJson,
  chatKeyHash,
  makeChatGrant,
  makeDisputeNotice,
  makeGrantAccepted,
  makePrivateLaneRecord,
  privateKeyHash,
  sealChat,
  sealPrivate,
  signPrivateEnvelope,
  unwrapPrivateKey,
  verifyChatGrant,
  verifyDisputeNotice,
  verifyGrantAccepted,
  verifyPrivateLaneRecord,
  type ChatGrant,
} from '@x2f/protocol';
import { chatChannel, laneKeyOf, newLaneState, openLaneMessage, sealLaneMessage } from '../apps/web/src/chat/chatCrypto.js';
import type { LaneState } from '../apps/web/src/chat/store.js';

await sodium.ready;

const hex = (b: Uint8Array): string => Buffer.from(b).toString('hex');
const unhex = (h: string): Uint8Array => new Uint8Array(Buffer.from(h, 'hex'));
const utf8 = (s: string): Uint8Array => new TextEncoder().encode(s);
const b64 = (b: Uint8Array): string => Buffer.from(b).toString('base64');
const unb64 = (s: string): Uint8Array => new Uint8Array(Buffer.from(s, 'base64'));
// The v2 vectors' labels, so the identities, channel and TK are the same.
const seed = (label: string): Uint8Array => new Uint8Array(createHash('sha256').update(`x2f-android-chat-v2-vectors/v1/${label}`).digest());
const lseed = (label: string): Uint8Array => new Uint8Array(createHash('sha256').update(`x2f-android-chat-lanes-vectors/v1/${label}`).digest());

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
type Lane = 'buyer' | 'seller';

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
/** crypto_box_seal with a FIXED ephemeral secret (what crypto_box_seal does inside), as the v2 vectors do. */
function sealFixed(recipientBoxPublic: string, m: Uint8Array, label: string) {
  const esk = lseed(`eph-${label}`);
  const epk = sodium.crypto_scalarmult_base(esk);
  const pk = unhex(recipientBoxPublic);
  const nonce = sodium.crypto_generichash(24, new Uint8Array([...epk, ...pk]), null);
  const box = sodium.crypto_box_easy(m, nonce, pk, esk);
  return { esk: hex(esk), sealed: new Uint8Array([...epk, ...box]) };
}
const signWith = (domain: string, body: Record<string, unknown>, signer: typeof ids.buyer) =>
  ({ ...body, sig: hex(sodium.crypto_sign_detached(utf8(domain + canonicalJson(body)), signer.signSecret)) });

const CODE = 'ABCD-EFGH-JKMN-PQRS';
const OTHER_CODE = 'WXYZ-2345-6789-ABCD';
const channel = await chatChannel(CODE);
const otherChannel = await chatChannel(OTHER_CODE);
const tk = seed('tk');
const pks = { buyer: lseed('pk-buyer'), seller: lseed('pk-seller') };
const pkhs = { buyer: await privateKeyHash(pks.buyer), seller: await privateKeyHash(pks.seller) };

const LANE_DOMAIN = 'x2f/chat-private-lane/v1\0';
const PRIVATE_ENVELOPE_DOMAIN = 'x2f/chat-envelope-private/v1\0';
const GRANT_DOMAIN = 'x2f/chat-grant/v1\0';
const NOTICE_DOMAIN = 'x2f/chat-dispute-notice/v1\0';
const ACCEPTED_DOMAIN = 'x2f/chat-grant-accepted/v1\0';

// ── pkh ─────────────────────────────────────────────────────────────────

const pkhVectors = [new Uint8Array(32), pks.buyer, pks.seller, tk].map((pk) => ({ pk: hex(pk), pkh: '' }));
for (const p of pkhVectors) p.pkh = await privateKeyHash(unhex(p.pk));
// Domain separation: the same 32 bytes as TK and as PK never share a fingerprint.
if ((await chatKeyHash(tk)) === pkhVectors[3]!.pkh) throw new Error('pkh domain');

// ── lane records ────────────────────────────────────────────────────────

/** A lane record with a FIXED ephemeral key for its wrap, signed by `signer` (the moderator unless a case says otherwise). */
function fixedRecord(to: Lane, opts: { pk?: Uint8Array; chat?: string; wrapTo?: Lane; label?: string } = {}) {
  const pk = opts.pk ?? pks[to];
  const w = sealFixed(participants[opts.wrapTo ?? to].boxPublic, pk, opts.label ?? `lane-${to}`);
  const body = { v: 1, chat: opts.chat ?? channel, to, pkh: pkhs[to], wrap: b64(w.sealed) };
  return { esk: w.esk, body, record: signWith(LANE_DOMAIN, body, ids.mod) };
}
const fixedBuyer = fixedRecord('buyer');
const fixedSeller = fixedRecord('seller');
for (const [to, f] of [['buyer', fixedBuyer], ['seller', fixedSeller]] as const) {
  await verifyPrivateLaneRecord(f.record, { chat: channel, participants });
  const got = await laneKeyOf(f.record, { channel, role: to, me: ids[to] as never, participants });
  if (hex(got.pk) !== hex(pks[to]) || got.pkh !== pkhs[to]) throw new Error('fixed lane record does not open');
}
const webRecords = {
  buyer: await makePrivateLaneRecord({ chat: channel, to: 'buyer', pk: pks.buyer, mod: ids.mod as never, participants }),
  seller: await makePrivateLaneRecord({ chat: channel, to: 'seller', pk: pks.seller, mod: ids.mod as never, participants }),
};
async function laneVerdict(name: string, raw: unknown, reader: Lane) {
  try {
    const got = await laneKeyOf(structuredClone(raw), { channel, role: reader, me: ids[reader] as never, participants });
    return { name, reader, recordJson: JSON.stringify(raw), expect: { ok: true, pk: hex(got.pk), pkh: got.pkh } };
  } catch (e) {
    return { name, reader, recordJson: JSON.stringify(raw), expect: { ok: false, code: errCode(e) } };
  }
}
const fb = fixedBuyer.body;
const otherPkWrap = sealFixed(participants.buyer.boxPublic, pks.seller, 'other-pk');
const tkWrap = sealFixed(participants.buyer.boxPublic, tk, 'tk-wrap');
const laneCases = [
  await laneVerdict('web-made-buyer', webRecords.buyer, 'buyer'),
  await laneVerdict('web-made-seller', webRecords.seller, 'seller'),
  await laneVerdict('fixed-buyer', fixedBuyer.record, 'buyer'),
  await laneVerdict('fixed-seller', fixedSeller.record, 'seller'),
  await laneVerdict('other-traders-record', fixedSeller.record, 'buyer'),
  await laneVerdict('to-switched-unsigned', { ...fixedBuyer.record, to: 'seller' }, 'seller'),
  await laneVerdict('sig-flipped', { ...fixedBuyer.record, sig: flipHex(fixedBuyer.record.sig, 3) }, 'buyer'),
  await laneVerdict('signed-by-buyer', signWith(LANE_DOMAIN, fb, ids.buyer), 'buyer'),
  await laneVerdict('signed-by-seller', signWith(LANE_DOMAIN, fb, ids.seller), 'buyer'),
  await laneVerdict('signed-by-stranger', signWith(LANE_DOMAIN, fb, ids.stranger), 'buyer'),
  await laneVerdict('key-record-domain', signWith('x2f/chat-key-record/v1\0', fb, ids.mod), 'buyer'),
  await laneVerdict('other-chat', signWith(LANE_DOMAIN, { ...fb, chat: otherChannel }, ids.mod), 'buyer'),
  await laneVerdict('wrap-of-other-key', signWith(LANE_DOMAIN, { ...fb, wrap: b64(otherPkWrap.sealed) }, ids.mod), 'buyer'),
  await laneVerdict('wrap-of-tk-with-tkh', signWith(LANE_DOMAIN, { ...fb, pkh: await chatKeyHash(tk), wrap: b64(tkWrap.sealed) }, ids.mod), 'buyer'),
  await laneVerdict('wrap-for-other-trader', signWith(LANE_DOMAIN, { ...fb, wrap: fixedSeller.body.wrap }, ids.mod), 'buyer'),
  await laneVerdict('wrap-truncated', signWith(LANE_DOMAIN, { ...fb, wrap: b64(unb64(fb.wrap).subarray(0, 79)) }, ids.mod), 'buyer'),
  await laneVerdict('wrap-tampered', signWith(LANE_DOMAIN, { ...fb, wrap: flipB64(fb.wrap, 50) }, ids.mod), 'buyer'),
  await laneVerdict('wrap-not-canonical-b64', signWith(LANE_DOMAIN, { ...fb, wrap: fb.wrap.replace(/=*$/, '') }, ids.mod), 'buyer'),
  await laneVerdict('pkh-uppercase', signWith(LANE_DOMAIN, { ...fb, pkh: fb.pkh.toUpperCase() }, ids.mod), 'buyer'),
  await laneVerdict('pkh-short', signWith(LANE_DOMAIN, { ...fb, pkh: fb.pkh.slice(2) }, ids.mod), 'buyer'),
  await laneVerdict('v2', signWith(LANE_DOMAIN, { ...fb, v: 2 }, ids.mod), 'buyer'),
  await laneVerdict('v-string', signWith(LANE_DOMAIN, { ...fb, v: '1' }, ids.mod), 'buyer'),
  await laneVerdict('to-mod', signWith(LANE_DOMAIN, { ...fb, to: 'mod' }, ids.mod), 'buyer'),
  await laneVerdict('extra-key', { ...fixedBuyer.record, extra: 1 }, 'buyer'),
  await laneVerdict('missing-pkh', (({ pkh: _p, ...r }) => r)(fixedBuyer.record), 'buyer'),
  await laneVerdict('sig-uppercase', { ...fixedBuyer.record, sig: fixedBuyer.record.sig.toUpperCase() }, 'buyer'),
  await laneVerdict('not-an-object', [fixedBuyer.record], 'buyer'),
  await laneVerdict('null', null, 'buyer'),
];

// ── envelope v3 ─────────────────────────────────────────────────────────

const laneWith = (nextSeq: number, seen: Partial<Record<'buyer' | 'seller' | 'mod', number>>): LaneState => {
  const g = new ReplayGuard(channel);
  for (const [r, s] of Object.entries(seen)) g.accept(r as 'buyer', s as number);
  return { nextSeq, guard: g.toJSON() };
};
const overhead = canonicalJson({ type: 'chat.msg', payload: { text: '' } }).length;

// A trader's own lane line (sealLaneMessage), fixed nonce: Android must seal these exact bytes.
const laneSealCases: Array<{ name: string; role: Lane; lane: LaneState; text: string }> = [
  { name: 'buyer-first', role: 'buyer', lane: newLaneState(channel), text: 'only for the moderator' },
  { name: 'seller-unicode', role: 'seller', lane: laneWith(3, { seller: 2, mod: 5 }), text: 'Grüße \u{1F512} "private" \\ é́' },
  { name: 'buyer-seen-own-ahead', role: 'buyer', lane: laneWith(1, { buyer: 6 }), text: 'seq from the lane guard' },
  { name: 'buyer-bucket-edge-256', role: 'buyer', lane: laneWith(2, {}), text: 'f'.repeat(256 - overhead) },
  { name: 'seller-max-2000', role: 'seller', lane: laneWith(0, {}), text: 'é'.repeat(1000) },
];
const laneSeal = [];
for (const c of laneSealCases) {
  const nonce = lseed(`lane-seal-nonce-${c.name}`).subarray(0, 24);
  const r = await withFixedRandom(nonce, () => sealLaneMessage({ role: c.role, me: ids[c.role] as never, channel, laneState: c.lane, text: c.text, pk: pks[c.role] }));
  const back = await openLaneMessage(r.envelope, { role: c.role, channel, participants, laneState: newLaneState(channel), pk: pks[c.role], modMayPost: true });
  if (back.message.text !== c.text) throw new Error(`lane seal ${c.name}: does not reopen`);
  laneSeal.push({ name: c.name, role: c.role, laneBefore: c.lane, text: c.text, nonce: hex(nonce), envelopeJson: JSON.stringify(r.envelope), laneAfter: r.laneState });
}
const laneSealRefusals = [];
for (const c of [
  { name: 'empty', text: '   ' },
  { name: 'hidden-char', text: 'a\u0000b' },
  { name: 'too-long', text: 'x'.repeat(2001) },
  { name: 'bad-lane-state', text: 'ok', lane: { nextSeq: -1, guard: newLaneState(channel).guard } as LaneState },
  { name: 'lane-state-other-channel', text: 'ok', lane: { nextSeq: 0, guard: new ReplayGuard(otherChannel).toJSON() } as LaneState },
  { name: 'seq-exhausted', text: 'ok', lane: laneWith(Number.MAX_SAFE_INTEGER, {}) },
]) {
  try {
    await sealLaneMessage({ role: 'buyer', me: ids.buyer as never, channel, laneState: c.lane ?? newLaneState(channel), text: c.text, pk: pks.buyer });
    throw new Error(`lane seal refusal ${c.name}: sealed`);
  } catch (e) {
    laneSealRefusals.push({ name: c.name, text: c.text, laneBefore: c.lane ?? newLaneState(channel), code: errCode(e) });
  }
}

// The moderator's lane messages (sealPrivate from 'mod'), fixed nonce: Android opens them.
async function modSeal(name: string, to: Lane, seq: number, type: string, payload: unknown, pk = pks[to], me = ids.mod) {
  const nonce = lseed(`mod-nonce-${name}`).subarray(0, 24);
  const env = await withFixedRandom(nonce, () => sealPrivate({ trade: channel, from: 'mod', to, seq, type, payload, pk, me: me as never }));
  return env as unknown as Record<string, unknown>;
}
const modText = await modSeal('mod-text', 'buyer', 0, 'chat.msg', { text: 'Only you can read this.' });
const modOn = await modSeal('mod-on', 'buyer', 1, 'chat.mode', { on: true });
const modOff = await modSeal('mod-off', 'buyer', 2, 'chat.mode', { on: false });
const modSellerText = await modSeal('mod-seller-text', 'seller', 0, 'chat.msg', { text: 'For the seller only.' });
const webModText = (await sealPrivate({ trade: channel, from: 'mod', to: 'buyer', seq: 7, type: 'chat.msg', payload: { text: 'random nonce from the moderation process' }, pk: pks.buyer, me: ids.mod as never })) as unknown as Record<string, unknown>;
const ownBuyer = JSON.parse(laneSeal[0]!.envelopeJson) as Record<string, unknown>;
/** Re-signs a v3 body as `signer` over the private envelope domain (for bodies signPrivateEnvelope refuses). */
const resign3 = (e: Record<string, unknown>, signer: typeof ids.buyer = ids.mod) => {
  const { sig: _s, ...body } = e;
  return signWith(PRIVATE_ENVELOPE_DOMAIN, { v: body.v, trade: body.trade, from: body.from, to: body.to, seq: body.seq, nonce: body.nonce, ct: body.ct } as Record<string, unknown>, signer);
};
const modTextWith = async (type: string, payload: unknown, seq = 9) => modSeal(`mod-${type}-${seq}`, 'buyer', seq, type, payload);
const traderMode = await withFixedRandom(lseed('trader-mode').subarray(0, 24), () => sealPrivate({ trade: channel, from: 'buyer', to: 'buyer', seq: 4, type: 'chat.mode', payload: { on: true }, pk: pks.buyer, me: ids.buyer as never }));
const v2Line = await withFixedRandom(lseed('v2-line').subarray(0, 24), () => sealChat({ trade: channel, from: 'mod', seq: 0, type: 'chat.msg', payload: { text: 'shared' }, tk, me: ids.mod as never }));
const big = { ...modText, pad: 'x'.repeat(17000) };

const openCases: Array<{ name: string; reader: Lane; envelope: unknown; lane?: LaneState; modMayPost?: boolean; pk?: Uint8Array }> = [
  { name: 'mod-text', reader: 'buyer', envelope: modText },
  { name: 'mod-mode-on', reader: 'buyer', envelope: modOn },
  { name: 'mod-mode-off', reader: 'buyer', envelope: modOff },
  { name: 'web-random-mod-text', reader: 'buyer', envelope: webModText },
  { name: 'own-line', reader: 'buyer', envelope: ownBuyer },
  { name: 'seller-reads-mod', reader: 'seller', envelope: modSellerText },
  { name: 'mod-outside-dispute', reader: 'buyer', envelope: modText, modMayPost: false },
  { name: 'mode-outside-dispute', reader: 'buyer', envelope: modOn, modMayPost: false },
  { name: 'own-line-outside-dispute', reader: 'buyer', envelope: ownBuyer, modMayPost: false },
  { name: 'replay-same-seq', reader: 'buyer', envelope: modOn, lane: laneWith(0, { mod: 1 }) },
  { name: 'replay-older-seq', reader: 'buyer', envelope: modText, lane: laneWith(0, { mod: 3 }) },
  { name: 'newer-than-seen', reader: 'buyer', envelope: modOff, lane: laneWith(5, { mod: 1, buyer: 9 }) },
  { name: 'other-lane-read-by-buyer', reader: 'buyer', envelope: modSellerText },
  { name: 'other-lane-with-its-key', reader: 'buyer', envelope: modSellerText, pk: pks.seller },
  { name: 'own-lane-wrong-key', reader: 'buyer', envelope: modText, pk: pks.seller },
  { name: 'own-lane-under-tk', reader: 'buyer', envelope: modText, pk: tk },
  { name: 'to-switched-resigned', reader: 'seller', envelope: resign3({ ...modText, to: 'seller' }), pk: pks.buyer },
  { name: 'seq-switched-resigned', reader: 'buyer', envelope: resign3({ ...modText, seq: 1 }) },
  { name: 'from-seller-in-buyer-lane', reader: 'buyer', envelope: resign3({ ...ownBuyer, from: 'seller' }, ids.seller) },
  { name: 'from-buyer-signed-by-mod', reader: 'buyer', envelope: resign3({ ...ownBuyer }, ids.mod) },
  { name: 'mod-signed-by-stranger', reader: 'buyer', envelope: resign3({ ...modText }, ids.stranger) },
  { name: 'sig-flipped', reader: 'buyer', envelope: { ...modText, sig: flipHex(modText.sig as string, 7) } },
  { name: 'ct-flipped-resigned', reader: 'buyer', envelope: resign3({ ...modText, ct: flipB64(modText.ct as string, 33) }) },
  { name: 'nonce-flipped-resigned', reader: 'buyer', envelope: resign3({ ...modText, nonce: flipB64(modText.nonce as string, 2) }) },
  { name: 'other-trade', reader: 'buyer', envelope: resign3({ ...modText, trade: otherChannel }) },
  { name: 'v2-as-v3', reader: 'buyer', envelope: v2Line },
  { name: 'v3-with-v2', reader: 'buyer', envelope: resign3({ ...modText, v: 2 }) },
  { name: 'extra-key', reader: 'buyer', envelope: { ...modText, extra: true } },
  { name: 'missing-to', reader: 'buyer', envelope: (({ to: _t, ...r }) => r)(modText) },
  { name: 'to-mod', reader: 'buyer', envelope: resign3({ ...modText, to: 'mod' }) },
  { name: 'seq-negative', reader: 'buyer', envelope: resign3({ ...modText, seq: -1 }) },
  { name: 'seq-fraction', reader: 'buyer', envelope: resign3({ ...modText, seq: 1.5 }) },
  { name: 'oversized', reader: 'buyer', envelope: big },
  { name: 'trader-mode-refused', reader: 'buyer', envelope: traderMode },
  { name: 'mode-extra-key', reader: 'buyer', envelope: await modTextWith('chat.mode', { on: true, by: 'mod' }) },
  { name: 'mode-not-boolean', reader: 'buyer', envelope: await modTextWith('chat.mode', { on: 'yes' }, 10) },
  { name: 'mode-empty', reader: 'buyer', envelope: await modTextWith('chat.mode', {}, 11) },
  { name: 'text-with-notice', reader: 'buyer', envelope: await modTextWith('chat.msg', { text: 'Automated proof check: the trade code was covered in this proof.', notice: 'proof-code-hidden' }, 12) },
  { name: 'text-empty', reader: 'buyer', envelope: await modTextWith('chat.msg', { text: ' ' }, 13) },
  { name: 'text-hidden-char', reader: 'buyer', envelope: await modTextWith('chat.msg', { text: 'a‮b' }, 14) },
  { name: 'text-not-string', reader: 'buyer', envelope: await modTextWith('chat.msg', { text: 5 }, 15) },
  { name: 'proof-type', reader: 'buyer', envelope: await modTextWith('proof.attached', { kind: 'evidence' }, 16) },
  { name: 'pay-package', reader: 'buyer', envelope: await modTextWith('chat.msg', { text: 'x', pay: {} }, 17) },
  { name: 'bad-lane-state', reader: 'buyer', envelope: modText, lane: { nextSeq: 0, guard: new ReplayGuard(otherChannel).toJSON() } },
];
const laneOpen = [];
for (const c of openCases) {
  const lane = c.lane ?? newLaneState(channel);
  const modMayPost = c.modMayPost ?? true;
  const pk = c.pk ?? pks[c.reader];
  let expect: Record<string, unknown>;
  try {
    const r = await openLaneMessage(structuredClone(c.envelope), { role: c.reader, channel, participants, laneState: lane, pk, modMayPost });
    expect = { ok: true, from: r.message.from, seq: r.message.seq, to: r.message.to, text: r.message.text, mode: r.message.mode ?? null, laneAfter: r.laneState };
  } catch (e) {
    expect = { ok: false, code: errCode(e) };
  }
  laneOpen.push({ name: c.name, reader: c.reader, pk: hex(pk), laneBefore: lane, modMayPost, envelopeJson: JSON.stringify(c.envelope), expect });
}
// The moderator's mod-text was sealed with this nonce and these fields: Android's sealPrivate gives the same bytes.
const modSealExact = [
  { name: 'mod-text', to: 'buyer', seq: 0, type: 'chat.msg', payload: { text: 'Only you can read this.' }, envelope: modText },
  { name: 'mod-on', to: 'buyer', seq: 1, type: 'chat.mode', payload: { on: true }, envelope: modOn },
  { name: 'mod-seller-text', to: 'seller', seq: 0, type: 'chat.msg', payload: { text: 'For the seller only.' }, envelope: modSellerText },
].map((c) => ({ ...c, nonce: hex(lseed(`mod-nonce-${c.name}`).subarray(0, 24)), envelope: undefined, envelopeJson: JSON.stringify(c.envelope) }));

// ── grants, acceptances, dispute notices ────────────────────────────────

const DISPUTE_AT = '2026-12-01T12:00:00.000Z';
const grantW = sealFixed(participants.mod.boxPublic, tk, 'grant-seller');
const grantBody = { v: 1, chat: channel, by: 'seller', tkh: await chatKeyHash(tk), wrap: b64(grantW.sealed), disputeAt: DISPUTE_AT };
const fixedGrant = signWith(GRANT_DOMAIN, grantBody, ids.seller) as unknown as ChatGrant;
await verifyChatGrant(fixedGrant, { chat: channel, participants });
const webGrant = await makeChatGrant({ chat: channel, by: 'buyer', tk, disputeAt: DISPUTE_AT, me: ids.buyer as never, participants });
async function verdict(name: string, raw: unknown, fn: (r: unknown) => Promise<unknown>) {
  try {
    const got = await fn(structuredClone(raw));
    return { name, json: JSON.stringify(raw), expect: { ok: true, body: got } };
  } catch (e) {
    return { name, json: JSON.stringify(raw), expect: { ok: false, code: errCode(e) } };
  }
}
const vGrant = (r: unknown) => verifyChatGrant(r, { chat: channel, participants });
const grantCases = [
  await verdict('fixed-seller', fixedGrant, vGrant),
  await verdict('web-made-buyer', webGrant, vGrant),
  await verdict('by-switched-unsigned', { ...fixedGrant, by: 'buyer' }, vGrant),
  await verdict('signed-by-mod', signWith(GRANT_DOMAIN, grantBody, ids.mod), vGrant),
  await verdict('signed-by-buyer-as-seller', signWith(GRANT_DOMAIN, grantBody, ids.buyer), vGrant),
  await verdict('by-mod', signWith(GRANT_DOMAIN, { ...grantBody, by: 'mod' }, ids.mod), vGrant),
  await verdict('other-chat', signWith(GRANT_DOMAIN, { ...grantBody, chat: otherChannel }, ids.seller), vGrant),
  await verdict('tkh-short', signWith(GRANT_DOMAIN, { ...grantBody, tkh: grantBody.tkh.slice(1) }, ids.seller), vGrant),
  await verdict('wrap-truncated', signWith(GRANT_DOMAIN, { ...grantBody, wrap: b64(grantW.sealed.subarray(1)) }, ids.seller), vGrant),
  await verdict('disputeAt-no-ms', signWith(GRANT_DOMAIN, { ...grantBody, disputeAt: '2026-12-01T12:00:00Z' }, ids.seller), vGrant),
  await verdict('disputeAt-offset', signWith(GRANT_DOMAIN, { ...grantBody, disputeAt: '2026-12-01T12:00:00+00:00' }, ids.seller), vGrant),
  await verdict('disputeAt-number', signWith(GRANT_DOMAIN, { ...grantBody, disputeAt: 1 }, ids.seller), vGrant),
  await verdict('extra-key', { ...fixedGrant, extra: 1 }, vGrant),
  await verdict('sig-flipped', { ...fixedGrant, sig: flipHex(fixedGrant.sig, 1) }, vGrant),
  await verdict('notice-domain', signWith(NOTICE_DOMAIN, grantBody, ids.seller), vGrant),
];

const vAccepted = (r: unknown) => verifyGrantAccepted(r, { chat: channel, participants });
const accepted = await makeGrantAccepted({ grant: fixedGrant, mod: ids.mod as never });
const accBody = (({ sig: _s, ...b }) => b)(accepted) as Record<string, unknown>;
const acceptedCases = [
  await verdict('ok', accepted, vAccepted),
  await verdict('signed-by-seller', signWith(ACCEPTED_DOMAIN, accBody, ids.seller), vAccepted),
  await verdict('other-chat', signWith(ACCEPTED_DOMAIN, { ...accBody, chat: otherChannel }, ids.mod), vAccepted),
  await verdict('grantBy-mod', signWith(ACCEPTED_DOMAIN, { ...accBody, grantBy: 'mod' }, ids.mod), vAccepted),
  await verdict('grantSig-uppercase', signWith(ACCEPTED_DOMAIN, { ...accBody, grantSig: String(accBody.grantSig).toUpperCase() }, ids.mod), vAccepted),
  await verdict('grantSig-short', signWith(ACCEPTED_DOMAIN, { ...accBody, grantSig: String(accBody.grantSig).slice(2) }, ids.mod), vAccepted),
  await verdict('tkh-switched-unsigned', { ...accepted, tkh: '00'.repeat(32) }, vAccepted),
  await verdict('missing-sig', accBody, vAccepted),
  await verdict('null', null, vAccepted),
];

const vNotice = (r: unknown) => verifyDisputeNotice(r, { chat: channel, participants });
const noticeBody = { v: 1, chat: channel, disputeSeq: 1, openedAt: DISPUTE_AT, openedBy: 'system' };
const notice = await makeDisputeNotice({ chat: channel, disputeSeq: 1, openedAt: DISPUTE_AT, openedBy: 'system', mod: ids.mod as never });
const noticeCases = [
  await verdict('system', notice, vNotice),
  await verdict('buyer', signWith(NOTICE_DOMAIN, { ...noticeBody, openedBy: 'buyer' }, ids.mod), vNotice),
  await verdict('seller-seq-7', signWith(NOTICE_DOMAIN, { ...noticeBody, openedBy: 'seller', disputeSeq: 7 }, ids.mod), vNotice),
  await verdict('openedBy-mod', signWith(NOTICE_DOMAIN, { ...noticeBody, openedBy: 'mod' }, ids.mod), vNotice),
  await verdict('seq-0', signWith(NOTICE_DOMAIN, { ...noticeBody, disputeSeq: 0 }, ids.mod), vNotice),
  await verdict('seq-fraction', signWith(NOTICE_DOMAIN, { ...noticeBody, disputeSeq: 1.5 }, ids.mod), vNotice),
  await verdict('seq-string', signWith(NOTICE_DOMAIN, { ...noticeBody, disputeSeq: '1' }, ids.mod), vNotice),
  await verdict('seq-max-safe', signWith(NOTICE_DOMAIN, { ...noticeBody, disputeSeq: Number.MAX_SAFE_INTEGER }, ids.mod), vNotice),
  await verdict('signed-by-buyer', signWith(NOTICE_DOMAIN, noticeBody, ids.buyer), vNotice),
  await verdict('signed-by-stranger', signWith(NOTICE_DOMAIN, noticeBody, ids.stranger), vNotice),
  await verdict('other-chat', signWith(NOTICE_DOMAIN, { ...noticeBody, chat: otherChannel }, ids.mod), vNotice),
  await verdict('openedBy-switched-unsigned', { ...notice, openedBy: 'buyer' }, vNotice),
  await verdict('extra-key', { ...notice, x: null }, vNotice),
];
// Which `openedAt` texts the web takes as an ISO time (isIso: the pattern and Date.parse), each in a notice signed by the moderator.
const isoTexts = [
  '2026-12-01T12:00:00.000Z', '2026-12-01T12:00:00Z', '2026-02-29T00:00:00Z', '2024-02-29T23:59:59.999Z', '2026-02-30T00:00:00Z',
  '2026-02-31T00:00:00Z', '2026-04-31T00:00:00Z', '2026-01-31T00:00:00Z', '2026-01-32T00:00:00Z', '2026-01-00T00:00:00Z',
  '2026-00-01T00:00:00Z', '2026-13-01T00:00:00Z', '2026-12-01T24:00:00Z', '2026-12-01T24:00:00.000Z', '2026-12-01T24:00:00.001Z',
  '2026-12-01T24:01:00Z', '2026-12-01T23:60:00Z', '2026-12-01T23:59:60Z', '0000-01-01T00:00:00Z', '9999-12-31T23:59:59.999Z',
  '2026-12-01T12:00:00.00Z', '2026-12-01t12:00:00Z', '2026-12-01T12:00:00.000z', ' 2026-12-01T12:00:00Z', '2026-12-01T12:00:00.0000Z',
  '+02026-12-01T12:00:00Z', '2026-1-01T12:00:00Z', '2026-12-01 12:00:00Z', '２026-12-01T12:00:00Z',
];
const isoCases = [];
for (const t of isoTexts) {
  const r = await verdict(`iso ${t}`, signWith(NOTICE_DOMAIN, { ...noticeBody, openedAt: t }, ids.mod), vNotice);
  isoCases.push({ text: t, iso: r.expect.ok === true, code: r.expect.ok ? null : (r.expect as { code: string }).code });
}

const out = {
  about: 'Golden vectors for the Android private moderator lanes (envelope v3, lane records) and the dispute statements a trader checks, from the real web code at Bamove6969/X2F origin/main. Fixed test keys only (SHA-256 of public labels): never real keys.',
  chat: { code: CODE, channel, otherChannel, tk: hex(tk), pk: { buyer: hex(pks.buyer), seller: hex(pks.seller) }, pkh: pkhs },
  participants,
  pkh: pkhVectors,
  laneRecord: {
    keys: PRIVATE_LANE_KEYS,
    fixed: [
      { to: 'buyer', esk: fixedBuyer.esk, recordJson: JSON.stringify(fixedBuyer.record), signedMessage: LANE_DOMAIN + canonicalJson(fixedBuyer.body) },
      { to: 'seller', esk: fixedSeller.esk, recordJson: JSON.stringify(fixedSeller.record), signedMessage: LANE_DOMAIN + canonicalJson(fixedSeller.body) },
    ],
    cases: laneCases,
  },
  v3: {
    keys: CHAT_ENVELOPE_V3_KEYS,
    laneSeal,
    laneSealRefusals,
    modSealExact,
    open: laneOpen,
  },
  grant: {
    keys: CHAT_GRANT_KEYS,
    fixed: { esk: grantW.esk, by: 'seller', disputeAt: DISPUTE_AT, json: JSON.stringify(fixedGrant) },
    cases: grantCases,
  },
  accepted: { keys: GRANT_ACCEPTED_KEYS, cases: acceptedCases },
  notice: { keys: DISPUTE_NOTICE_KEYS, cases: noticeCases, iso: isoCases },
};
process.stdout.write(JSON.stringify(out, null, 1) + '\n');
