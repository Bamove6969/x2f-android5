// Golden vectors for the Android escrow multisig party (core/escrow/EscrowParty.kt), produced by the REAL
// web code:
//  - packages/escrow/src/party.ts       runParty: the setup rounds (msig.prepare → msig.make → msig.kex:n →
//                                       msig.addr → msig.ready), their schema (wellFormed), the echo /
//                                       equivocation checks, the address check, resends with backoff, and
//                                       the verdict for every other key (spend.*, release keys) before a release
//  - packages/protocol                  seal / open (envelope v1), ReplayGuard, canonicalJson
//  - packages/trade/src/channels.ts     channelFor(code, 'escrow')
//
// Three web parties (buyer, seller, mod) run against each other over an in-memory relay that delivers
// every envelope to both other roles (the relay cannot read `to`), one frame at a time, in a scripted
// order. Each party's inputs (start, frames, timer ticks, reconnects, the clock) and outputs (every save
// of its PartyState, every frame it sends, every ignored reason, ready / ready-rejected, the transport
// closing on a fatal error) are recorded per role, so the Android test replays one role's inputs into an
// EscrowParty and asserts the same outputs byte for byte.
//
// The wallet is a FAKE, deterministic engine (StagingMultisigSession below). It is the same algorithm as
// Android's staging engine (app/src/debug/.../StagingMultisigSession.kt); the Android test checks both
// against `staging` here. It is NOT Monero: it only has wallet2's message flow for a 2-of-3 (round-1
// message naming a signer key → make → one more kex round → ready) and its refusals (bad-multisig).
//
// Randomness is a deterministic stream (sha256 of a public label and a counter) swapped in for libsodium's
// randombytes_buf, one stream per role per trace; Date.now and setInterval are replaced by a scripted clock
// and a manual tick. FIXED TEST KEYS ONLY: every key is SHA-256 of a public label. None is, or may become, real.
//
// Run (from a Bamove6969/X2F checkout at origin/main with node_modules installed):
//   cp tools/party-vectors/android-party-vectors.mts <X2F>/tools/
//   cd <X2F> && npx tsx tools/android-party-vectors.mts > party-vectors.json
// then copy the output to app/src/test/resources/party-vectors.json. The output is deterministic: a rerun at
// the same X2F commit gives the same file byte for byte. (Where node_modules lacks esbuild's platform binary
// or @babel/runtime, point ESBUILD_BINARY_PATH at an esbuild binary of the same version and NODE_PATH at a
// node_modules holding @babel/runtime.)
import { createHash } from 'node:crypto';
import sodium from 'libsodium-wrappers';
import { ROLES, type Role } from '@x2f/core';
import { ReplayGuard, canonicalJson, open, seal, type Identity, type Participants } from '@x2f/protocol';
import { channelFor } from '@x2f/trade';
import { EscrowError, type EscrowEngine, type EscrowSession, type Incoming, type Outgoing, type Payout, type SavedSession, type TxStatus } from '../packages/escrow/src/engine.js';
import { releaseTag, runParty, type Funds, type Outcome, type PartyHandle, type PartyState } from '../packages/escrow/src/party.js';
import { checkPayouts, checkTxSet, feeBearers, networkFeeShares, sumPayouts } from '../packages/escrow/src/verify.js';

await sodium.ready;

const hex = (b: Uint8Array): string => Buffer.from(b).toString('hex');
const seed = (label: string): Uint8Array => new Uint8Array(createHash('sha256').update(`x2f-android-party-vectors/v1/${label}`).digest());
const bytesOf = (label: string, n: number): Uint8Array => {
  const out = new Uint8Array(n);
  for (let i = 0, c = 0; i < n; c++) {
    const s = seed(`${label}/${c}`);
    out.set(s.subarray(0, Math.min(32, n - i)), i);
    i += 32;
  }
  return out;
};

// ── deterministic randomness, clock and timer ─────────────────────────

/** The current stream; call i of stream s gives bytesOf(`rng/<s>/<i>`, n). One stream per role per trace. */
let rngLabel: string | null = null;
const rngCount = new Map<string, number>();
(sodium as { randombytes_buf: unknown }).randombytes_buf = (n: number) => {
  if (rngLabel === null) throw new Error('randombytes_buf outside a fixed stream');
  const i = rngCount.get(rngLabel) ?? 0;
  rngCount.set(rngLabel, i + 1);
  return bytesOf(`rng/${rngLabel}/${i}`, n);
};

let now = 0;
Date.now = () => now;
/** The party's setInterval callback per role (ticked by the script, never by real time). */
let lastInterval: (() => void) | null = null;
(globalThis as { setInterval: unknown }).setInterval = (fn: () => void) => {
  lastInterval = fn;
  return 0;
};
(globalThis as { clearInterval: unknown }).clearInterval = () => undefined;

// ── the fake engine (Android: StagingMultisigSession) ─────────────────

const ALPHABET = '123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz';
const R1 = 'StagingMsigR1';
const R2 = 'StagingMsigR2';
const R3 = 'StagingMsigR3';
const KEY = /^[0-9a-f]{64}$/;
const B64_32 = /^[A-Za-z0-9+/]{43}=$/;

/** SHA-256 over each part as a 4-byte big-endian UTF-8 length and the bytes. */
function h(...parts: string[]): Uint8Array {
  const d = createHash('sha256');
  for (const p of parts) {
    const b = Buffer.from(p, 'utf8');
    const len = Buffer.alloc(4);
    len.writeUInt32BE(b.length);
    d.update(len);
    d.update(b);
  }
  return new Uint8Array(d.digest());
}
const hh = (...parts: string[]): string => hex(h(...parts));

function stagingAddress(signers: string[]): string {
  let out = '4';
  for (let counter = 0; out.length < 95; counter++) {
    for (const b of h('x2f:staging:msig:address:v1', signers[0]!, signers[1]!, signers[2]!, String(counter))) {
      if (out.length >= 95) break;
      out += ALPHABET[b % 58];
    }
  }
  return out;
}

// ── the fake chain (Android: StagingLedger) ───────────────────────────

/** Blocks before a deposit is spendable (wallet2's 10-block unlock). */
const UNLOCK_BLOCKS = 10;
/** Every staging tx's network fee: odd and not a multiple of 3, so fee shares carry a remainder. */
const STAGING_FEE = 7_000_001n;
/** The co-signer's fee bound when it has none saved (stands in for the daemon's estimate): FEE_BOUND_FLOOR. */
const STAGING_FEE_BOUND = 200_000_000n;
const DEC = /^(?:0|[1-9][0-9]{0,30})$/;
const HEX128 = /^[0-9a-f]{128}$/;

interface LDeposit { txHash: string; amount: bigint; height: number | null }
interface LTx { txHash: string; status: 'pool' | 'block'; height: number | null; inputs: string[]; outputs: { address: string; amount: bigint }[]; fee: bigint; txKey: string; signers: string[] }

/**
 * One escrow's fake chain, shared by the three wallets of a trace and driven by the script (deposits,
 * blocks, a daemon that is down or refuses a broadcast, a foreign spend). Every wallet sees all of it
 * (no key images: a moderator sees a seller–buyer spend without importing spend.info). Its JSON form is
 * each step's `chain` input, so a replay of one role sees the chain the web party saw.
 */
class StagingLedger {
  height = 100;
  down = false;
  refuseSubmit = false;
  deposits: LDeposit[] = [];
  txs: LTx[] = [];

  fund(amount: bigint, confirmed = true): void {
    this.deposits.push({ txHash: hh('x2f:staging:chain:deposit:v1', String(this.deposits.length)), amount, height: confirmed ? this.height : null });
  }

  /** `n` blocks: what is in the pool (deposits and txs) goes into the first. */
  mine(n: number): void {
    for (const d of this.deposits) if (d.height === null) d.height = this.height + 1;
    for (const t of this.txs) if (t.status === 'pool') { t.status = 'block'; t.height = this.height + 1; }
    this.height += n;
  }

  /** Another tx (not from these wallets) empties the escrow, in a block. */
  foreignSpend(to: string): void {
    const u = this.unspent();
    const total = u.reduce((s, d) => s + d.amount, 0n);
    this.txs.push({ txHash: hh('x2f:staging:chain:foreign:v1', String(this.txs.length)), status: 'block', height: this.height, inputs: u.map((d) => d.txHash), outputs: [{ address: to, amount: total - STAGING_FEE }], fee: STAGING_FEE, txKey: hh('x2f:staging:chain:foreign-key:v1', String(this.txs.length)), signers: [] });
  }

  unspent(): LDeposit[] {
    return this.deposits.filter((d) => !this.txs.some((t) => t.inputs.includes(d.txHash)));
  }

  unlocked(d: LDeposit): boolean {
    return d.height !== null && this.height - d.height >= UNLOCK_BLOCKS;
  }

  toJSON(): unknown {
    return {
      height: this.height,
      down: this.down,
      refuseSubmit: this.refuseSubmit,
      deposits: this.deposits.map((d) => ({ txHash: d.txHash, amountAtomic: d.amount.toString(), height: d.height })),
      txs: this.txs.map((t) => ({ txHash: t.txHash, status: t.status, height: t.height, inputs: [...t.inputs], outputs: t.outputs.map((o) => ({ address: o.address, amountAtomic: o.amount.toString() })), feeAtomic: t.fee.toString(), txKey: t.txKey, signers: [...t.signers] })),
    };
  }
}

const utf8Hex = (s: string): string => Buffer.from(s, 'utf8').toString('hex');
/** Strict: hex of well-formed UTF-8 only (malformed bytes are refused, never replaced). */
const hexUtf8 = (h: string): string | null => {
  if (h.length > 200_000 || !/^(?:[0-9a-f]{2})+$/.test(h)) return null;
  try {
    return new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(Buffer.from(h, 'hex'));
  } catch {
    return null;
  }
};

interface StagingSet { v: 1; builder: string; builderExport: string; cosignerExport: string; fee: string; inputs: string[]; outputs: { address: string; amountAtomic: string }[] }

/** A staging tx set's JSON text, or null for anything buildRelease cannot write. */
function decodeSet(text: string): StagingSet | null {
  let o: unknown;
  try {
    o = JSON.parse(text);
  } catch {
    return null;
  }
  if (typeof o !== 'object' || o === null || Array.isArray(o)) return null;
  const s = o as Record<string, unknown>;
  const keys = Object.keys(s).sort().join(',');
  if (keys !== 'builder,builderExport,cosignerExport,fee,inputs,outputs,v' || s.v !== 1) return null;
  if (typeof s.builder !== 'string' || !KEY.test(s.builder) || typeof s.builderExport !== 'string' || !HEX128.test(s.builderExport) || typeof s.cosignerExport !== 'string' || !HEX128.test(s.cosignerExport)) return null;
  if (typeof s.fee !== 'string' || !DEC.test(s.fee)) return null;
  if (!Array.isArray(s.inputs) || s.inputs.length === 0 || s.inputs.length > 16 || !s.inputs.every((i) => typeof i === 'string' && KEY.test(i))) return null;
  if (!Array.isArray(s.outputs) || s.outputs.length === 0 || s.outputs.length > 16) return null;
  for (const x of s.outputs) {
    if (typeof x !== 'object' || x === null || Array.isArray(x)) return null;
    const out = x as Record<string, unknown>;
    if (Object.keys(out).sort().join(',') !== 'address,amountAtomic' || typeof out.address !== 'string' || out.address === '' || out.address.length > 256 || typeof out.amountAtomic !== 'string' || !DEC.test(out.amountAtomic)) return null;
  }
  if (canonicalJson(s) !== text) return null;
  return s as unknown as StagingSet;
}

class StagingMultisigSession implements EscrowSession {
  constructor(
    private readonly seedHex: string,
    private readonly ledger: StagingLedger,
    private round = 0,
    private signers: string[] = [],
    private addr = '',
    private exports = 0,
    private imported: string[] = [],
  ) {}

  private own(): string {
    return hh('x2f:staging:msig:signer:v1', this.seedHex);
  }

  /** A peer's message of this round: `prefix` + the signer key + 64 hex; its signer key, or null. */
  private peerKeys(peers: string[], prefix: string): string[] {
    if (!Array.isArray(peers) || peers.length !== 2) throw new EscrowError('bad-multisig', 'expected 2 peers');
    const keys = peers.map((p) => (typeof p === 'string' && p.startsWith(prefix) && p.length === prefix.length + 128 && /^[0-9a-f]+$/.test(p.slice(prefix.length)) ? p.slice(prefix.length, prefix.length + 64) : null));
    if (keys.some((k) => k === null)) throw new EscrowError('bad-multisig', 'a peer message is not of this round');
    return keys as string[];
  }

  async prepare(): Promise<string> {
    return R1 + this.own();
  }

  async make(peers: string[]): Promise<string> {
    if (this.round !== 0) throw new EscrowError('bad-multisig', 'already multisig');
    if (!Array.isArray(peers) || peers.length !== 2) throw new EscrowError('bad-multisig', 'expected 2 peers');
    const keys = peers.map((p) => (typeof p === 'string' && p.startsWith(R1) && KEY.test(p.slice(R1.length)) ? p.slice(R1.length) : null));
    if (keys.some((k) => k === null)) throw new EscrowError('bad-multisig', 'a peer setup message is not a round-1 kex message');
    const all = [this.own(), ...(keys as string[])];
    if (new Set(all).size !== 3) throw new EscrowError('bad-multisig', 'two signers share a key');
    this.signers = [...all].sort();
    this.round = 1;
    return R2 + this.own() + hh('x2f:staging:msig:kex:v1', this.seedHex, '2', this.signers.join(','));
  }

  async exchange(peers: string[]): Promise<{ hex: string; ready: boolean }> {
    if (this.round !== 1 && this.round !== 2) throw new EscrowError('bad-multisig', 'not in a kex round');
    const keys = this.peerKeys(peers, this.round === 1 ? R2 : R3);
    const own = this.own();
    if (keys.some((k) => !this.signers.includes(k) || k === own) || keys[0] === keys[1]) throw new EscrowError('bad-multisig', 'a peer message names another signer');
    if (this.round === 1) {
      this.round = 2;
      return { hex: R3 + own + hh('x2f:staging:msig:kex:v1', this.seedHex, '3', this.signers.join(','), [...peers].sort().join(',')), ready: false };
    }
    this.round = 3;
    this.addr = stagingAddress(this.signers);
    return { hex: '', ready: true };
  }

  async address(): Promise<string> {
    if (this.round !== 3) throw new EscrowError('not-ready');
    return this.addr;
  }

  // ── settlement (fake: the ledger above, wallet2's flow and refusals) ──

  private ready3(): void {
    if (this.round !== 3) throw new EscrowError('not-ready', 'not a finished multisig wallet');
  }

  private daemon(): void {
    if (this.ledger.down) throw new EscrowError('daemon-unavailable', 'staging daemon down');
  }

  private ownExport(n: number): string {
    return this.own() + hh('x2f:staging:msig:export:v1', this.seedHex, String(n));
  }

  private tx(h: string): LTx | undefined {
    return this.ledger.txs.find((t) => t.txHash === h);
  }

  async sync(): Promise<{ balance: bigint; unlocked: bigint }> {
    this.daemon();
    if (this.round !== 3) return { balance: 0n, unlocked: 0n };
    const u = this.ledger.unspent();
    return { balance: u.reduce((s, d) => s + d.amount, 0n), unlocked: u.filter((d) => this.ledger.unlocked(d)).reduce((s, d) => s + d.amount, 0n) };
  }

  async incoming(): Promise<Incoming[]> {
    return this.ledger.deposits.map((d) => ({ txHash: d.txHash, amountAtomic: d.amount, confirmations: d.height === null ? 0 : this.ledger.height - d.height, unlocked: this.ledger.unlocked(d), height: d.height }));
  }

  async chainHeight(): Promise<number> {
    return this.ledger.height;
  }

  async outgoing(): Promise<Outgoing[]> {
    return this.ledger.txs.map((t) => ({ txHash: t.txHash, height: t.height, spentAtomic: t.outputs.reduce((s, o) => s + o.amount, 0n) + t.fee, feeAtomic: t.fee }));
  }

  async exportState(): Promise<string> {
    this.ready3();
    this.exports += 1;
    return this.ownExport(this.exports);
  }

  async importState(peers: string[]): Promise<void> {
    this.ready3();
    const own = this.own();
    if (!Array.isArray(peers) || peers.length === 0 || peers.length > 2) throw new EscrowError('bad-spend-info', 'expected 1 or 2 peer infos');
    const keys = peers.map((p) => (typeof p === 'string' && HEX128.test(p) ? p.slice(0, 64) : ''));
    if (keys.some((k) => !this.signers.includes(k) || k === own) || new Set(keys).size !== keys.length) throw new EscrowError('bad-spend-info', 'not multisig info of this wallet\'s peers');
    this.imported = [...peers];
  }

  async buildRelease(payouts: Payout[]): Promise<{ txSet: string; payouts: Payout[]; txKey?: string; feeAtomic?: bigint }> {
    this.ready3();
    checkPayouts(payouts);
    this.daemon();
    if (this.exports === 0 || this.imported.length === 0) throw new EscrowError('not-ready', 'no multisig info exchanged');
    const u = this.ledger.unspent();
    if (u.length === 0 || u.some((d) => !this.ledger.unlocked(d))) throw new EscrowError('not-ready', 'nothing unlocked to sweep');
    if (sumPayouts(payouts) !== u.reduce((s, d) => s + d.amount, 0n)) throw new EscrowError('bad-payouts', 'payouts do not sweep the escrow');
    const shares = networkFeeShares(STAGING_FEE, feeBearers(payouts));
    if (payouts.some((p, i) => shares[i]! > 0n && p.amountAtomic <= shares[i]!)) throw new EscrowError('build-failed', 'destination amount is zero');
    const set: StagingSet = {
      v: 1,
      builder: this.own(),
      builderExport: this.ownExport(this.exports),
      cosignerExport: this.imported[0]!,
      fee: STAGING_FEE.toString(),
      inputs: u.map((d) => d.txHash),
      outputs: payouts.map((p, i) => ({ address: p.address, amountAtomic: (p.amountAtomic - shares[i]!).toString() })),
    };
    const text = canonicalJson(set);
    return { txSet: utf8Hex(text), payouts, txKey: hh('x2f:staging:tx:key:v1', text), feeAtomic: STAGING_FEE };
  }

  async cosign(): Promise<string> {
    throw new Error('not used by the party');
  }

  async checkRelease(txSet: string, expected: Payout[], maxFee?: bigint): Promise<bigint> {
    this.ready3();
    const text = hexUtf8(txSet);
    const s = text === null ? null : decodeSet(text);
    if (s === null) throw new EscrowError('payout-mismatch', 'not a staging tx set');
    if (this.exports === 0 || s.cosignerExport !== this.ownExport(this.exports)) throw new EscrowError('payout-mismatch', 'not built on this wallet\'s latest multisig info');
    if (!this.imported.includes(s.builderExport) || s.builder === this.own() || !this.signers.includes(s.builder)) throw new EscrowError('payout-mismatch', 'not built by the peer whose info was imported');
    let bound: bigint;
    if (maxFee !== undefined) bound = maxFee;
    else {
      this.daemon();
      bound = STAGING_FEE_BOUND;
    }
    const u = this.ledger.unspent();
    const balance = u.reduce((x, d) => x + d.amount, 0n);
    if (s.inputs.length !== u.length || !u.every((d) => s.inputs.includes(d.txHash))) throw new EscrowError('payout-mismatch', 'inputs are not the escrow');
    const destinations = s.outputs.map((o) => ({ address: o.address, amountAtomic: BigInt(o.amountAtomic) }));
    checkTxSet([{ fee: BigInt(s.fee), unlockTime: 0n, changeAmount: 0n, inputSum: balance, outputSum: sumPayouts(destinations), destinations }], expected, balance, bound);
    return bound;
  }

  async signRelease(txSet: string, expected: Payout[], maxFee?: bigint): Promise<{ signedHex: string; txHash: string }> {
    await this.checkRelease(txSet, expected, maxFee);
    const text = hexUtf8(txSet)!;
    const s = decodeSet(text)!;
    return { signedHex: utf8Hex(canonicalJson({ set: s, cosigner: this.own() })), txHash: hh('x2f:staging:tx:hash:v1', text) };
  }

  async submit(signedHex: string): Promise<string> {
    this.daemon();
    const text = hexUtf8(signedHex);
    let o: { set?: unknown; cosigner?: unknown } | null = null;
    try {
      o = text === null ? null : JSON.parse(text);
    } catch {
      o = null;
    }
    const setText = o !== null && typeof o === 'object' && typeof o.set === 'object' && o.set !== null ? canonicalJson(o.set) : null;
    const s = setText === null ? null : decodeSet(setText);
    if (s === null || typeof o!.cosigner !== 'string' || !KEY.test(o!.cosigner) || canonicalJson(o) !== text) throw new Error('staging daemon: not a signed tx');
    if (this.ledger.refuseSubmit) throw new Error('staging daemon: broadcast refused');
    const txHash = hh('x2f:staging:tx:hash:v1', setText!);
    if (this.tx(txHash)) throw new Error('staging daemon: tx already known');
    if (s.inputs.some((i) => !this.ledger.unspent().some((d) => d.txHash === i))) throw new Error('staging daemon: double spend');
    this.ledger.txs.push({ txHash, status: 'pool', height: null, inputs: [...s.inputs], outputs: s.outputs.map((x) => ({ address: x.address, amount: BigInt(x.amountAtomic) })), fee: BigInt(s.fee), txKey: hh('x2f:staging:tx:key:v1', setText!), signers: [s.builder, o!.cosigner as string] });
    return txHash;
  }

  async txStatus(h: string): Promise<TxStatus> {
    this.daemon();
    return this.tx(h)?.status ?? 'none';
  }

  async txSeen(h: string): Promise<boolean> {
    this.daemon();
    return this.tx(h)?.status === 'block';
  }

  async spentBy(h: string): Promise<boolean> {
    const t = this.tx(h);
    return t !== undefined && t.status === 'block' && t.inputs.length > 0 && t.inputs.every((i) => this.ledger.deposits.some((d) => d.txHash === i));
  }

  async txHeight(h: string): Promise<number | null> {
    this.daemon();
    const t = this.tx(h);
    return t?.status === 'block' ? t.height : null;
  }

  async txKey(h: string): Promise<string | null> {
    const t = this.tx(h);
    return t !== undefined && t.signers.includes(this.own()) ? t.txKey : null;
  }

  async txKeyPays(h: string, key: string, addresses: string[], known?: bigint): Promise<{ inPool: boolean; received: bigint[]; feeAtomic: bigint } | null | 'unavailable'> {
    if (this.ledger.down) return 'unavailable';
    const t = this.tx(h);
    if (t === undefined || t.txKey !== key) return null;
    return { inPool: t.status === 'pool', received: addresses.map((a) => t.outputs.filter((o) => o.address === a).reduce((x, o) => x + o.amount, 0n)), feeAtomic: known ?? t.fee };
  }

  async proveTx(h: string, key: string, addresses: string[]): Promise<{ inBlock: boolean; feeAtomic: bigint; received: bigint[]; spendsEscrow: boolean } | null> {
    this.daemon();
    const t = this.tx(h);
    if (t === undefined || t.txKey !== key) return null;
    return {
      inBlock: t.status === 'block',
      feeAtomic: t.fee,
      received: addresses.map((a) => t.outputs.filter((o) => o.address === a).reduce((x, o) => x + o.amount, 0n)),
      spendsEscrow: t.inputs.length > 0 && t.inputs.every((i) => this.ledger.deposits.some((d) => d.txHash === i)),
    };
  }

  async save(): Promise<SavedSession> {
    return {
      v: 1,
      keys: Buffer.from(this.seedHex, 'hex').toString('base64'),
      cache: Buffer.from(`${this.round}|${this.signers.join(',')}|${this.addr}|${this.exports}|${this.imported.join(',')}`, 'utf8').toString('base64'),
    };
  }

  static resume(saved: SavedSession, ledger: StagingLedger): StagingMultisigSession {
    const bad = (): never => {
      throw new EscrowError('bad-saved-session');
    };
    if (typeof saved !== 'object' || saved === null || saved.v !== 1 || typeof saved.keys !== 'string' || typeof saved.cache !== 'string' || !B64_32.test(saved.keys)) return bad();
    const seedHex = Buffer.from(saved.keys, 'base64').toString('hex');
    const parts = Buffer.from(saved.cache, 'base64').toString('utf8').split('|');
    if (parts.length !== 5 || !/^[0-3]$/.test(parts[0]!) || !/^(?:0|[1-9][0-9]{0,5})$/.test(parts[3]!)) return bad();
    const round = Number(parts[0]);
    const signers = parts[1] === '' ? [] : parts[1]!.split(',');
    const addr = parts[2]!;
    const exports = Number(parts[3]);
    const imported = parts[4] === '' ? [] : parts[4]!.split(',');
    if (signers.some((k) => !KEY.test(k)) || (round === 0) !== (signers.length === 0) || (round > 0 && signers.length !== 3)) return bad();
    if (round === 3 ? addr !== stagingAddress(signers) : addr !== '') return bad();
    if (imported.some((x) => !HEX128.test(x)) || imported.length > 2 || (round !== 3 && (exports !== 0 || imported.length !== 0))) return bad();
    return new StagingMultisigSession(seedHex, ledger, round, signers, addr, exports, imported);
  }

  async close(): Promise<void> {}
}

/** The engine of one role: create() uses the role's seed; every wallet of a trace shares its ledger. */
const engineFor = (seedHex: string, ledger: StagingLedger): EscrowEngine => ({
  create: async () => new StagingMultisigSession(seedHex, ledger),
  resume: async (saved) => StagingMultisigSession.resume(saved, ledger),
});

// ── identities, trade ─────────────────────────────────────────────────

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
const CODE = 'ABCD-EFGH-JKMN-PQRS';
const OTHER_CODE = 'WXYZ-2345-6789-ABCD';
const channel = await channelFor(CODE, 'escrow');
const otherChannel = await channelFor(OTHER_CODE, 'escrow');
const walletSeed = (role: Role): string => hex(seed(`wallet/${role}`));
const RESEND_MS = 3000;
const RESEND_MAX_MS = 60_000;
const T0 = 1_700_000_000_000;

const errCode = (e: unknown): string => {
  const c = (e as { code?: unknown } | null)?.code;
  return typeof c === 'string' ? c : 'error';
};

// ── the scripted relay and the recorder ───────────────────────────────

type Ev = Record<string, unknown>;
type OutcomeJson = { to: Array<{ address: string; amountAtomic: string; bearsNetworkFee?: true }>; builder: Role; cosigner: Role; after?: string };
type Step = ({ kind: 'start'; resumed: boolean } | { kind: 'frame'; frame: string } | { kind: 'tick' } | { kind: 'reconnect' }
  | { kind: 'settle'; call: number; outcome: OutcomeJson } | { kind: 'funds' } | { kind: 'spendInfo' } | { kind: 'importSpendInfo'; info: string } | { kind: 'landed'; outcome: OutcomeJson })
  & { now: number; chain?: unknown };

const outcomeJson = (o: Outcome): OutcomeJson => ({
  to: o.to.map((p) => ({ address: p.address, amountAtomic: p.amountAtomic.toString(), ...(p.bearsNetworkFee === true ? { bearsNetworkFee: true as const } : {}) })),
  builder: o.builder,
  cosigner: o.cosigner,
  ...(o.after !== undefined ? { after: o.after } : {}),
});
const fundsJson = (f: Funds): unknown => ({
  balance: f.balance.toString(),
  unlocked: f.unlocked.toString(),
  incoming: f.incoming.map((i) => ({ txHash: i.txHash, amountAtomic: i.amountAtomic.toString(), confirmations: i.confirmations, unlocked: i.unlocked, height: i.height ?? null })),
  ...(f.chainHeight !== undefined ? { chainHeight: f.chainHeight } : {}),
  ...(f.outgoing !== undefined ? { outgoing: f.outgoing.map((o) => ({ txHash: o.txHash, height: o.height, spentAtomic: o.spentAtomic.toString(), ...(o.feeAtomic !== undefined ? { feeAtomic: o.feeAtomic.toString() } : {}) })) } : {}),
  ...(f.spendClaims !== undefined ? { spendClaims: f.spendClaims } : {}),
  ...(f.ownTxs !== undefined ? { ownTxs: f.ownTxs } : {}),
  ...(f.spendProofs !== undefined ? { spendProofs: f.spendProofs } : {}),
});

class Run {
  readonly steps: Record<Role, Array<{ step: Step; events: Ev[]; results: Ev[]; probe?: unknown }>> = { buyer: [], seller: [], mod: [] };
  private events: Record<Role, Ev[]> = { buyer: [], seller: [], mod: [] };
  private results: Record<Role, Ev[]> = { buyer: [], seller: [], mod: [] };
  readonly stores: Record<Role, PartyState | null> = { buyer: null, seller: null, mod: null };
  private inbox: Record<Role, unknown[]> = { buyer: [], seller: [], mod: [] };
  private waiter: Record<Role, ((v: unknown) => void) | null> = { buyer: null, seller: null, mod: null };
  private ticks: Partial<Record<Role, () => void>> = {};
  private reconnects: Partial<Record<Role, () => void>> = {};
  private generation: Record<Role, number> = { buyer: 0, seller: 0, mod: 0 };
  private calls: Record<Role, number> = { buyer: 0, seller: 0, mod: 0 };
  readonly parties: Partial<Record<Role, PartyHandle>> = {};
  /** Frames in flight: delivered by the script, in order. */
  pending: Array<{ to: Role; from: Role; frame: string; key: string }> = [];
  /** This trace's chain (null: a setup-only trace, whose steps carry none). */
  readonly ledger: StagingLedger | null;

  /** Saves recorded as the SHA-256 of the state text (a long trace whose states grow large): still byte for byte. */
  readonly hashSaves: boolean;

  constructor(readonly name: string, o: { chain?: boolean; hashSaves?: boolean } = {}) {
    this.ledger = o.chain === false ? null : new StagingLedger();
    this.hashSaves = o.hashSaves === true;
  }

  private rng(role: Role): void {
    rngLabel = `${this.name}/${role}`;
  }

  private async settle(): Promise<void> {
    for (let i = 0; i < 80; i++) await new Promise((r) => setImmediate(r));
  }

  /** The key a frame carries, read by opening it as one of its recipients (the script's own peek). */
  private async keyOf(frame: string, to: Role): Promise<string | null> {
    try {
      const o = await open(JSON.parse(frame), { me: ids[to], myRole: to, participants, trade: channel, guard: new ReplayGuard(channel) });
      return String((o.payload as { key?: unknown }).key);
    } catch {
      return null;
    }
  }

  private async record(role: Role, step: Step, act: () => void | Promise<void>): Promise<void> {
    now = step.now;
    if (this.ledger) step.chain = this.ledger.toJSON();
    this.rng(role);
    await act();
    await this.settle();
    rngLabel = null;
    // Frames sent by this party: queued for both other roles when it is their recipient.
    const evs = this.events[role].splice(0);
    for (const e of evs) {
      if (e.kind !== 'send') continue;
      for (const to of ROLES.filter((r) => r !== role)) {
        const key = await this.keyOf(e.frame as string, to);
        this.pending.push({ to, from: role, frame: e.frame as string, key: key ?? '(not-for-me)' });
      }
    }
    const p = this.parties[role];
    let probe: unknown;
    if (this.ledger && p) {
      let committed: Role | null = null;
      try {
        committed = p.committedBuilder!();
      } catch {
        committed = null;
      }
      probe = { release: p.currentRelease!(), committedBuilder: committed };
    }
    this.steps[role].push({ step, events: evs, results: this.results[role].splice(0), ...(probe !== undefined ? { probe } : {}) });
  }

  async start(role: Role, at = now): Promise<void> {
    const resumed = this.stores[role] !== null;
    const gen = ++this.generation[role];
    const ev = (e: Ev): void => {
      if (this.generation[role] === gen) this.events[role].push(e);
    };
    const res = (e: Ev): void => {
      if (this.generation[role] === gen) this.results[role].push(e);
    };
    this.inbox[role] = [];
    this.waiter[role] = null;
    await this.record(role, { kind: 'start', now: at, resumed }, () => {
      const transport = {
        send: (e: unknown) => ev({ kind: 'send', frame: JSON.stringify(e) }),
        next: () => {
          if (this.generation[role] !== gen) return new Promise<never>(() => undefined);
          const q = this.inbox[role];
          if (q.length > 0) return Promise.resolve(q.shift());
          return new Promise((resolve) => (this.waiter[role] = resolve));
        },
        onReconnect: (cb: () => void) => void (this.reconnects[role] = cb),
        close: () => ev({ kind: 'closed' }),
      };
      const party = runParty({
        role,
        trade: channel,
        me: ids[role],
        participants,
        transport,
        engine: engineFor(walletSeed(role), this.ledger ?? new StagingLedger()),
        daemonUri: 'http://127.0.0.1:1',
        password: `pw-${role}`,
        store: {
          load: async () => (this.stores[role] ? structuredClone(this.stores[role]) : null),
          save: async (s) => {
            this.stores[role] = structuredClone(s);
            const text = canonicalJson(s);
            ev(this.hashSaves ? { kind: 'save', sha256: createHash('sha256').update(text, 'utf8').digest('hex') } : { kind: 'save', state: text });
          },
        },
        resendMs: RESEND_MS,
        resendMaxMs: RESEND_MAX_MS,
        onIgnored: (reason) => ev({ kind: 'ignored', reason }),
      });
      this.ticks[role] = lastInterval ?? undefined;
      lastInterval = null;
      this.parties[role] = party;
      party.ready().then(
        (address) => res({ kind: 'ready', address }),
        (e: unknown) => res({ kind: 'ready-rejected', code: errCode(e) }),
      );
    });
    // The timer is registered once the saved state loaded: pick it up after the start settled.
    if (lastInterval) {
      this.ticks[role] = lastInterval;
      lastInterval = null;
    }
  }

  /** The results of a call into the party (settle, funds, ...), into this step's `results`. */
  private call<T>(role: Role, p: Promise<T>, ok: (v: T) => Ev, refused: (code: string, e: unknown) => Ev): void {
    const gen = this.generation[role];
    p.then(
      (v) => {
        if (this.generation[role] === gen) this.results[role].push(ok(v));
      },
      (e: unknown) => {
        if (this.generation[role] === gen) this.results[role].push(refused(errCode(e), e));
      },
    );
  }

  async settleOn(role: Role, o: Outcome, at = now): Promise<void> {
    const n = ++this.calls[role];
    await this.record(role, { kind: 'settle', now: at, call: n, outcome: outcomeJson(o) }, () =>
      this.call(role, this.parties[role]!.settle(o), (txHash) => ({ kind: 'settled', call: n, txHash }), (code, e) => ({ kind: 'settle-rejected', call: n, code, ...(code === 'bad-outcome' ? { message: (e as Error).message } : {}) })));
  }

  async funds(role: Role, at = now): Promise<void> {
    await this.record(role, { kind: 'funds', now: at }, () =>
      this.call(role, this.parties[role]!.funds(), (f) => ({ kind: 'funds', funds: fundsJson(f) }), (code) => ({ kind: 'funds-rejected', code })));
  }

  async spendInfo(role: Role, at = now): Promise<void> {
    await this.record(role, { kind: 'spendInfo', now: at }, () =>
      this.call(role, this.parties[role]!.spendInfo(), (hex) => ({ kind: 'spend-info', hex }), (code) => ({ kind: 'spend-info-rejected', code })));
  }

  async importSpendInfo(role: Role, info: string, at = now): Promise<void> {
    await this.record(role, { kind: 'importSpendInfo', now: at, info }, () =>
      this.call(role, this.parties[role]!.importSpendInfo(info), () => ({ kind: 'imported' }), (code) => ({ kind: 'import-rejected', code })));
  }

  async landed(role: Role, o: Outcome, at = now): Promise<void> {
    await this.record(role, { kind: 'landed', now: at, outcome: outcomeJson(o) }, () =>
      this.call(role, this.parties[role]!.landed!(o), (txHash) => ({ kind: 'landed', txHash }), (code) => ({ kind: 'landed-rejected', code })));
  }

  async frame(to: Role, frame: string, at = now): Promise<void> {
    await this.record(to, { kind: 'frame', now: at, frame }, () => {
      const raw = JSON.parse(frame);
      const w = this.waiter[to];
      this.waiter[to] = null;
      if (w) w(raw);
      else this.inbox[to].push(raw);
    });
  }

  async tick(role: Role, at = now): Promise<void> {
    await this.record(role, { kind: 'tick', now: at }, () => this.ticks[role]?.());
  }

  async reconnect(role: Role, at = now): Promise<void> {
    await this.record(role, { kind: 'reconnect', now: at }, () => this.reconnects[role]?.());
  }

  /** Delivers pending frames in order (those `keep` accepts; the others are dropped when `drop`), until none is left. */
  async deliver(keep: (p: Run['pending'][number]) => boolean = () => true, o: { drop?: boolean; max?: number } = {}): Promise<void> {
    let n = 0;
    for (;;) {
      const i = this.pending.findIndex(keep);
      if (i < 0 || (o.max !== undefined && n >= o.max)) break;
      const [p] = this.pending.splice(i, 1);
      n += 1;
      await this.frame(p!.to, p!.frame);
    }
    if (o.drop) this.pending = this.pending.filter((p) => keep(p));
  }

  dropWhere(pred: (p: Run['pending'][number]) => boolean): void {
    this.pending = this.pending.filter((p) => !pred(p));
  }

  out(o: { note: string }) {
    return {
      name: this.name,
      note: o.note,
      roles: Object.fromEntries(
        ROLES.filter((r) => this.steps[r].length > 0).map((r) => [r, { rng: `${this.name}/${r}`, walletSeed: walletSeed(r), ...(this.hashSaves ? { saves: 'sha256' } : {}), steps: this.steps[r] }]),
      ),
    };
  }
}

/** A frame sealed by the script (inputs only), from its own fixed stream. */
let craftN = 0;
async function craft(o: { from: Role | 'stranger-as-seller'; seq: number; type?: string; payload: Record<string, unknown>; to?: readonly Role[]; trade?: string }): Promise<string> {
  rngLabel = `craft/${craftN++}`;
  const from: Role = o.from === 'stranger-as-seller' ? 'seller' : o.from;
  const me = o.from === 'stranger-as-seller' ? { ...ids.stranger, signPublic: ids.seller.signPublic, boxPublic: ids.seller.boxPublic } : ids[from];
  const type = o.type ?? String(o.payload.key).split(':')[0]!;
  let env: Record<string, unknown>;
  if (o.from === 'stranger-as-seller') {
    // Sealed as the seller, then re-signed with the stranger's key (a frame the seller never signed).
    env = (await seal({ trade: o.trade ?? channel, from, seq: o.seq, type, payload: o.payload, to: o.to ?? ROLES.filter((r) => r !== from), me: ids.seller, participants })) as unknown as Record<string, unknown>;
    const { sig: _sig, ...rest } = env;
    const msg = new Uint8Array([...new TextEncoder().encode('x2f/envelope/v1\0'), ...new TextEncoder().encode(canonicalJson(rest))]);
    env = { ...rest, sig: hex(sodium.crypto_sign_detached(msg, ids.stranger.signSecret)) };
    void me;
  } else {
    env = (await seal({ trade: o.trade ?? channel, from, seq: o.seq, type, payload: o.payload, to: o.to ?? ROLES.filter((r) => r !== from), me: ids[from], participants })) as unknown as Record<string, unknown>;
  }
  rngLabel = null;
  return JSON.stringify(env);
}

const sentOf = (r: Run, role: Role, key: string): Record<string, unknown> => structuredClone(r.stores[role]!.sent[key]!) as Record<string, unknown>;
const seqOf = (r: Run, role: Role): number => r.stores[role]!.seq;

// ── traces ────────────────────────────────────────────────────────────

const traces: unknown[] = [];

{
  // Everyone honest, every frame delivered in order; then the ready-state resends and their answers.
  const r = new Run('honest', { chain: false });
  now = T0;
  for (const role of ROLES) await r.start(role);
  await r.importSpendInfo('mod', 'ab'.repeat(64)); // before setup ended: bad-state, nothing imported
  await r.deliver();
  now += RESEND_MS;
  for (const role of ROLES) await r.tick(role);
  await r.deliver();
  // A reconnect too soon after the last resend does nothing; a later one resends.
  await r.reconnect('buyer');
  now += RESEND_MS;
  await r.reconnect('buyer');
  await r.deliver();
  // The buyer's last frame, delivered again: a replay.
  const again = r.steps.seller.at(-1)!.step as { frame?: string };
  if (again.frame) await r.frame('seller', again.frame);
  // Ready resends stop after five.
  for (let i = 0; i < 7; i++) {
    now += RESEND_MAX_MS;
    await r.tick('mod');
  }
  r.dropWhere(() => true);
  traces.push(r.out({ note: 'all three honest, in order; ready; resends of msig.ready answered as duplicates; reconnect gating; a replay; the ready resend cap' }));
}

{
  // Frames lost: the seller's prepare never reaches the mod, the buyer's make never reaches the seller.
  // Timer ticks resend with backoff until setup completes; a mid-setup frame from the past is a duplicate.
  const r = new Run('lossy', { chain: false });
  now = T0;
  for (const role of ROLES) await r.start(role);
  r.dropWhere((p) => p.from === 'seller' && p.to === 'mod');
  await r.deliver();
  now += 1000;
  await r.tick('seller'); // too early: nothing resent
  now += RESEND_MS;
  await r.tick('seller'); // resends prepare (backoff doubles)
  r.dropWhere((p) => p.from === 'buyer' && p.to === 'seller' && p.key === 'msig.make:1');
  await r.deliver((p) => !(p.from === 'buyer' && p.to === 'seller' && p.key === 'msig.make:1'), { drop: true });
  now += RESEND_MS;
  await r.tick('buyer'); // too early for the buyer's backoff? (its own schedule)
  now += 2 * RESEND_MS;
  await r.tick('buyer');
  await r.deliver();
  for (let i = 0; i < 4; i++) {
    now += RESEND_MAX_MS;
    for (const role of ROLES) await r.tick(role);
    await r.deliver();
  }
  traces.push(r.out({ note: 'lost frames recovered by timer resends with exponential backoff' }));
}

{
  // A restart mid-setup: the buyer resumes from its saved state (wallet session included) and finishes.
  const r = new Run('resume', { chain: false });
  now = T0;
  for (const role of ROLES) await r.start(role);
  await r.deliver((p) => p.key === 'msig.prepare:0', { drop: false });
  // The buyer has sent msig.make:1; it restarts before reading anything else.
  now += 500;
  await r.start('buyer');
  await r.deliver();
  now += RESEND_MS;
  await r.start('seller'); // a restart after ready: resumes, resends and is ready again
  await r.deliver();
  traces.push(r.out({ note: 'buyer restarts mid-setup from its saved state; seller restarts after ready' }));
}

{
  // The seller's msig.make to the buyer echoes another mod prepare than the one the buyer got.
  const r = new Run('equivocation-echo', { chain: false });
  now = T0;
  for (const role of ROLES) await r.start(role);
  await r.deliver((p) => p.key === 'msig.prepare:0', { drop: false });
  r.dropWhere((p) => p.from === 'seller' && p.to === 'buyer');
  const make = sentOf(r, 'seller', 'msig.make:1');
  (make.echo as Record<string, string>).mod = '00'.repeat(32);
  await r.frame('buyer', await craft({ from: 'seller', seq: seqOf(r, 'seller') + 1, payload: { key: 'msig.make:1', ...make } }));
  // Dead: nothing more is read.
  await r.deliver((p) => p.to === 'buyer');
  traces.push(r.out({ note: 'a peer whose echo names another third-party message: equivocation, fatal' }));
}

{
  // The seller's msig.make to the buyer echoes another buyer prepare than the one the buyer sent.
  const r = new Run('equivocation-mine', { chain: false });
  now = T0;
  for (const role of ROLES) await r.start(role);
  await r.deliver((p) => p.key === 'msig.prepare:0', { drop: false });
  r.dropWhere((p) => p.from === 'seller' && p.to === 'buyer');
  const make = sentOf(r, 'seller', 'msig.make:1');
  (make.echo as Record<string, string>).buyer = 'ff'.repeat(32);
  await r.frame('buyer', await craft({ from: 'seller', seq: seqOf(r, 'seller') + 1, payload: { key: 'msig.make:1', ...make } }));
  await r.deliver((p) => p.to === 'buyer');
  traces.push(r.out({ note: 'a peer whose echo names another message from this party: equivocation, fatal' }));
}

{
  // The seller's msig.addr names another last round (prev) than the buyer's: it finished setup elsewhere.
  const r = new Run('addr-prev', { chain: false });
  now = T0;
  for (const role of ROLES) await r.start(role);
  await r.deliver((p) => !(p.from === 'seller' && p.to === 'buyer' && p.key === 'msig.addr:0'));
  r.dropWhere((p) => p.from === 'seller' && p.to === 'buyer');
  const addr = sentOf(r, 'seller', 'msig.addr:0');
  addr.prev = 'msig.make:1';
  await r.frame('buyer', await craft({ from: 'seller', seq: seqOf(r, 'seller') + 1, payload: { key: 'msig.addr:0', ...addr } }));
  traces.push(r.out({ note: 'a peer msig.addr whose prev is another round than this party\'s last: equivocation, fatal' }));
}

{
  // The seller sends the buyer a second, different msig.prepare: two versions, fatal before setup ends.
  const r = new Run('two-versions', { chain: false });
  now = T0;
  for (const role of ROLES) await r.start(role);
  await r.deliver((p) => p.to === 'buyer' && p.from === 'seller');
  await r.frame('buyer', await craft({ from: 'seller', seq: 9, payload: { key: 'msig.prepare:0', hex: 'StagingMsigR1' + 'ab'.repeat(32) } }));
  traces.push(r.out({ note: 'a second, different copy of a setup message from the same peer: equivocation, fatal' }));
}

{
  // The seller reports another escrow address (its msig.addr, otherwise well formed): fatal address-mismatch.
  const r = new Run('address-mismatch', { chain: false });
  now = T0;
  for (const role of ROLES) await r.start(role);
  await r.deliver((p) => !(p.from === 'seller' && p.to === 'buyer' && p.key === 'msig.addr:0'));
  r.dropWhere((p) => p.from === 'seller' && p.to === 'buyer');
  const addr = sentOf(r, 'seller', 'msig.addr:0');
  addr.address = '4' + 'A'.repeat(94);
  await r.frame('buyer', await craft({ from: 'seller', seq: seqOf(r, 'seller') + 1, payload: { key: 'msig.addr:0', ...addr } }));
  traces.push(r.out({ note: 'a peer msig.addr with another address: address-mismatch, fatal, before msig.ready is sent' }));
}

{
  // The seller confirms another address (msig.ready): the buyer's ready() fails, the party lives on.
  const r = new Run('ready-mismatch', { chain: false });
  now = T0;
  for (const role of ROLES) await r.start(role);
  await r.deliver((p) => !(p.from === 'seller' && p.to === 'buyer' && p.key === 'msig.ready:0'));
  r.dropWhere((p) => p.from === 'seller' && p.to === 'buyer');
  await r.frame('buyer', await craft({ from: 'seller', seq: seqOf(r, 'seller') + 1, payload: { key: 'msig.ready:0', address: '4' + 'B'.repeat(94) } }));
  now += RESEND_MS;
  await r.tick('buyer');
  await r.frame('buyer', await craft({ from: 'seller', seq: seqOf(r, 'seller') + 2, payload: { key: 'msig.ready:0', address: r.stores.seller!.address! } }));
  traces.push(r.out({ note: 'a peer confirms another address: ready() rejects (address-mismatch), the party stays up; a later honest copy is a duplicate' }));
}

{
  // A seller whose round-1 message names the buyer's own signer key: the buyer's wallet refuses to make
  // the multisig (bad-multisig), so the party stops with bad-state before anything else is sent.
  const r = new Run('bad-multisig', { chain: false });
  now = T0;
  for (const role of ROLES) await r.start(role);
  await r.deliver((p) => p.to === 'buyer' && p.from === 'mod');
  const own = (r.stores.buyer!.sent['msig.prepare:0'] as { hex: string }).hex;
  await r.frame('buyer', await craft({ from: 'seller', seq: 1, payload: { key: 'msig.prepare:0', hex: own } }));
  traces.push(r.out({ note: 'a peer round-1 message with a signer key already taken: multisig refused (bad-state), fatal' }));
}

{
  // Everything a buyer ignores, and why: foreign frames, the schema of every key, spend and release keys
  // before any release, replays, and setup messages after setup.
  const r = new Run('ignored', { chain: false });
  now = T0;
  await r.start('buyer');
  const e = (s: string) => s.repeat(32);
  let sseq = 100;
  let mseq = 100;
  const S = (payload: Record<string, unknown>, type?: string) => craft({ from: 'seller', seq: ++sseq, payload, ...(type ? { type } : {}) });
  const M = (payload: Record<string, unknown>, to?: Role[]) => craft({ from: 'mod', seq: ++mseq, payload, ...(to ? { to } : {}) });
  const echo = { buyer: e('01'), mod: e('02') };
  const frames: string[] = [
    await craft({ from: 'seller', seq: 1, payload: { key: 'msig.prepare:0', hex: 'x' }, trade: otherChannel }),
    await craft({ from: 'stranger-as-seller', seq: 2, payload: { key: 'msig.prepare:0', hex: 'x' } }),
    await craft({ from: 'seller', seq: 3, payload: { key: 'msig.prepare:0', hex: 'x' }, to: ['mod'] }),
    await S({ key: 'msig.prepare:0', hex: 'x' }, 'msig.make'),
    await S({ key: 'msig.unknown:0', hex: 'x' }),
    await S({ hex: 'x' }, 'msig.prepare'),
    await S({ key: 'msig.prepare:0', hex: 'x', extra: 'y' }),
    await S({ key: 'msig.prepare:0', hex: 7 }),
    await S({ key: 'msig.prepare:0', hex: 7n }),
    await S({ key: 'msig.prepare:0' }),
    await S({ key: 'msig.make:1', hex: 'x' }),
    await S({ key: 'msig.make:1', hex: 'x', echo: { buyer: e('01') } }),
    await S({ key: 'msig.make:1', hex: 'x', echo: { buyer: e('01'), seller: e('02') } }),
    await S({ key: 'msig.make:1', hex: 'x', echo: { buyer: e('01'), mod: 3 } }),
    await S({ key: 'msig.make:1', hex: 'x', echo: { buyer: e('01'), mod: e('02'), seller: 'z' } }),
    await S({ key: 'msig.make:1', hex: 'x', echo: [] }),
    await S({ key: 'msig.kex:1', hex: 'x', echo }),
    await S({ key: 'msig.kex:13', hex: 'x', echo }),
    await S({ key: 'msig.kex:123', hex: 'x', echo }),
    await S({ key: 'msig.kex:2', hex: 'x', echo, more: 'y' }),
    await S({ key: 'msig.kex:05', hex: 'kex-05', echo }),
    await S({ key: 'msig.addr:0', address: 'x', echo }),
    await S({ key: 'msig.addr:0', address: 'x', prev: 1, echo }),
    await S({ key: 'msig.ready:0', address: 'x', echo }),
    await S({ key: 'msig.ready:0', address: 5 }),
    await S({ key: 'msig.ready:0' }),
    await S({ key: 'spend.info:0', hex: 'ab', txHash: e('0a'), txKey: '' }),
    await S({ key: 'spend.info:0', hex: 'ab', txHash: 'zz', txKey: '' }),
    await S({ key: 'spend.claim:0' }),
    await S({ key: 'spend.ack:0' }),
    await M({ key: 'spend.ack:0' }),
    await M({ key: 'spend.claim:0' }),
    await S({ key: 'state.export:0123456789abcdef.1', hex: 'ab' }),
    await S({ key: 'release.txset:0123456789abcdef.20', txSet: 'ab' }),
    await S({ key: 'release.txset:0123456789abcdef.21', txSet: 'ab' }),
    await S({ key: 'release.done:0123456789abcdef.0', txHash: 'ab' }),
    await S({ key: 'release.done:0123456789abcdef.1', txHash: 'ab' }),
    await S({ key: 'release.done:0123456789ABCDEF.0', txHash: 'ab' }),
    await S({ key: 'state.export:0123456789abcdef.1', hex: 'ab' }, 'release.txset'),
    await S({ key: 'msig.prepare:0', hex: 'StagingMsigR1' + e('cd') }),
    await craft({ from: 'seller', seq: 50, payload: { key: 'msig.prepare:0', hex: 'StagingMsigR1' + e('cd') } }),
    await S({ key: 'msig.prepare:0', hex: 'StagingMsigR1' + e('cd') }),
    await M({ key: 'msig.prepare:0', hex: 'StagingMsigR1' + e('ef') }, ['buyer']),
    JSON.stringify({ v: 1 }),
    JSON.stringify([1, 2, 3]),
  ];
  for (const f of frames) await r.frame('buyer', f);
  traces.push(r.out({ note: 'the verdict for every refused or ignored frame before setup ends (the buyer alone, peers scripted)' }));
}

{
  // After setup: setup messages are answered by resetting the resend counters, never re-run; READY still counts.
  const r = new Run('after-ready', { chain: false });
  now = T0;
  for (const role of ROLES) await r.start(role);
  await r.deliver();
  const prep = sentOf(r, 'seller', 'msig.prepare:0');
  await r.frame('buyer', await craft({ from: 'seller', seq: seqOf(r, 'seller') + 1, payload: { key: 'msig.prepare:0', ...prep } }));
  await r.frame('buyer', await craft({ from: 'seller', seq: seqOf(r, 'seller') + 2, payload: { key: 'msig.prepare:0', hex: 'StagingMsigR1' + '99'.repeat(32) } }));
  await r.frame('buyer', await craft({ from: 'seller', seq: seqOf(r, 'seller') + 3, payload: { key: 'msig.ready:0', address: '4' + 'C'.repeat(94) } }));
  now += 1;
  await r.tick('buyer');
  traces.push(r.out({ note: 'setup messages after this party checked the addresses: setup-after-ready, never fatal' }));
}

// ── release traces (settlement over the staging ledger) ───────────────

const addrOf = (label: string): string => {
  let out = '4';
  for (let c = 0; out.length < 95; c++) {
    for (const b of h('x2f:android-party-vectors:address:v1', label, String(c))) {
      if (out.length >= 95) break;
      out += ALPHABET[b % 58];
    }
  }
  return out;
};
const BUYER_PAYOUT = addrOf('buyer-payout');
const SELLER_REFUND = addrOf('seller-refund');
const FEE_WALLET = addrOf('fee-wallet');
const PAYROLL = addrOf('payroll');
const FUNDED = 1_010_000_000_000n;
const LATE = 3_000_000_000n;
const pay = (address: string, amountAtomic: bigint, bears = false): Payout => ({ address, amountAtomic, ...(bears ? { bearsNetworkFee: true } : {}) });
/** A completed trade: the buyer, the X2F fee and payroll outputs bear the network fee. */
const RELEASE: Outcome = { kind: 'release', to: [pay(BUYER_PAYOUT, 1_000_000_000_000n, true), pay(FEE_WALLET, 5_000_000_000n, true), pay(PAYROLL, 5_000_000_000n, true)], builder: 'seller', cosigner: 'buyer' };
/** A ruling for the seller (a full reversal), built by the moderator and co-signed by the buyer. */
const RULING_SELLER: Outcome = { kind: 'release', to: [pay(SELLER_REFUND, FUNDED)], builder: 'mod', cosigner: 'buyer' };
/** A mutual cancel: the buyer builds, the seller co-signs. */
const MUTUAL: Outcome = { kind: 'release', to: [pay(SELLER_REFUND, FUNDED)], builder: 'buyer', cosigner: 'seller' };

/** All three set up, the escrow funded and unlocked. */
async function setUpFunded(r: Run, amount = FUNDED): Promise<void> {
  now = T0;
  for (const role of ROLES) await r.start(role);
  await r.deliver();
  r.ledger!.fund(amount);
  r.ledger!.mine(UNLOCK_BLOCKS);
  now += 1000;
}

const releaseTagOf = (o: Outcome): string => releaseTag(o);
const txOf = (r: Run, role: Role): string => r.stores[role]!.release!.txHash!;

{
  // A release by agreement: the seller builds, the buyer co-signs and broadcasts, the seller checks it on
  // its own chain view; both then send their post-release info to the moderator (one forged first).
  const r = new Run('release-agreement');
  await setUpFunded(r);
  await r.settleOn('mod', RELEASE); // not the moderator's release: null at once
  await r.settleOn('seller', RELEASE);
  await r.funds('seller');
  await r.spendInfo('seller'); // before its release is done: bad-state
  await r.settleOn('buyer', RELEASE);
  await r.deliver();
  await r.funds('buyer');
  await r.landed('seller', RELEASE); // DONE in the pool only: not landed
  r.ledger!.mine(1);
  now += RESEND_MS;
  await r.tick('seller');
  await r.landed('seller', RELEASE);
  await r.tick('buyer');
  // A forged spend.info from the buyer (its own key, garbage info) reaches the mod first.
  r.dropWhere((p) => p.from === 'buyer' && p.to === 'mod');
  await r.frame('mod', await craft({ from: 'buyer', seq: seqOf(r, 'buyer') + 1, payload: { key: 'spend.info:0', hex: 'abcd', txHash: txOf(r, 'buyer'), txKey: '' }, to: ['mod'] }));
  now += RESEND_MS;
  await r.tick('seller');
  await r.deliver();
  now += 2 * RESEND_MS;
  await r.tick('buyer'); // resend: a replayed seq at the mod
  await r.deliver();
  now += 4 * RESEND_MS;
  await r.tick('buyer'); // within SPEND_IMPORT_RETRY_MS of the forged one: throttled
  await r.deliver();
  now += 30_000;
  await r.tick('buyer'); // imported and acked
  await r.deliver();
  await r.funds('mod');
  await r.spendInfo('buyer');
  await r.importSpendInfo('mod', 'zz');
  await r.importSpendInfo('mod', 'ab'.repeat(64));
  await r.settleOn('seller', RELEASE); // again after done: resolves at once
  await r.settleOn('buyer', MUTUAL); // another outcome after a done release: refused
  for (let i = 0; i < 3; i++) {
    now += RESEND_MAX_MS;
    for (const role of ROLES) await r.tick(role);
    await r.deliver();
  }
  traces.push(r.out({ note: 'release by agreement (seller builds, buyer co-signs); DONE checked on the chain; spend.info to the moderator (a forged one refused, throttled, then imported and acked); funds / landed / spendInfo / importSpendInfo' }));
}

{
  // A ruling for the seller: the moderator builds, the buyer co-signs (no payout of its own).
  const r = new Run('release-ruling');
  await setUpFunded(r);
  await r.settleOn('seller', RULING_SELLER); // a ruling the seller takes no part in: null
  await r.settleOn('buyer', RULING_SELLER);
  await r.deliver();
  now += RESEND_MS;
  await r.tick('buyer'); // its export, resent (the mod has no release yet: not-current-release there)
  await r.settleOn('mod', RULING_SELLER);
  await r.deliver();
  r.ledger!.mine(1);
  now += RESEND_MS;
  await r.tick('mod');
  await r.tick('buyer'); // a release the mod co-signed: no spend.info owed
  await r.deliver();
  await r.funds('mod');
  await r.landed('mod', RULING_SELLER);
  traces.push(r.out({ note: 'a ruling-driven release: the moderator builds, the buyer co-signs; the moderator\'s own tx in funds().ownTxs' }));
}

{
  // Equivocation and replay inside a release, and a set paying another address.
  const r = new Run('release-equivocation');
  await setUpFunded(r);
  await r.settleOn('seller', RELEASE);
  await r.settleOn('buyer', RELEASE);
  // The seller's export reaches the buyer; the buyer's export reaches the seller, who builds.
  await r.deliver((p) => p.key.startsWith('state.export:'));
  const tag = releaseTagOf(RELEASE);
  // The buyer gets no honest set: one whose first payout goes elsewhere, sealed by the seller's key.
  r.dropWhere((p) => p.from === 'seller' && p.to === 'buyer');
  const honest = sentOf(r, 'seller', `release.txset:${tag}.1`) as { txSet: string };
  const set = JSON.parse(Buffer.from(honest.txSet, 'hex').toString('utf8')) as StagingSet;
  set.outputs[0]!.address = addrOf('thief');
  let sseq = seqOf(r, 'seller');
  const S = (payload: Record<string, unknown>) => craft({ from: 'seller', seq: ++sseq, payload, to: ['buyer'] });
  const exp1 = sentOf(r, 'seller', `state.export:${tag}.1`);
  await r.frame('buyer', await S({ key: `state.export:${tag}.1`, hex: 'ff'.repeat(64) })); // a second, different export: duplicate
  const replay = await S({ key: `state.export:${tag}.1`, ...exp1 });
  await r.frame('buyer', replay); // the same again: duplicate
  await r.frame('buyer', replay); // the same frame again: replay
  await r.frame('buyer', await S({ key: `release.txset:0123456789abcdef.1`, txSet: honest.txSet })); // another outcome
  await r.frame('buyer', await S({ key: `release.done:${tag}.0`, txHash: '11'.repeat(32) })); // DONE from the builder
  await r.frame('buyer', await craft({ from: 'mod', seq: 900, payload: { key: `state.export:${tag}.1`, hex: 'ee'.repeat(64) }, to: ['buyer'] })); // not the counterpart
  await r.frame('buyer', await S({ key: `release.txset:${tag}.1`, txSet: utf8Hex(canonicalJson(set)) })); // pays a thief: refused, next attempt
  // The seller's next frames reuse the seqs its key was made to sign above (replays at the buyer) until its
  // seq passes them; the buyer's attempt-2 export moves the seller to attempt 2, and the release completes.
  for (let i = 0; i < 4; i++) {
    now += RESEND_MS;
    await r.tick('buyer');
    await r.tick('seller');
    await r.deliver();
  }
  r.ledger!.mine(1);
  now += RESEND_MS;
  await r.tick('seller');
  await r.deliver();
  traces.push(r.out({ note: 'inside a release: a second export (duplicate, not fatal), a replayed frame, another outcome\'s keys, a DONE from the builder, a non-counterpart; a set paying another address is refused (payout-mismatch) and both move to attempt 2' }));
}

{
  // Crash and resume mid-release: the builder after building, the co-signer after signing (broadcast refused).
  const r = new Run('release-resume');
  await setUpFunded(r);
  await r.settleOn('seller', RELEASE);
  await r.settleOn('buyer', RELEASE);
  await r.deliver((p) => p.to === 'seller');
  // The seller built and saved its set; it restarts before any of it reaches the buyer.
  r.dropWhere((p) => p.from === 'seller');
  now += 500;
  await r.start('seller');
  await r.settleOn('seller', RELEASE);
  r.ledger!.refuseSubmit = true;
  await r.deliver(); // the buyer signs (saved), the broadcast is refused: it waits
  now += RESEND_MS;
  await r.tick('buyer');
  r.ledger!.refuseSubmit = false;
  now += 500;
  await r.start('buyer'); // resumes signed: the same tx, never another
  await r.settleOn('buyer', RELEASE);
  await r.deliver();
  r.ledger!.mine(1);
  now += RESEND_MS;
  await r.tick('seller');
  await r.deliver();
  now += 500;
  await r.start('seller'); // after done
  await r.settleOn('seller', RELEASE);
  await r.deliver();
  traces.push(r.out({ note: 'restarts mid-release: the builder after its set was saved (resent, never rebuilt), the co-signer after signing (resubmitted, never re-signed), the builder after done' }));
}

{
  // Another tx empties the escrow before the co-signer's broadcast: superseded, settled-elsewhere.
  const r = new Run('release-superseded');
  await setUpFunded(r);
  await r.settleOn('seller', RELEASE);
  await r.settleOn('buyer', RELEASE);
  r.ledger!.refuseSubmit = true;
  await r.deliver();
  r.ledger!.refuseSubmit = false;
  r.ledger!.foreignSpend(addrOf('elsewhere'));
  now += RESEND_MS;
  await r.tick('buyer');
  await r.tick('seller');
  await r.settleOn('seller', MUTUAL); // committed to its built set: refused
  await r.funds('buyer');
  await r.funds('mod');
  traces.push(r.out({ note: 'the escrow emptied by a foreign tx before the co-signer broadcast: superseded (settled-elsewhere); the committed builder refuses another outcome' }));
}

{
  // A co-signer's DONE naming a tx that did spend the escrow in a block, but not the builder's set (its tx
  // key does not fit): the builder never takes it as done, whatever the co-signer says.
  const r = new Run('release-done-forged');
  await setUpFunded(r);
  await r.settleOn('seller', RELEASE);
  await r.settleOn('buyer', RELEASE);
  r.ledger!.refuseSubmit = true; // the buyer signs but cannot broadcast
  await r.deliver();
  r.ledger!.refuseSubmit = false;
  r.dropWhere(() => true);
  r.ledger!.foreignSpend(addrOf('elsewhere'));
  const foreign = r.ledger!.txs[r.ledger!.txs.length - 1]!.txHash;
  const tag = releaseTagOf(RELEASE);
  await r.frame('seller', await craft({ from: 'buyer', seq: seqOf(r, 'buyer') + 1, payload: { key: `release.done:${tag}.0`, txHash: foreign }, to: ['seller'] }));
  await r.landed('seller', RELEASE);
  now += RESEND_MS;
  await r.tick('seller');
  await r.landed('seller', RELEASE);
  await r.funds('seller');
  traces.push(r.out({ note: 'a DONE naming a foreign tx that spent the escrow in a block: the builder\'s tx key does not fit it, so it is never taken as done' }));
}

{
  // Outcome switches and refusals before anything is committed.
  const r = new Run('release-switch');
  await setUpFunded(r);
  await r.settleOn('seller', { ...RELEASE, to: [] });
  await r.settleOn('seller', { ...RELEASE, cosigner: 'seller' });
  await r.settleOn('seller', { ...RELEASE, after: '11'.repeat(32) });
  await r.settleOn('seller', RELEASE);
  await r.settleOn('seller', MUTUAL); // replaces RELEASE (nothing committed): RELEASE's settle rejects
  await r.settleOn('buyer', MUTUAL);
  await r.deliver();
  r.ledger!.mine(1);
  now += RESEND_MS;
  await r.tick('buyer');
  await r.settleOn('seller', RELEASE); // after signing MUTUAL: refused
  await r.settleOn('buyer', { kind: 'release', to: [pay(SELLER_REFUND, LATE)], builder: 'mod', cosigner: 'buyer', after: txOf(r, 'seller') }); // a later release with nothing left: waits
  await r.deliver();
  traces.push(r.out({ note: 'settle() refusals (bad shapes, a first release naming after), a switch before commitment (the earlier settle rejects), a refused switch after signing' }));
}

{
  // A payout too small to bear its fee share: unbuildable, given up at once.
  const r = new Run('release-unbuildable');
  await setUpFunded(r);
  const o: Outcome = { kind: 'release', to: [pay(BUYER_PAYOUT, 1_000_000n, true), pay(SELLER_REFUND, FUNDED - 1_000_000n)], builder: 'seller', cosigner: 'buyer' };
  await r.settleOn('seller', o);
  await r.settleOn('buyer', o);
  await r.deliver();
  now += RESEND_MS;
  await r.tick('seller');
  await r.settleOn('seller', MUTUAL);
  traces.push(r.out({ note: 'a set wallet2 cannot build (a fee bearer below its share): unbuildable, the party stays up' }));
}

{
  // The daemon is down for a while: every step waits (daemon-unavailable), nothing is lost.
  const r = new Run('release-daemon-down');
  await setUpFunded(r);
  r.ledger!.down = true;
  await r.settleOn('seller', RELEASE);
  await r.settleOn('buyer', RELEASE);
  await r.funds('buyer');
  now += RESEND_MS;
  await r.tick('seller');
  r.ledger!.down = false;
  now += RESEND_MS;
  await r.tick('seller');
  await r.tick('buyer');
  await r.deliver((p) => p.to === 'seller');
  r.ledger!.down = true;
  await r.deliver();
  now += RESEND_MS;
  await r.tick('buyer');
  r.ledger!.down = false;
  now += RESEND_MS;
  await r.tick('buyer');
  await r.deliver();
  r.ledger!.mine(1);
  now += RESEND_MS;
  await r.tick('seller');
  traces.push(r.out({ note: 'a daemon that does not answer: daemon-unavailable, retried on the next tick, never fatal' }));
}

{
  // Late funds: after the release by agreement, more coins arrive; the moderator builds a later release
  // of the rest (after = the first tx), co-signed by the seller.
  const r = new Run('release-later');
  await setUpFunded(r);
  await r.settleOn('seller', RELEASE);
  await r.settleOn('buyer', RELEASE);
  await r.settleOn('seller', { kind: 'release', to: [pay(SELLER_REFUND, LATE)], builder: 'mod', cosigner: 'seller', after: '33'.repeat(32) }); // a first release is under way: refused
  await r.deliver();
  r.ledger!.mine(1);
  now += RESEND_MS;
  for (const role of ROLES) await r.tick(role);
  await r.deliver();
  now += RESEND_MS;
  for (const role of ROLES) await r.tick(role);
  await r.deliver();
  const first = txOf(r, 'seller');
  r.ledger!.fund(LATE);
  r.ledger!.mine(UNLOCK_BLOCKS);
  now += 1000;
  const later: Outcome = { kind: 'release', to: [pay(SELLER_REFUND, LATE)], builder: 'mod', cosigner: 'seller', after: first };
  await r.settleOn('seller', { ...later, after: '22'.repeat(32) }); // not its latest: refused
  await r.settleOn('mod', later);
  await r.settleOn('seller', later);
  await r.deliver();
  r.ledger!.mine(1);
  now += RESEND_MS;
  await r.tick('mod');
  await r.tick('seller');
  await r.deliver();
  await r.funds('mod');
  await r.settleOn('seller', RELEASE); // an earlier release's outcome: refused
  await r.settleOn('mod', later); // the same later release again, done: resolves at once
  await r.settleOn('mod', { ...later, to: [pay(SELLER_REFUND, LATE + 1n)] }); // a builder's later release after another than its own latest tx: refused
  await r.settleOn('mod', { ...later, to: [pay(SELLER_REFUND, LATE + 2n)], after: txOf(r, 'mod') }); // after its own latest: waits for funds
  traces.push(r.out({ note: 'a later release (late funds): moderator-built, after = the first tx, co-signed by the seller; the history kept; later-release refusals (a first release under way, an earlier outcome, a builder naming another tx than its latest)' }));
}

{
  // The later-release cap: after MAX_LATER_RELEASES (10) later releases, no further one is taken.
  const r = new Run('release-later-cap', { hashSaves: true });
  await setUpFunded(r, LATE);
  const first: Outcome = { kind: 'release', to: [pay(SELLER_REFUND, LATE)], builder: 'buyer', cosigner: 'seller' };
  await r.settleOn('buyer', first);
  await r.settleOn('seller', first);
  await r.deliver();
  r.ledger!.mine(1);
  now += RESEND_MS;
  for (const role of ['buyer', 'seller'] as const) await r.tick(role);
  await r.deliver();
  let after = txOf(r, 'seller');
  for (let i = 1; i <= 11; i++) {
    r.ledger!.fund(LATE + BigInt(i));
    r.ledger!.mine(UNLOCK_BLOCKS);
    now += 1000;
    const o: Outcome = { kind: 'release', to: [pay(SELLER_REFUND, LATE + BigInt(i))], builder: 'mod', cosigner: 'seller', after };
    await r.settleOn('seller', o);
    if (i === 11) break; // the eleventh is refused at once
    await r.settleOn('mod', o);
    await r.deliver();
    r.ledger!.mine(1);
    now += RESEND_MS;
    await r.tick('mod');
    await r.tick('seller');
    await r.deliver();
    after = txOf(r, 'seller');
  }
  traces.push(r.out({ note: 'ten later releases after a mutual one, each moderator-built after the previous tx; the eleventh is refused (the later-release cap)' }));
}

// ── the staging engine on its own ─────────────────────────────────────

const staging = await (async () => {
  const stagingLedger = new StagingLedger();
  const s = Object.fromEntries(ROLES.map((r) => [r, new StagingMultisigSession(walletSeed(r), stagingLedger)])) as Record<Role, StagingMultisigSession>;
  const out: Record<string, unknown> = { seeds: Object.fromEntries(ROLES.map((r) => [r, walletSeed(r)])) };
  const r1 = Object.fromEntries(await Promise.all(ROLES.map(async (r) => [r, await s[r].prepare()]))) as Record<Role, string>;
  const others = (r: Role, m: Record<Role, string>) => ROLES.filter((x) => x !== r).map((x) => m[x]);
  const r2 = Object.fromEntries(await Promise.all(ROLES.map(async (r) => [r, await s[r].make(others(r, r1))]))) as Record<Role, string>;
  const saved1 = await s.buyer.save();
  const x1 = Object.fromEntries(await Promise.all(ROLES.map(async (r) => [r, await s[r].exchange(others(r, r2))]))) as Record<Role, { hex: string }>;
  const r3 = Object.fromEntries(ROLES.map((r) => [r, x1[r].hex])) as Record<Role, string>;
  const x2 = Object.fromEntries(await Promise.all(ROLES.map(async (r) => [r, await s[r].exchange(others(r, r3))])));
  const addr = Object.fromEntries(await Promise.all(ROLES.map(async (r) => [r, await s[r].address()])));
  const savedReady = await s.buyer.save();
  const refusals: Array<{ case: string; code: string }> = [];
  const tryCase = async (name: string, f: () => Promise<unknown>) => {
    try {
      await f();
      refusals.push({ case: name, code: 'ok' });
    } catch (e) {
      refusals.push({ case: name, code: errCode(e) });
    }
  };
  const fresh = () => new StagingMultisigSession(walletSeed('buyer'), stagingLedger);
  await tryCase('make-one-peer', () => fresh().make([r1.seller]));
  await tryCase('make-not-round1', () => fresh().make([r1.seller, r2.mod]));
  await tryCase('make-own-key', () => fresh().make([r1.seller, r1.buyer]));
  await tryCase('make-same-peer-twice', () => fresh().make([r1.seller, r1.seller]));
  await tryCase('make-uppercase', () => fresh().make([r1.seller, r1.mod.toUpperCase().replace('STAGINGMSIGR1', 'StagingMsigR1')]));
  await tryCase('address-before-ready', () => fresh().address());
  await tryCase('exchange-before-make', () => fresh().exchange([r2.seller, r2.mod]));
  await tryCase('make-twice', async () => {
    const f = fresh();
    await f.make([r1.seller, r1.mod]);
    await f.make([r1.seller, r1.mod]);
  });
  await tryCase('exchange-wrong-round', async () => {
    const f = fresh();
    await f.make([r1.seller, r1.mod]);
    await f.exchange([r3.seller, r3.mod]);
  });
  await tryCase('exchange-unknown-signer', async () => {
    const f = fresh();
    await f.make([r1.seller, r1.mod]);
    await f.exchange([r2.seller, 'StagingMsigR2' + '77'.repeat(64)]);
  });
  await tryCase('exchange-own-message', async () => {
    const f = fresh();
    await f.make([r1.seller, r1.mod]);
    await f.exchange([r2.seller, r2.buyer]);
  });
  await tryCase('resume-bad-keys', async () => StagingMultisigSession.resume({ v: 1, keys: 'AAAA', cache: '' }, stagingLedger));
  await tryCase('resume-bad-cache', async () => StagingMultisigSession.resume({ v: 1, keys: saved1.keys, cache: Buffer.from('1||').toString('base64') }, stagingLedger));
  const signersOf = (saved: SavedSession): string => Buffer.from(saved.cache, 'base64').toString('utf8').split('|')[1]!;
  await tryCase('resume-wrong-address', async () => StagingMultisigSession.resume({ v: 1, keys: saved1.keys, cache: Buffer.from(`3|${signersOf(saved1)}|4xyz|0|`).toString('base64') }, stagingLedger));
  await tryCase('resume-address-before-ready', async () => StagingMultisigSession.resume({ v: 1, keys: saved1.keys, cache: Buffer.from(`2|${signersOf(saved1)}|4xyz|0|`).toString('base64') }, stagingLedger));
  await tryCase('resume-ok', async () => StagingMultisigSession.resume(saved1, stagingLedger));
  await tryCase('resume-three-part-cache', async () => StagingMultisigSession.resume({ v: 1, keys: saved1.keys, cache: Buffer.from(`1|${signersOf(saved1)}|`).toString('base64') }, stagingLedger));
  await tryCase('resume-exports-before-ready', async () => StagingMultisigSession.resume({ v: 1, keys: saved1.keys, cache: Buffer.from(`1|${signersOf(saved1)}||1|`).toString('base64') }, stagingLedger));
  // Settlement refusals (the ledger holds one unlocked deposit; s.* are finished 2-of-3 wallets).
  stagingLedger.fund(1_000_000_000_000n);
  stagingLedger.mine(10);
  const pay = [{ address: '4' + 'P'.repeat(94), amountAtomic: 1_000_000_000_000n }];
  await tryCase('export-before-ready', () => fresh().exportState());
  await tryCase('import-garbage', () => s.buyer.importState(['ab']));
  await tryCase('import-own', async () => s.buyer.importState([await s.buyer.exportState()]));
  await tryCase('build-without-import', () => s.seller.buildRelease(pay));
  await tryCase('build-bad-payouts', () => s.seller.buildRelease([{ address: '', amountAtomic: 1n }]));
  const buyerExport = await s.buyer.exportState();
  const sellerExport = await s.seller.exportState();
  await s.seller.importState([buyerExport]);
  await s.buyer.importState([sellerExport]);
  await tryCase('build-not-sweeping', () => s.seller.buildRelease([{ address: pay[0]!.address, amountAtomic: 1n }]));
  await tryCase('build-unbuildable', () => s.seller.buildRelease([{ address: pay[0]!.address, amountAtomic: 1n, bearsNetworkFee: true }, { address: '4' + 'Q'.repeat(94), amountAtomic: 999_999_999_999n }]));
  const built = await s.seller.buildRelease(pay);
  await tryCase('check-garbage', () => s.buyer.checkRelease('zz', pay));
  await tryCase('check-other-payout', () => s.buyer.checkRelease(built.txSet, [{ address: '4' + 'R'.repeat(94), amountAtomic: 1_000_000_000_000n }]));
  await tryCase('check-ok', () => s.buyer.checkRelease(built.txSet, pay));
  await tryCase('check-by-builder', () => s.seller.checkRelease(built.txSet, pay));
  await tryCase('check-fee-over-bound', () => s.buyer.checkRelease(built.txSet, pay, 7_000_000n));
  const signed = await s.buyer.signRelease(built.txSet, pay);
  await tryCase('sign-after-new-export', async () => {
    const b = StagingMultisigSession.resume(await s.buyer.save(), stagingLedger);
    await b.exportState();
    await b.signRelease(built.txSet, pay);
  });
  await tryCase('submit-garbage', () => s.buyer.submit('00'));
  await tryCase('submit-ok', () => s.buyer.submit(signed.signedHex));
  await tryCase('submit-again', () => s.buyer.submit(signed.signedHex));
  const settlement = { built: { txSet: built.txSet, txKey: built.txKey, feeAtomic: String(built.feeAtomic) }, signed, buyerExport, sellerExport, savedSeller: await s.seller.save(), chain: stagingLedger.toJSON() };
  return { ...out, round1: r1, round2: r2, savedAfterMake: saved1, round3: r3, final: x2, address: addr, savedReady, refusals, settlement };
})();

const out = {
  generator: 'tools/party-vectors/android-party-vectors.mts',
  source: 'Bamove6969/X2F origin/main: packages/escrow/src/party.ts (runParty), packages/protocol (seal, open, ReplayGuard, canonicalJson), packages/trade/src/channels.ts',
  seedLabel: 'sha256("x2f-android-party-vectors/v1/" + label); bytesOf(label, n) = concat(seed(label + "/" + i)) truncated; rng stream call i = bytesOf("rng/" + stream + "/" + i, n), one stream per trace and role ("<trace>/<role>")',
  code: CODE,
  channel,
  otherChannel,
  resendMs: RESEND_MS,
  resendMaxMs: RESEND_MAX_MS,
  identities: Object.fromEntries(Object.entries(ids).map(([k, v]) => [k, { seedLabel: k, signPublic: v.signPublic, boxPublic: v.boxPublic }])),
  staging,
  traces,
};
process.stdout.write(JSON.stringify(out, null, 1) + '\n');
