// Golden vectors for the Android port of the moderation attestation check
// (app/src/main/java/com/x2f/demo/core/crypto/ModAttestation.kt), produced by the REAL web code:
//  - packages/trade/src/attestation.ts  verifyAttestation, verifyAttestationSignature, attestationBytes,
//                                       attestationKeys, identityProofBytes, identityProofValid,
//                                       instructionsSha256, instructionsMatch
//  - packages/trade/src/channels.ts     channelFor
//  - apps/moderation/src/attest.ts      attestTrade, attestChat, signAttestation (how attestations are built)
// Every verdict below is the web's own (verifyAttestation is called on each case), and the run stops when
// a verdict is not the one the case is written for (`expect`), so each case tests what its name says.
// The Android test (app/src/test/.../ModAttestationVectorsTest.kt) asserts the same verdict, error code
// and, for an accepted attestation, the same participants, terms and normalised trade.
//
// FIXED TEST KEYS ONLY: every key is SHA-256 of a public label (`seed`). None is, or may become, real.
//
// Run from a Bamove6969/X2F checkout (origin/main, node_modules installed; Node 22.18+). The loader maps
// the workspace's `.js` imports to their `.ts` sources and Node strips the types, so no esbuild is needed:
//   cp tools/attestation-vectors/android-attestation-vectors.mts <X2F>/tools/
//   cd <X2F> && X2F_WT=$PWD node --experimental-transform-types --no-warnings \
//     --import <this repo>/tools/attestation-vectors/register.mjs \
//     tools/android-attestation-vectors.mts > attestation-vectors.json
// (monero-ts, pulled in by @x2f/escrow, needs @babel/runtime on NODE_PATH when it is not installed.)
// Then copy the output to app/src/test/resources/attestation-vectors.json.
import { createHash } from 'node:crypto';
import { execSync } from 'node:child_process';
import sodium from 'libsodium-wrappers';
import {
  ATTESTATION_CLOCK_SKEW_MS,
  AttestationError,
  MAX_PAY_WINDOW_MIN,
  attestationBytes,
  attestationKeys,
  channelFor,
  identityProofBytes,
  identityProofValid,
  instructionsMatch,
  instructionsSha256,
  verifyAttestation,
  verifyAttestationSignature,
  type Attestation,
  type AttestationKey,
  type AttestationSelf,
  type AttestedTerms,
  type ConfirmedDeal,
} from '@x2f/trade';
import { attestChat, attestTrade, signAttestation } from '../apps/moderation/src/attest.js';

await sodium.ready;

const hex = (b: Uint8Array): string => Buffer.from(b).toString('hex');
const seed = (label: string): Uint8Array => new Uint8Array(createHash('sha256').update(`x2f-android-attestation-vectors/v1/${label}`).digest());

function identityFrom(label: string) {
  const kp = sodium.crypto_sign_seed_keypair(seed(label));
  return {
    signPublic: hex(kp.publicKey),
    boxPublic: hex(sodium.crypto_sign_ed25519_pk_to_curve25519(kp.publicKey)),
    signSecret: kp.privateKey,
    boxSecret: sodium.crypto_sign_ed25519_sk_to_curve25519(kp.privateKey),
  };
}
type Id = ReturnType<typeof identityFrom>;
const modKey = identityFrom('moderation-signing-key');
const nextModKey = identityFrom('moderation-signing-key-next');
const otherModKey = identityFrom('some-other-signing-key');
const buyer = identityFrom('buyer');
const seller = identityFrom('seller');
const modParty = identityFrom('moderator-trade-identity');
const stranger = identityFrom('stranger');
const chatBuyer = identityFrom('chat-buyer');
const chatSeller = identityFrom('chat-seller');
const chatMod = identityFrom('chat-moderator-identity');
const pub = (i: Id) => ({ signPublic: i.signPublic, boxPublic: i.boxPublic });

const CODE = 'K7QM-2XRT-9VHD-4NPW';
const OTHER_CODE = 'ZZZZ-1111-2222-3333';
const CHAT = 'C4AT-7Q2M-XR9V-HD4N';
const ISSUED_AT = '2026-11-20T10:00:00.000Z';
const ISSUED = Date.parse(ISSUED_AT);
const SKEW = ATTESTATION_CLOCK_SKEW_MS;
const MIN = 60_000;
const DAY = 24 * 60 * MIN;
const NOW = ISSUED + MIN;
const MADE = ISSUED - 60 * MIN;
const BUYER_PAYOUT = '4' + 'B'.repeat(94);
const SELLER_REFUND = '8' + 'S'.repeat(94);
const CREDITOR = '8' + 'C'.repeat(94);
const CREDITOR2 = '8' + 'D'.repeat(94);
const INSTRUCTIONS = 'Pay by SEPA to the test IBAN XX00 TEST 0000 0000 0000 00. Reference: the trade code. ünïcødé ✓';
const INSTRUCTIONS_SHA = await instructionsSha256(INSTRUCTIONS);
const TAKE = 2_000_000_000_000n; // 2 XMR
const MIN_RECOVERY = 10_000_000_000n; // LIEN_RECOVERY_MIN_ATOMIC
const KEEPS = 10_000_000_001n; // LIEN_BUYER_KEEPS_ATOMIC (MAX_NETWORK_FEE + 1)
const SELLER_AD_CAP = TAKE - KEEPS; // lienRecoveryCap(buyerProceeds) on a seller's ad: proceeds = take
const BUYER_AD_PROCEEDS = TAKE - TAKE / 100n; // a buyer's ad: proceeds = take - 1%
const BUYER_AD_CAP = BUYER_AD_PROCEEDS - KEEPS;

const DEAL_TERMS: AttestedTerms['deal'] = {
  poster: 'seller', takeAmountAtomic: TAKE.toString(), currency: 'EUR', centsPerXmr: '15000', maxFiatCents: '60000', methodId: 'sepa', instructionsSha256: INSTRUCTIONS_SHA,
};
const TERMS: AttestedTerms = { deal: DEAL_TERMS, payWindowMin: 60, buyerPayout: BUYER_PAYOUT, sellerRefund: SELLER_REFUND };
/** The confirmed deal as JSON (the app's bigints as decimal strings). */
type DealJson = Record<string, string>;
const DEAL: DealJson = { poster: 'seller', takeAmountAtomic: TAKE.toString(), currency: 'EUR', centsPerXmr: '15000', maxFiatCents: '60000' };
const participants = { buyer: pub(buyer), seller: pub(seller), mod: pub(modParty) };

type SelfJson = Omit<AttestationSelf, 'deal'> & { deal?: DealJson };
function selfFromJson(m: SelfJson): AttestationSelf {
  const { deal, ...rest } = m;
  if (deal === undefined) return rest;
  const d: Record<string, unknown> = { ...deal };
  for (const k of ['takeAmountAtomic', 'centsPerXmr', 'maxFiatCents', 'lienRecoveryAtomic', 'sellerLienRecoveryAtomic', 'buyerFeeOwedAtomic', 'sellerFeeOwedAtomic']) {
    if (typeof d[k] === 'string') d[k] = BigInt(d[k] as string);
  }
  return { ...rest, deal: d as unknown as ConfirmedDeal };
}
const buyerMe: SelfJson = {
  trade: CODE, role: 'buyer', signPublic: buyer.signPublic, boxPublic: buyer.boxPublic, context: 'trade', deal: DEAL, ownAddress: BUYER_PAYOUT,
  payWindowMin: 60, methodId: 'sepa', now: NOW, identityCreatedAt: MADE,
};
const sellerMe: SelfJson = { ...buyerMe, role: 'seller', signPublic: seller.signPublic, boxPublic: seller.boxPublic, ownAddress: SELLER_REFUND };
const chatBuyerMe: SelfJson = { trade: CHAT, role: 'buyer', signPublic: chatBuyer.signPublic, boxPublic: chatBuyer.boxPublic, context: 'chat', now: NOW, identityCreatedAt: MADE };
const chatSellerMe: SelfJson = { ...chatBuyerMe, role: 'seller', signPublic: chatSeller.signPublic, boxPublic: chatSeller.boxPublic };

// ── How the moderation service builds them: attestTrade / attestChat (with real identity proofs). ──
const proofOf = (code: string, role: 'buyer' | 'seller', i: Id) => hex(sodium.crypto_sign_detached(identityProofBytes(code, role, i.signPublic, i.boxPublic), i.signSecret));
const base = await attestTrade(
  { trade: CODE, participants: { buyer: { ...pub(buyer), proof: proofOf(CODE, 'buyer', buyer) }, seller: { ...pub(seller), proof: proofOf(CODE, 'seller', seller) } }, terms: TERMS } as never,
  modKey.signSecret,
  new Date(ISSUED_AT),
  async () => ({ ...pub(modParty), signSecret: modParty.signSecret, boxSecret: modParty.boxSecret }) as never,
);
const { chatIdentityProofBytes } = await import('@x2f/trade');
const chatProof = (role: 'buyer' | 'seller', i: Id) => hex(sodium.crypto_sign_detached(chatIdentityProofBytes(CHAT, role, i.signPublic, i.boxPublic), i.signSecret));
const chatBase = await attestChat(
  { chat: CHAT, participants: { buyer: { ...pub(chatBuyer), proof: chatProof('buyer', chatBuyer) }, seller: { ...pub(chatSeller), proof: chatProof('seller', chatSeller) } } } as never,
  modKey.signSecret,
  new Date(ISSUED_AT),
  async () => ({ ...pub(chatMod), signSecret: chatMod.signSecret, boxSecret: chatMod.boxSecret }) as never,
);

const clone = <T>(x: T): T => JSON.parse(JSON.stringify(x)) as T;
const signWith = (a: unknown, k: Id = modKey) => hex(sodium.crypto_sign_detached(attestationBytes(a as Attestation), k.signSecret));
/** A copy changed by `fn`, re-signed by the real moderation key (validly signed, so only the check under test refuses it). */
function edited(a: Attestation, fn: (x: any) => void, k: Id = modKey): { attestation: unknown; sig: string } {
  const x = clone(a) as any;
  fn(x);
  return { attestation: x, sig: signWith(x, k) };
}
/** A trade attestation for these terms, as the moderation service signs it. */
async function withTerms(terms: AttestedTerms, issuedAt = ISSUED_AT, k: Id = modKey, trade = CODE) {
  return signAttestation(trade, participants, terms, k.signSecret, new Date(issuedAt));
}

type KeyJson = { signPublic: string; notBefore: string | null; notAfter: string | null };
type Verdict = { ok: true; trade: string; context: string; participants: unknown; terms: unknown; issuedAt: string; issuedAtMs: number } | { ok: false; reason: string };
interface Case {
  name: string;
  description: string;
  attestation?: unknown;
  /** Instead of `attestation`: the exact JSON text the API serves (number spellings, key order, white space). */
  attestationText?: string;
  sig: unknown;
  keys: KeyJson[];
  me: SelfJson;
  verdict: Verdict;
}
const cases: Case[] = [];
const defaultKeys = (): KeyJson[] => attestationKeys(modKey.signPublic).map((k) => ({ ...k }));

async function webVerdict(a: unknown, sig: unknown, keys: KeyJson[], me: SelfJson): Promise<Verdict> {
  try {
    await verifyAttestation(a as Attestation, sig as string, keys as AttestationKey[], selfFromJson(me));
  } catch (e) {
    if (e instanceof AttestationError) return { ok: false, reason: e.code };
    throw e;
  }
  const at = a as Attestation;
  const parts = Object.fromEntries((['buyer', 'seller', 'mod'] as const).map((r) => [r, { signPublic: at.participants[r].signPublic, boxPublic: at.participants[r].boxPublic }]));
  const { normalizeTradeCode } = await import('@x2f/core');
  return { ok: true, trade: normalizeTradeCode(at.trade)!, context: me.context ?? 'trade', participants: parts, terms: at.terms ?? null, issuedAt: at.issuedAt, issuedAtMs: Date.parse(at.issuedAt) };
}

/** Adds a case after checking the web's verdict is the intended one (`want`: 'ok' or an error code). */
async function add(name: string, description: string, want: string, c: { attestation?: unknown; attestationText?: string; sig: unknown; keys?: KeyJson[]; me: SelfJson }) {
  if (cases.some((x) => x.name === name)) throw new Error(`duplicate case ${name}`);
  const keys = c.keys ?? defaultKeys();
  const parsed = c.attestationText !== undefined ? JSON.parse(c.attestationText) : c.attestation;
  const verdict = await webVerdict(parsed, c.sig, keys, c.me);
  const got = verdict.ok ? 'ok' : verdict.reason;
  if (got !== want) throw new Error(`case ${name}: the web says ${got}, the case is written for ${want}`);
  const out: Case = { name, description, sig: c.sig, keys, me: c.me, verdict };
  if (c.attestationText !== undefined) out.attestationText = c.attestationText;
  else out.attestation = c.attestation;
  cases.push(out);
}

const A = base.attestation;
const OTHER_SIGNALS = await channelFor(OTHER_CODE, 'signals');
const CHAT_CHANNEL_OF_CODE = await channelFor(CODE, 'chat');
const S = base.sig;

// ───────────────────────────── accepted ─────────────────────────────
await add('valid-buyer', "The buyer's device: its slot, the trade, the channels, the deal it confirmed, its payout address, the time.", 'ok', { attestation: A, sig: S, me: buyerMe });
await add('valid-seller', "The seller's device checks the same attestation (its own refund address).", 'ok', { attestation: A, sig: S, me: sellerMe });
await add('valid-minimal-self', 'No time to pay, method or take time shown: those are only checked for shape.', 'ok', { attestation: A, sig: S, me: { ...buyerMe, payWindowMin: undefined, methodId: undefined } });
await add('valid-trade-code-spelling', "The device's trade code in another accepted spelling (lower case, no dashes, O for 0 and l for 1 are not used here).", 'ok', { attestation: A, sig: S, me: { ...buyerMe, trade: CODE.toLowerCase().replace(/-/g, '') } });
await add('valid-attested-trade-spelling', 'The attested trade code written in another spelling; the channels are worked out from the normalised code.', 'ok', {
  ...edited(A, (x) => { x.trade = ' k7qm 2xrt-9vhd-4npw'; }), me: buyerMe,
});
await add('valid-own-keys-upper-case', "The device's own keys in upper-case hex: compared lower-cased.", 'ok', { attestation: A, sig: S, me: { ...buyerMe, signPublic: buyer.signPublic.toUpperCase(), boxPublic: buyer.boxPublic.toUpperCase() } });
await add('valid-signature-upper-case', 'The signature in upper-case hex (libsodium from_hex accepts either case).', 'ok', { attestation: A, sig: S.toUpperCase(), me: buyerMe });
await add('valid-participant-extra-field', 'A participant slot with an extra field, signed: accepted (only the two keys are read), and the extra field is in the signed bytes.', 'ok', {
  ...edited(A, (x) => { x.participants.mod.note = 'extra'; }), me: buyerMe,
});
await add('valid-text-number-spellings', 'The served JSON writes v as 1.0 and payWindowMin as 6e1, in another key order with white space: canonical JSON of the parsed value is what was signed.', 'ok', {
  attestationText: JSON.stringify({ terms: A.terms, issuedAt: A.issuedAt, participants: A.participants, channels: A.channels, trade: A.trade, v: 1 }, null, 2)
    .replace('"v": 1', '"v": 1.0').replace('"payWindowMin": 60', '"payWindowMin": 6e1'),
  sig: S, me: buyerMe,
});
await add('valid-old-attestation', 'An old attestation stays valid however long the trade lasts (re-verified on every start): now = issuedAt + 400 days.', 'ok', { attestation: A, sig: S, me: { ...buyerMe, now: ISSUED + 400 * DAY } });
await add('valid-time-edges', "issuedAt exactly 10 min in the device's future, exactly 10 min before the identity was made and exactly 10 min before the take time.", 'ok', {
  attestation: A, sig: S, me: { ...buyerMe, now: ISSUED - SKEW, identityCreatedAt: ISSUED + SKEW, takenAt: new Date(ISSUED + SKEW).toISOString() },
});
await add('valid-taken-before', 'The take time shown is before issuedAt.', 'ok', { attestation: A, sig: S, me: { ...sellerMe, takenAt: new Date(ISSUED - 5 * MIN).toISOString() } });
await add('valid-identity-time-null-unbounded-key', 'A record from before the identity time was kept (null): accepted with an unbounded key.', 'ok', { attestation: A, sig: S, me: { ...buyerMe, identityCreatedAt: null } });
await add('valid-key-bounds-inclusive', 'A key whose notBefore and notAfter are both exactly issuedAt (the bounds are inclusive).', 'ok', {
  attestation: A, sig: S, keys: [{ signPublic: modKey.signPublic, notBefore: ISSUED_AT, notAfter: ISSUED_AT }], me: buyerMe,
});
{
  const rotated: KeyJson[] = [
    { signPublic: modKey.signPublic, notBefore: null, notAfter: '2026-12-01T00:00:00.000Z' },
    { signPublic: nextModKey.signPublic, notBefore: '2026-12-01T00:00:00.000Z', notAfter: null },
  ];
  const fresh = await withTerms(TERMS, '2026-12-05T00:00:00.000Z', nextModKey);
  const freshMe = { ...buyerMe, now: Date.parse('2026-12-05T00:01:00.000Z'), identityCreatedAt: Date.parse('2026-12-04T23:00:00.000Z') };
  await add('valid-rotation-old-key-in-window', 'After a rotation the old key verifies what it signed inside its window.', 'ok', { attestation: A, sig: S, keys: rotated, me: buyerMe });
  await add('valid-rotation-new-key-in-window', 'The new key verifies an attestation inside its own window.', 'ok', { ...fresh, keys: rotated, me: freshMe });
  await add('valid-key-list-skips-malformed-entry', 'A malformed key list entry is skipped; the good entry after it verifies.', 'ok', {
    attestation: A, sig: S, keys: [{ signPublic: 'xyz', notBefore: null, notAfter: null }, ...defaultKeys()], me: buyerMe,
  });
  await add('bad-signature-rotation-old-key-after-window', 'The old key signing an issuedAt after its notAfter.', 'bad-signature', { ...(await withTerms(TERMS, '2026-12-05T00:00:00.000Z', modKey)), keys: rotated, me: freshMe });
  await add('bad-signature-rotation-new-key-backdated', "The new key signing an issuedAt inside the old key's window.", 'bad-signature', { attestation: A, sig: signWith(A, nextModKey), keys: rotated, me: buyerMe });
  await add('bad-time-rotation-thief-backdates', "A thief of the old key backdates issuedAt into the old window, but the device made its identity after it (review M1).", 'bad-time', {
    attestation: A, sig: S, keys: rotated, me: { ...buyerMe, now: Date.parse('2026-12-16T12:00:00.000Z'), identityCreatedAt: Date.parse('2026-12-16T11:00:00.000Z'), takenAt: '2026-11-20T09:59:00.000Z' },
  });
  await add('bad-time-identity-null-bounded-key', 'No identity time (an old record) with a key that has bounds.', 'bad-time', { attestation: A, sig: S, keys: rotated, me: { ...buyerMe, identityCreatedAt: null } });
}
await add('bad-time-identity-null-notbefore-key', 'No identity time with a key that has only a notBefore.', 'bad-time', {
  attestation: A, sig: S, keys: [{ signPublic: modKey.signPublic, notBefore: '2026-10-01T00:00:00.000Z', notAfter: null }], me: { ...buyerMe, identityCreatedAt: null },
});

// Buyer's ad and the full set of optional terms.
{
  const buyerAd: AttestedTerms = { ...TERMS, deal: { ...DEAL_TERMS, poster: 'buyer' } };
  const dealB = { ...DEAL, poster: 'buyer' };
  const t = await withTerms(buyerAd);
  await add('valid-buyer-ad', "A buyer's ad (the buyer pays the 1% out of its proceeds).", 'ok', { ...t, me: { ...buyerMe, deal: dealB } });
  const atCap = await withTerms({ ...buyerAd, lienRecovery: { address: CREDITOR, amountAtomic: BUYER_AD_CAP.toString() } });
  await add('valid-buyer-ad-lien-at-cap', "A buyer's ad: a lien recovery of exactly lienRecoveryCap(take - 1%).", 'ok', { ...atCap, me: { ...buyerMe, deal: { ...dealB, lienRecoveryAtomic: BUYER_AD_CAP.toString() } } });
  const overCap = await withTerms({ ...buyerAd, lienRecovery: { address: CREDITOR, amountAtomic: (BUYER_AD_CAP + 1n).toString() } });
  await add('wrong-terms-buyer-ad-lien-over-cap', "A buyer's ad: one atomic unit over the cap (the 1% fee comes out of the proceeds), refused by the seller's device too.", 'wrong-terms', { ...overCap, me: { ...sellerMe, deal: dealB } });
}
const FULL: AttestedTerms = {
  ...TERMS,
  lienRecovery: { address: CREDITOR, amountAtomic: '50000000000' },
  sellerLienRecovery: { address: CREDITOR2, amountAtomic: '40000000000' },
  buyerFeeOwedAtomic: '20000000000',
  buyerFeeOwedRateBps: 5000,
  sellerFeeOwedAtomic: '30000000000',
  sellerFeeOwedRateBps: 7500,
};
const fullBuyerDeal = { ...DEAL, lienRecoveryAtomic: '50000000000', buyerFeeOwedAtomic: '20000000000' };
const fullSellerDeal = { ...DEAL, sellerLienRecoveryAtomic: '40000000000', sellerFeeOwedAtomic: '30000000000' };
const full = await withTerms(FULL);
await add('valid-full-terms-buyer', 'Both lien recoveries and both owed fees with their pinned rates; the buyer confirmed its own recovery and owed fee.', 'ok', { ...full, me: { ...buyerMe, deal: fullBuyerDeal } });
await add('valid-full-terms-seller', "The same terms on the seller's device: it confirmed its own extra and owed fee; the buyer's figures are not its to confirm.", 'ok', { ...full, me: { ...sellerMe, deal: fullSellerDeal } });
await add('wrong-terms-full-buyer-confirmed-none', 'The buyer confirmed no recovery and no owed fee: the attested ones are refused (fail closed).', 'wrong-terms', { ...full, me: buyerMe });
await add('wrong-terms-full-seller-confirmed-none', 'The seller confirmed no extra and no owed fee.', 'wrong-terms', { ...full, me: sellerMe });
{
  const atCap = await withTerms({ ...TERMS, lienRecovery: { address: CREDITOR, amountAtomic: SELLER_AD_CAP.toString() } });
  await add('valid-lien-at-cap', 'A lien recovery of exactly lienRecoveryCap(proceeds): the buyer keeps MAX_NETWORK_FEE + 1.', 'ok', { ...atCap, me: { ...buyerMe, deal: { ...DEAL, lienRecoveryAtomic: SELLER_AD_CAP.toString() } } });
  await add('valid-lien-seller-not-asked', "The seller's device does not confirm the buyer's recovery (it costs the seller nothing).", 'ok', { ...atCap, me: sellerMe });
  const over = await withTerms({ ...TERMS, lienRecovery: { address: CREDITOR, amountAtomic: (SELLER_AD_CAP + 1n).toString() } });
  await add('wrong-terms-lien-over-cap-buyer', 'One atomic unit over the cap, though the buyer confirmed that figure.', 'wrong-terms', { ...over, me: { ...buyerMe, deal: { ...DEAL, lienRecoveryAtomic: (SELLER_AD_CAP + 1n).toString() } } });
  await add('wrong-terms-lien-over-cap-seller', "One atomic unit over the cap, on the seller's device.", 'wrong-terms', { ...over, me: sellerMe });
  const under = await withTerms({ ...TERMS, lienRecovery: { address: CREDITOR, amountAtomic: (MIN_RECOVERY - 1n).toString() } });
  await add('wrong-terms-lien-under-minimum', 'A recovery under LIEN_RECOVERY_MIN_ATOMIC (0.01 XMR).', 'wrong-terms', { ...under, me: { ...buyerMe, deal: { ...DEAL, lienRecoveryAtomic: (MIN_RECOVERY - 1n).toString() } } });
  const atMin = await withTerms({ ...TERMS, lienRecovery: { address: CREDITOR, amountAtomic: MIN_RECOVERY.toString() } });
  await add('valid-lien-at-minimum', 'A recovery of exactly 0.01 XMR.', 'ok', { ...atMin, me: { ...buyerMe, deal: { ...DEAL, lienRecoveryAtomic: MIN_RECOVERY.toString() } } });
  await add('wrong-terms-lien-injected', 'A buyer who accepted no recovery refuses one.', 'wrong-terms', { ...atMin, me: buyerMe });
  await add('wrong-terms-lien-inflated', 'A buyer who accepted 0.01 XMR refuses 0.01 XMR + 1.', 'wrong-terms', {
    ...(await withTerms({ ...TERMS, lienRecovery: { address: CREDITOR, amountAtomic: (MIN_RECOVERY + 1n).toString() } })), me: { ...buyerMe, deal: { ...DEAL, lienRecoveryAtomic: MIN_RECOVERY.toString() } },
  });
  await add('wrong-terms-lien-to-buyer-payout', "A recovery to the buyer's own payout address.", 'wrong-terms', { ...(await withTerms({ ...TERMS, lienRecovery: { address: BUYER_PAYOUT, amountAtomic: MIN_RECOVERY.toString() } })), me: sellerMe });
  await add('wrong-terms-lien-to-seller-refund', "A recovery to the seller's refund address.", 'wrong-terms', { ...(await withTerms({ ...TERMS, lienRecovery: { address: SELLER_REFUND, amountAtomic: MIN_RECOVERY.toString() } })), me: sellerMe });
  const small = { ...TERMS, deal: { ...DEAL_TERMS, takeAmountAtomic: KEEPS.toString() } };
  await add('wrong-terms-lien-no-room', 'A trade whose proceeds are no more than what the buyer keeps: the cap is 0, so any recovery is refused.', 'wrong-terms', {
    ...(await withTerms({ ...small, lienRecovery: { address: CREDITOR, amountAtomic: MIN_RECOVERY.toString() } })), me: { ...sellerMe, deal: { ...DEAL, takeAmountAtomic: KEEPS.toString() } },
  });
}
{
  const sAt = await withTerms({ ...TERMS, sellerLienRecovery: { address: CREDITOR2, amountAtomic: TAKE.toString() } });
  await add('valid-seller-lien-at-cap', 'A seller lien recovery of exactly the amount at take (100%).', 'ok', { ...sAt, me: { ...sellerMe, deal: { ...DEAL, sellerLienRecoveryAtomic: TAKE.toString() } } });
  await add('valid-seller-lien-buyer-not-asked', "The buyer's device does not confirm the seller's extra.", 'ok', { ...sAt, me: buyerMe });
  await add('wrong-terms-seller-lien-over-cap', 'One atomic unit more than the amount at take.', 'wrong-terms', {
    ...(await withTerms({ ...TERMS, sellerLienRecovery: { address: CREDITOR2, amountAtomic: (TAKE + 1n).toString() } })), me: buyerMe,
  });
  await add('wrong-terms-seller-lien-under-minimum', 'A seller extra under 0.01 XMR.', 'wrong-terms', {
    ...(await withTerms({ ...TERMS, sellerLienRecovery: { address: CREDITOR2, amountAtomic: (MIN_RECOVERY - 1n).toString() } })), me: buyerMe,
  });
  await add('wrong-terms-seller-lien-to-trade-address', "A seller extra to the buyer's payout address.", 'wrong-terms', {
    ...(await withTerms({ ...TERMS, sellerLienRecovery: { address: BUYER_PAYOUT, amountAtomic: MIN_RECOVERY.toString() } })), me: buyerMe,
  });
  await add('wrong-terms-seller-lien-to-seller-refund', "A seller extra to the seller's refund address.", 'wrong-terms', {
    ...(await withTerms({ ...TERMS, sellerLienRecovery: { address: SELLER_REFUND, amountAtomic: MIN_RECOVERY.toString() } })), me: buyerMe,
  });
  await add('wrong-terms-seller-lien-same-address-as-buyer-lien', "The seller's extra to the buyer recovery's address (one output per address); the seller confirmed that extra, so only the address check refuses it.", 'wrong-terms', {
    ...(await withTerms({ ...TERMS, lienRecovery: { address: CREDITOR, amountAtomic: MIN_RECOVERY.toString() }, sellerLienRecovery: { address: CREDITOR, amountAtomic: MIN_RECOVERY.toString() } })),
    me: { ...sellerMe, deal: { ...DEAL, sellerLienRecoveryAtomic: MIN_RECOVERY.toString() } },
  });
  await add('wrong-terms-seller-lien-injected', 'A seller who confirmed no extra refuses one.', 'wrong-terms', { ...sAt, me: sellerMe });
}
{
  // Owed fees: the combined caps (checkFeeOwed) and the pinned rate's share (checkFeeOwedRates).
  const lien = 1_000_000_000_000n;
  const room = SELLER_AD_CAP - lien;
  const okT = { ...TERMS, lienRecovery: { address: CREDITOR, amountAtomic: lien.toString() }, buyerFeeOwedAtomic: room.toString(), buyerFeeOwedRateBps: 10000 };
  await add('valid-buyer-fee-owed-fills-cap-with-lien', 'Lien recovery plus the buyer owed fee exactly at lienRecoveryCap.', 'ok', {
    ...(await withTerms(okT)), me: { ...buyerMe, deal: { ...DEAL, lienRecoveryAtomic: lien.toString(), buyerFeeOwedAtomic: room.toString() } },
  });
  const overT = { ...okT, buyerFeeOwedAtomic: (room + 1n).toString() };
  await add('wrong-terms-buyer-fee-owed-over-cap-with-lien', 'Lien recovery plus the buyer owed fee one unit over lienRecoveryCap (checkFeeOwed).', 'wrong-terms', {
    ...(await withTerms(overT)), me: { ...buyerMe, deal: { ...DEAL, lienRecoveryAtomic: lien.toString(), buyerFeeOwedAtomic: (room + 1n).toString() } },
  });
  const share1 = TAKE / 10_000n;
  await add('valid-buyer-fee-owed-at-rate-share', 'The buyer owed fee at exactly its pinned rate (1 bp) of the proceeds.', 'ok', {
    ...(await withTerms({ ...TERMS, buyerFeeOwedAtomic: share1.toString(), buyerFeeOwedRateBps: 1 })), me: { ...buyerMe, deal: { ...DEAL, buyerFeeOwedAtomic: share1.toString() } },
  });
  await add('wrong-terms-buyer-fee-owed-over-rate-share', 'The buyer owed fee one unit over its pinned rate (1 bp) of the proceeds (checkFeeOwedRates); refused by the seller too.', 'wrong-terms', {
    ...(await withTerms({ ...TERMS, buyerFeeOwedAtomic: (share1 + 1n).toString(), buyerFeeOwedRateBps: 1 })), me: sellerMe,
  });
  await add('wrong-terms-seller-fee-owed-over-rate-share', 'The seller owed fee one unit over its pinned rate (1 bp) of the amount at take.', 'wrong-terms', {
    ...(await withTerms({ ...TERMS, sellerFeeOwedAtomic: (share1 + 1n).toString(), sellerFeeOwedRateBps: 1 })), me: { ...sellerMe, deal: { ...DEAL, sellerFeeOwedAtomic: (share1 + 1n).toString() } },
  });
  const sl = 1_000_000_000_000n;
  await add('valid-seller-fee-owed-fills-cap-with-lien', 'The seller extra plus the seller owed fee exactly at the amount at take.', 'ok', {
    ...(await withTerms({ ...TERMS, sellerLienRecovery: { address: CREDITOR2, amountAtomic: sl.toString() }, sellerFeeOwedAtomic: (TAKE - sl).toString(), sellerFeeOwedRateBps: 10000 })),
    me: { ...sellerMe, deal: { ...DEAL, sellerLienRecoveryAtomic: sl.toString(), sellerFeeOwedAtomic: (TAKE - sl).toString() } },
  });
  await add('wrong-terms-seller-fee-owed-over-cap-with-lien', 'The seller extra plus the seller owed fee one unit over the amount at take (checkFeeOwed).', 'wrong-terms', {
    ...(await withTerms({ ...TERMS, sellerLienRecovery: { address: CREDITOR2, amountAtomic: sl.toString() }, sellerFeeOwedAtomic: (TAKE - sl + 1n).toString(), sellerFeeOwedRateBps: 10000 })),
    me: buyerMe,
  });
  const fee = await withTerms({ ...TERMS, buyerFeeOwedAtomic: '20000000000', buyerFeeOwedRateBps: 5000 });
  await add('wrong-terms-buyer-fee-owed-injected', 'A buyer who confirmed no owed fee refuses one.', 'wrong-terms', { ...fee, me: buyerMe });
  await add('wrong-terms-buyer-fee-owed-other-figure', 'A buyer who confirmed another owed fee refuses this one.', 'wrong-terms', { ...fee, me: { ...buyerMe, deal: { ...DEAL, buyerFeeOwedAtomic: '20000000001' } } });
  await add('wrong-terms-buyer-fee-owed-confirmed-but-absent', 'A buyer who confirmed an owed fee refuses terms without one.', 'wrong-terms', { attestation: A, sig: S, me: { ...buyerMe, deal: { ...DEAL, buyerFeeOwedAtomic: '20000000000' } } });
  await add('valid-buyer-fee-owed-seller-not-asked', "The seller's device does not confirm the buyer's owed fee.", 'ok', { ...fee, me: sellerMe });
  const sfee = await withTerms({ ...TERMS, sellerFeeOwedAtomic: '20000000000', sellerFeeOwedRateBps: 5000 });
  await add('wrong-terms-seller-fee-owed-injected', 'A seller who confirmed no owed fee refuses one.', 'wrong-terms', { ...sfee, me: sellerMe });
  await add('valid-seller-fee-owed-buyer-not-asked', "The buyer's device does not confirm the seller's owed fee.", 'ok', { ...sfee, me: buyerMe });
  await add('valid-seller-fee-owed-confirmed', 'The seller confirmed exactly this owed fee.', 'ok', { ...sfee, me: { ...sellerMe, deal: { ...DEAL, sellerFeeOwedAtomic: '20000000000' } } });
}

// ───────────────────────────── chat ─────────────────────────────
await add('valid-chat-buyer', 'A chat attestation: exactly the chat channel and no terms.', 'ok', { attestation: chatBase.attestation, sig: chatBase.sig, me: chatBuyerMe });
await add('valid-chat-seller', 'The same chat attestation on the seller side.', 'ok', { attestation: chatBase.attestation, sig: chatBase.sig, me: chatSellerMe });
await add('wrong-channel-chat-expects-chat-channel', 'A trade attestation checked in the chat context.', 'wrong-channel', { attestation: A, sig: S, me: { ...buyerMe, context: 'chat', deal: undefined, ownAddress: undefined } });
await add('wrong-channel-trade-expects-trade-channels', 'A chat attestation checked in the trade context.', 'wrong-channel', { attestation: chatBase.attestation, sig: chatBase.sig, me: { ...chatBuyerMe, context: 'trade', deal: DEAL, ownAddress: BUYER_PAYOUT } });
await add('wrong-terms-chat-with-terms', 'A chat attestation that carries terms.', 'wrong-terms', { ...edited(chatBase.attestation, (x) => { x.terms = clone(TERMS); }), me: chatBuyerMe });
await add('wrong-channel-chat-plus-escrow', 'A chat attestation with an extra escrow channel.', 'wrong-channel', { ...edited(chatBase.attestation, (x) => { x.channels.escrow = A.channels.escrow; }), me: chatBuyerMe });
await add('bad-time-chat-from-future', 'A chat attestation from beyond the skew in the future.', 'bad-time', { attestation: chatBase.attestation, sig: chatBase.sig, me: { ...chatBuyerMe, now: ISSUED - SKEW - 1 } });
await add('not-me-chat-trade-identity', "The device's trade identity is not its chat identity.", 'not-me', { attestation: chatBase.attestation, sig: chatBase.sig, me: { ...chatBuyerMe, signPublic: buyer.signPublic, boxPublic: buyer.boxPublic } });

// ───────────────────────────── bad-signature ─────────────────────────────
{
  const flipped = clone(A) as any;
  flipped.terms.payWindowMin = 61;
  await add('bad-signature-message-changed', 'A field of the signed message changed (payWindowMin 60 -> 61), signature unchanged.', 'bad-signature', { attestation: flipped, sig: S, me: buyerMe });
  const b = Buffer.from(S, 'hex');
  b[0] ^= 0x01;
  await add('bad-signature-signature-byte-flipped', "The signature's first byte XOR 0x01.", 'bad-signature', { attestation: A, sig: b.toString('hex'), me: buyerMe });
  const b2 = Buffer.from(S, 'hex');
  b2[63] ^= 0x80;
  await add('bad-signature-signature-last-byte-flipped', "The signature's last byte XOR 0x80 (S out of range).", 'bad-signature', { attestation: A, sig: b2.toString('hex'), me: buyerMe });
}
await add('bad-signature-other-key', 'Verified under another pinned key.', 'bad-signature', { attestation: A, sig: S, keys: [{ signPublic: otherModKey.signPublic, notBefore: null, notAfter: null }], me: buyerMe });
await add('bad-signature-signed-by-other-key', 'Signed by another key, verified under the pinned one.', 'bad-signature', { attestation: A, sig: signWith(A, otherModKey), me: buyerMe });
await add('bad-signature-empty-key-list', 'No pinned key at all.', 'bad-signature', { attestation: A, sig: S, keys: [], me: buyerMe });
await add('bad-signature-malformed-key-only', 'The only key list entry is malformed (not hex).', 'bad-signature', { attestation: A, sig: S, keys: [{ signPublic: 'xyz', notBefore: null, notAfter: null }], me: buyerMe });
await add('bad-signature-key-upper-case', 'The pinned key in upper-case hex (the key list takes lower-case hex only).', 'bad-signature', { attestation: A, sig: S, keys: [{ signPublic: modKey.signPublic.toUpperCase(), notBefore: null, notAfter: null }], me: buyerMe });
await add('bad-signature-key-bound-unreadable', 'A key whose notBefore is not an ISO time.', 'bad-signature', { attestation: A, sig: S, keys: [{ signPublic: modKey.signPublic, notBefore: 'yesterday', notAfter: null }], me: buyerMe });
await add('bad-signature-key-bound-not-canonical', 'A key whose notAfter is an ISO time without milliseconds.', 'bad-signature', { attestation: A, sig: S, keys: [{ signPublic: modKey.signPublic, notBefore: null, notAfter: '2027-01-01T00:00:00Z' }], me: buyerMe });
await add('bad-signature-key-not-yet-valid', 'issuedAt before the key notBefore by 1 ms.', 'bad-signature', { attestation: A, sig: S, keys: [{ signPublic: modKey.signPublic, notBefore: '2026-11-20T10:00:00.001Z', notAfter: null }], me: buyerMe });
await add('bad-signature-key-expired', 'issuedAt after the key notAfter by 1 ms.', 'bad-signature', { attestation: A, sig: S, keys: [{ signPublic: modKey.signPublic, notBefore: null, notAfter: '2026-11-20T09:59:59.999Z' }], me: buyerMe });
await add('bad-signature-sig-not-a-string', 'The signature is a JSON number.', 'bad-signature', { attestation: A, sig: 12345, me: buyerMe });
await add('bad-signature-sig-null', 'The signature is null.', 'bad-signature', { attestation: A, sig: null, me: buyerMe });
await add('bad-signature-sig-short', 'A 63-byte signature.', 'bad-signature', { attestation: A, sig: S.slice(0, 126), me: buyerMe });
await add('bad-signature-sig-long', 'A 65-byte signature.', 'bad-signature', { attestation: A, sig: S + '00', me: buyerMe });
await add('bad-signature-sig-odd-length', 'A signature of odd hex length.', 'bad-signature', { attestation: A, sig: S + '0', me: buyerMe });
await add('bad-signature-sig-not-hex', 'A signature with a non-hex character.', 'bad-signature', { attestation: A, sig: 'g' + S.slice(1), me: buyerMe });
await add('bad-signature-sig-empty', 'An empty signature.', 'bad-signature', { attestation: A, sig: '', me: buyerMe });
await add('bad-signature-attestation-null', 'The attestation is null.', 'bad-signature', { attestation: null, sig: S, me: buyerMe });
await add('bad-signature-attestation-array', 'The attestation is an array.', 'bad-signature', { attestation: [A], sig: S, me: buyerMe });
await add('bad-signature-attestation-string', 'The attestation is a string.', 'bad-signature', { attestation: 'attestation', sig: S, me: buyerMe });
const shape: Array<[string, string, (x: any) => void]> = [
  ['v-2', 'v is 2.', (x) => { x.v = 2; }],
  ['v-string', 'v is the string "1".', (x) => { x.v = '1'; }],
  ['extra-top-level-key', 'An extra top-level key.', (x) => { x.extra = true; }],
  ['missing-channels', 'No channels.', (x) => { delete x.channels; }],
  ['channels-array', 'channels is an array.', (x) => { x.channels = [x.channels.escrow, x.channels.signals]; }],
  ['channel-unknown-kind', 'A channel of an unknown kind.', (x) => { x.channels.payments = x.channels.escrow; }],
  ['channel-value-not-string', 'A channel value that is a number.', (x) => { x.channels.signals = 7; }],
  ['trade-not-string', 'trade is a number.', (x) => { x.trade = 1234; }],
  ['participants-missing-mod', 'No moderator slot.', (x) => { delete x.participants.mod; }],
  ['participants-extra-role', 'A fourth participant.', (x) => { x.participants.admin = clone(x.participants.mod); }],
  ['participants-array', 'participants is an array.', (x) => { x.participants = [x.participants.buyer, x.participants.seller, x.participants.mod]; }],
  ['participant-key-upper-case', 'A participant key in upper-case hex.', (x) => { x.participants.seller.boxPublic = x.participants.seller.boxPublic.toUpperCase(); }],
  ['participant-key-short', 'A 31-byte participant key.', (x) => { x.participants.mod.signPublic = x.participants.mod.signPublic.slice(2); }],
  ['participant-missing-box', 'A participant without its box key.', (x) => { delete x.participants.seller.boxPublic; }],
  ['participants-share-sign-key', 'The buyer and the moderator share a signing key.', (x) => { x.participants.mod.signPublic = x.participants.buyer.signPublic; }],
  ['issuedAt-no-millis', 'issuedAt without milliseconds.', (x) => { x.issuedAt = '2026-11-20T10:00:00Z'; }],
  ['issuedAt-date-only', 'issuedAt is a date only.', (x) => { x.issuedAt = '2026-11-20'; }],
  ['issuedAt-offset', 'issuedAt with a +00:00 offset.', (x) => { x.issuedAt = '2026-11-20T10:00:00.000+00:00'; }],
  ['issuedAt-feb-30', 'issuedAt on 30 February.', (x) => { x.issuedAt = '2026-02-30T10:00:00.000Z'; }],
  ['issuedAt-hour-24', 'issuedAt at 24:00.', (x) => { x.issuedAt = '2026-11-20T24:00:00.000Z'; }],
  ['issuedAt-second-60', 'issuedAt with second 60.', (x) => { x.issuedAt = '2026-11-20T10:00:60.000Z'; }],
  ['issuedAt-month-13', 'issuedAt in month 13.', (x) => { x.issuedAt = '2026-13-20T10:00:00.000Z'; }],
  ['issuedAt-number', 'issuedAt is epoch milliseconds.', (x) => { x.issuedAt = ISSUED; }],
  ['terms-extra-key', 'Terms with an unknown key.', (x) => { x.terms.bonus = '1'; }],
  ['terms-null', 'Terms are null.', (x) => { x.terms = null; }],
  ['deal-extra-key', 'A deal with an unknown key.', (x) => { x.terms.deal.note = 'x'; }],
  ['deal-missing-method', 'A deal without methodId.', (x) => { delete x.terms.deal.methodId; }],
  ['deal-poster-mod', 'poster is "mod".', (x) => { x.terms.deal.poster = 'mod'; }],
  ['deal-amount-leading-zero', 'takeAmountAtomic with a leading zero.', (x) => { x.terms.deal.takeAmountAtomic = '0' + x.terms.deal.takeAmountAtomic; }],
  ['deal-amount-zero', 'takeAmountAtomic "0".', (x) => { x.terms.deal.takeAmountAtomic = '0'; }],
  ['deal-amount-number', 'takeAmountAtomic as a JSON number.', (x) => { x.terms.deal.takeAmountAtomic = 2000000000000; }],
  ['deal-amount-32-digits', 'centsPerXmr with 32 digits.', (x) => { x.terms.deal.centsPerXmr = '1'.repeat(32); }],
  ['deal-method-empty', 'An empty methodId.', (x) => { x.terms.deal.methodId = ''; }],
  ['deal-method-65', 'A 65-character methodId.', (x) => { x.terms.deal.methodId = 'm'.repeat(65); }],
  ['deal-currency-17', 'A 17-character currency.', (x) => { x.terms.deal.currency = 'C'.repeat(17); }],
  ['deal-instructions-upper-case', 'instructionsSha256 in upper case.', (x) => { x.terms.deal.instructionsSha256 = x.terms.deal.instructionsSha256.toUpperCase(); }],
  ['pay-window-0', 'payWindowMin 0.', (x) => { x.terms.payWindowMin = 0; }],
  ['pay-window-over-max', `payWindowMin ${MAX_PAY_WINDOW_MIN + 1}.`, (x) => { x.terms.payWindowMin = MAX_PAY_WINDOW_MIN + 1; }],
  ['pay-window-fraction', 'payWindowMin 60.5.', (x) => { x.terms.payWindowMin = 60.5; }],
  ['pay-window-string', 'payWindowMin "60".', (x) => { x.terms.payWindowMin = '60'; }],
  ['buyer-payout-empty', 'An empty buyer payout address.', (x) => { x.terms.buyerPayout = ''; }],
  ['seller-refund-257', 'A 257-character refund address.', (x) => { x.terms.sellerRefund = 'S'.repeat(257); }],
  ['lien-extra-key', 'A lien recovery with an extra key.', (x) => { x.terms.lienRecovery = { address: CREDITOR, amountAtomic: '10000000000', memo: 'x' }; }],
  ['lien-amount-not-decimal', 'A lien recovery amount "1e10".', (x) => { x.terms.lienRecovery = { address: CREDITOR, amountAtomic: '1e10' }; }],
  ['lien-address-empty', 'A lien recovery to an empty address.', (x) => { x.terms.lienRecovery = { address: '', amountAtomic: '10000000000' }; }],
  ['seller-lien-null', 'sellerLienRecovery is null.', (x) => { x.terms.sellerLienRecovery = null; }],
  ['fee-owed-without-rate', 'A buyer owed fee without its pinned rate.', (x) => { x.terms.buyerFeeOwedAtomic = '1000'; }],
  ['rate-without-fee-owed', 'A seller pinned rate without its owed fee.', (x) => { x.terms.sellerFeeOwedRateBps = 5000; }],
  ['fee-owed-zero', 'A buyer owed fee of "0".', (x) => { x.terms.buyerFeeOwedAtomic = '0'; x.terms.buyerFeeOwedRateBps = 5000; }],
  ['rate-zero', 'A pinned rate of 0.', (x) => { x.terms.buyerFeeOwedAtomic = '1000'; x.terms.buyerFeeOwedRateBps = 0; }],
  ['rate-over-max', 'A pinned rate of 10001.', (x) => { x.terms.sellerFeeOwedAtomic = '1000'; x.terms.sellerFeeOwedRateBps = 10001; }],
  ['rate-fraction', 'A pinned rate of 50.5.', (x) => { x.terms.sellerFeeOwedAtomic = '1000'; x.terms.sellerFeeOwedRateBps = 50.5; }],
];
for (const [n, d, fn] of shape) {
  await add(`bad-signature-shape-${n}`, `Malformed, though validly signed: ${d}`, 'bad-signature', { ...edited(A, fn), me: buyerMe });
}
await add('valid-rate-written-as-float', 'A pinned rate written 5000.0 in the served text is the number 5000.', 'ok', {
  attestationText: JSON.stringify(full.attestation).replace('"buyerFeeOwedRateBps":5000', '"buyerFeeOwedRateBps":5000.0'), sig: full.sig, me: { ...buyerMe, deal: fullBuyerDeal },
});

// ───────────────────────────── not-me ─────────────────────────────
await add('not-me-other-keys', "The device's own identity is not in its slot (a swapped participant).", 'not-me', { attestation: A, sig: S, me: { ...buyerMe, signPublic: stranger.signPublic, boxPublic: stranger.boxPublic } });
await add('not-me-box-key-differs', 'The signing key matches but the box key does not.', 'not-me', { attestation: A, sig: S, me: { ...buyerMe, boxPublic: stranger.boxPublic } });
await add('not-me-sign-key-differs', 'The box key matches but the signing key does not.', 'not-me', { attestation: A, sig: S, me: { ...buyerMe, signPublic: stranger.signPublic } });
await add('not-me-wrong-role', "The seller's identity checking as the buyer.", 'not-me', { attestation: A, sig: S, me: { ...buyerMe, signPublic: seller.signPublic, boxPublic: seller.boxPublic } });
await add('not-me-before-bad-time', 'An identity failure is reported before a time failure.', 'not-me', { attestation: A, sig: S, me: { ...buyerMe, signPublic: stranger.signPublic, boxPublic: stranger.boxPublic, now: ISSUED - DAY } });

// ───────────────────────────── wrong-trade ─────────────────────────────
await add('wrong-trade-other-trade', 'The device is in another trade.', 'wrong-trade', { attestation: A, sig: S, me: { ...buyerMe, trade: OTHER_CODE } });
await add('wrong-trade-attested-other-trade', 'A validly signed attestation of another trade (with that trade\'s channels).', 'wrong-trade', {
  ...(await withTerms(TERMS, ISSUED_AT, modKey, OTHER_CODE)), me: buyerMe,
});
await add('wrong-trade-attested-malformed-code', 'A validly signed attestation whose trade is not a trade code.', 'wrong-trade', { ...edited(A, (x) => { x.trade = 'not-a-code'; }), me: buyerMe });
await add('wrong-trade-attested-code-with-u', 'An attested trade code with U (not in the alphabet).', 'wrong-trade', { ...edited(A, (x) => { x.trade = 'K7QM-2XRT-9VHD-4NPU'; }), me: buyerMe });
await add('wrong-trade-attested-non-ascii', 'An attested trade code with a non-ASCII character.', 'wrong-trade', { ...edited(A, (x) => { x.trade = 'K7QM-2XRT-9VHD-4NPŴ'; }), me: buyerMe });
await add('wrong-trade-self-malformed', "The device's own trade code is malformed.", 'wrong-trade', { attestation: A, sig: S, me: { ...buyerMe, trade: 'K7QM-2XRT-9VHD' } });

// ───────────────────────────── wrong-channel ─────────────────────────────
await add('wrong-channel-escrow-value', 'The escrow channel is not channelFor(trade, "escrow").', 'wrong-channel', { ...edited(A, (x) => { x.channels.escrow = x.channels.signals; }), me: buyerMe });
await add('wrong-channel-signals-other-trade', "The signals channel is another trade's.", 'wrong-channel', { ...edited(A, (x) => { x.channels.signals = OTHER_SIGNALS; }), me: buyerMe });
await add('wrong-channel-empty', 'An empty channel set.', 'wrong-channel', { ...edited(A, (x) => { x.channels = {}; }), me: buyerMe });
await add('wrong-channel-missing-signals', 'No signals channel.', 'wrong-channel', { ...edited(A, (x) => { delete x.channels.signals; }), me: buyerMe });
await add('wrong-channel-extra-chat', 'An extra chat channel on a trade attestation.', 'wrong-channel', { ...edited(A, (x) => { x.channels.chat = CHAT_CHANNEL_OF_CODE; }), me: buyerMe });
await add('wrong-channel-before-wrong-terms', 'A channel failure is reported before a terms failure.', 'wrong-channel', { ...edited(A, (x) => { x.channels.escrow = x.channels.signals; }), me: { ...buyerMe, ownAddress: SELLER_REFUND } });

// ───────────────────────────── wrong-terms ─────────────────────────────
await add('wrong-terms-no-terms', 'A trade attestation without terms.', 'wrong-terms', { ...edited(A, (x) => { delete x.terms; }), me: buyerMe });
for (const [field, value] of [['poster', 'buyer'], ['takeAmountAtomic', (TAKE + 1n).toString()], ['currency', 'USD'], ['centsPerXmr', '15001'], ['maxFiatCents', '59999']] as const) {
  await add(`wrong-terms-deal-${field}`, `The confirmed deal's ${field} differs.`, 'wrong-terms', { attestation: A, sig: S, me: { ...buyerMe, deal: { ...DEAL, [field]: value } } });
}
await add('wrong-terms-own-address-buyer', "The attested buyer payout is not this device's own address.", 'wrong-terms', { attestation: A, sig: S, me: { ...buyerMe, ownAddress: SELLER_REFUND } });
await add('wrong-terms-own-address-seller', "The attested seller refund is not this device's own address.", 'wrong-terms', { attestation: A, sig: S, me: { ...sellerMe, ownAddress: BUYER_PAYOUT } });
await add('wrong-terms-no-deal', 'The device passes no confirmed deal (fail closed).', 'wrong-terms', { attestation: A, sig: S, me: { ...buyerMe, deal: undefined } });
await add('wrong-terms-no-own-address', 'The device passes no own address (fail closed).', 'wrong-terms', { attestation: A, sig: S, me: { ...buyerMe, ownAddress: undefined } });
await add('wrong-terms-empty-own-address', 'The device passes an empty own address (fail closed).', 'wrong-terms', { attestation: A, sig: S, me: { ...buyerMe, ownAddress: '' } });
await add('wrong-terms-pay-window', 'The time to pay this device was shown differs.', 'wrong-terms', { attestation: A, sig: S, me: { ...buyerMe, payWindowMin: 90 } });
await add('wrong-terms-method', 'The payment method this device was shown differs.', 'wrong-terms', { attestation: A, sig: S, me: { ...sellerMe, methodId: 'zelle' } });
await add('wrong-terms-before-bad-time', 'A terms failure is reported before a time failure.', 'wrong-terms', { attestation: A, sig: S, me: { ...buyerMe, ownAddress: SELLER_REFUND, now: ISSUED - DAY } });

// ───────────────────────────── bad-time ─────────────────────────────
await add('bad-time-future', "Issued 10 min + 1 ms in the device's future.", 'bad-time', { attestation: A, sig: S, me: { ...buyerMe, now: ISSUED - SKEW - 1 } });
await add('bad-time-far-future', 'Issued a day in the future.', 'bad-time', { attestation: A, sig: S, me: { ...sellerMe, now: ISSUED - DAY } });
await add('bad-time-before-identity', 'Issued 10 min + 1 ms before this device made the identity it names.', 'bad-time', { attestation: A, sig: S, me: { ...buyerMe, identityCreatedAt: ISSUED + SKEW + 1 } });
await add('bad-time-identity-negative', 'An identity time below 0.', 'bad-time', { attestation: A, sig: S, me: { ...buyerMe, identityCreatedAt: -1 } });
await add('bad-time-before-take', 'Issued 10 min + 1 ms before the take time shown.', 'bad-time', { attestation: A, sig: S, me: { ...buyerMe, takenAt: new Date(ISSUED + SKEW + 1).toISOString() } });
await add('bad-time-take-unreadable', 'A take time that is given but unreadable.', 'bad-time', { attestation: A, sig: S, me: { ...buyerMe, takenAt: 'not a time' } });
await add('bad-time-take-not-canonical', 'A take time without milliseconds.', 'bad-time', { attestation: A, sig: S, me: { ...buyerMe, takenAt: '2026-11-20T09:00:00Z' } });

// ───────────────────────────── the other helpers ─────────────────────────────
const channelCodes = [CODE, OTHER_CODE, CHAT, '0000-0000-0000-0000', 'ZZZZ-ZZZZ-ZZZZ-ZZZZ'];
const channels: Array<{ code: string; kind: string; channel: string }> = [];
for (const code of channelCodes) for (const kind of ['escrow', 'signals', 'chat'] as const) channels.push({ code, kind, channel: await channelFor(code, kind) });
channels.push({ code: 'k7qm2xrt9vhd4npw', kind: 'escrow', channel: await channelFor('k7qm2xrt9vhd4npw', 'escrow') });

const signatureOnly: Array<{ name: string; attestation: unknown; sig: unknown; keys: KeyJson[]; ok: boolean }> = [];
for (const [name, a, sig, keys] of [
  ['valid-trade', A, S, defaultKeys()],
  ['valid-chat', chatBase.attestation, chatBase.sig, defaultKeys()],
  ['other-key', A, S, [{ signPublic: otherModKey.signPublic, notBefore: null, notAfter: null }]],
  ['message-changed', { ...clone(A), issuedAt: '2026-11-20T10:00:00.001Z' }, S, defaultKeys()],
  ['malformed-shape', edited(A, (x) => { x.v = 2; }).attestation, edited(A, (x) => { x.v = 2; }).sig, defaultKeys()],
] as Array<[string, unknown, unknown, KeyJson[]]>) {
  let ok = true;
  try {
    await verifyAttestationSignature(a as Attestation, sig as string, keys as AttestationKey[]);
  } catch (e) {
    if (!(e instanceof AttestationError) || e.code !== 'bad-signature') throw e;
    ok = false;
  }
  signatureOnly.push({ name, attestation: a, sig, keys, ok });
}

const identityProofs: Array<{ name: string; code: string; role: string; signPublic: string; boxPublic: string; proof: string; messageHex: string; valid: boolean }> = [];
{
  const good = proofOf(CODE, 'buyer', buyer);
  const flip = (h: string) => (h[0] === '0' ? '1' : '0') + h.slice(1);
  for (const [name, code, role, sp, bp, proof] of [
    ['valid-buyer', CODE, 'buyer', buyer.signPublic, buyer.boxPublic, good],
    ['valid-seller', CODE, 'seller', seller.signPublic, seller.boxPublic, proofOf(CODE, 'seller', seller)],
    ['other-role', CODE, 'seller', buyer.signPublic, buyer.boxPublic, good],
    ['other-code', OTHER_CODE, 'buyer', buyer.signPublic, buyer.boxPublic, good],
    ['box-not-conversion', CODE, 'buyer', buyer.signPublic, stranger.boxPublic, good],
    ['proof-flipped', CODE, 'buyer', buyer.signPublic, buyer.boxPublic, flip(good)],
    ['proof-upper-case', CODE, 'buyer', buyer.signPublic, buyer.boxPublic, good.toUpperCase()],
    ['sign-key-upper-case', CODE, 'buyer', buyer.signPublic.toUpperCase(), buyer.boxPublic, good],
  ] as Array<[string, string, 'buyer' | 'seller', string, string, string]>) {
    identityProofs.push({ name, code, role, signPublic: sp, boxPublic: bp, proof, messageHex: hex(identityProofBytes(code, role, sp, bp)), valid: await identityProofValid(code, role, { signPublic: sp, boxPublic: bp, proof }) });
  }
}

const instructions: Array<{ name: string; text: string; sha256: string; matchesAttested: boolean }> = [];
for (const [name, text] of [['attested', INSTRUCTIONS], ['trailing-space', INSTRUCTIONS + ' '], ['empty', ''], ['nfd', INSTRUCTIONS.normalize('NFD')]] as const) {
  instructions.push({ name, text, sha256: await instructionsSha256(text), matchesAttested: await instructionsMatch(text, { deal: DEAL_TERMS }) });
}

const x2fCommit = (() => {
  try {
    return execSync('git rev-parse HEAD', { encoding: 'utf8' }).trim();
  } catch {
    return 'unknown';
  }
})();

process.stdout.write(
  JSON.stringify(
    {
      description:
        'Golden vectors for packages/trade/src/attestation.ts verifyAttestation, made by running the web code. Bytes signed: UTF-8 of "x2f/attestation/v1\\0" + canonicalJson(attestation), Ed25519 under a pinned key whose [notBefore, notAfter] holds issuedAt. `keys` is the pinned list (attestationKeys); `me` is AttestationSelf with the confirmed deal\'s bigints as decimal strings and `now` / `identityCreatedAt` in ms. A case gives `attestation` (parsed JSON) or `attestationText` (the exact text served). An accepted verdict carries what the runtime and the chat engine then take from it: the normalised trade, the participants\' keys and the terms (null for a chat).',
      x2fCommit,
      clockSkewMs: SKEW,
      maxPayWindowMin: MAX_PAY_WINDOW_MIN,
      modSigningPublic: modKey.signPublic,
      cases,
      signatureOnly,
      channels,
      identityProofs,
      instructions,
    },
    null,
    1,
  ) + '\n',
);
