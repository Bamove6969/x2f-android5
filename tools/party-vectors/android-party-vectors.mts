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
import { EscrowError, type EscrowEngine, type EscrowSession, type SavedSession } from '../packages/escrow/src/engine.js';
import { runParty, type PartyHandle, type PartyState } from '../packages/escrow/src/party.js';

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

class StagingMultisigSession implements EscrowSession {
  constructor(
    private readonly seedHex: string,
    private round = 0,
    private signers: string[] = [],
    private addr = '',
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

  async save(): Promise<SavedSession> {
    return {
      v: 1,
      keys: Buffer.from(this.seedHex, 'hex').toString('base64'),
      cache: Buffer.from(`${this.round}|${this.signers.join(',')}|${this.addr}`, 'utf8').toString('base64'),
    };
  }

  static resume(saved: SavedSession): StagingMultisigSession {
    const bad = (): never => {
      throw new EscrowError('bad-saved-session');
    };
    if (typeof saved !== 'object' || saved === null || saved.v !== 1 || typeof saved.keys !== 'string' || typeof saved.cache !== 'string' || !B64_32.test(saved.keys)) return bad();
    const seedHex = Buffer.from(saved.keys, 'base64').toString('hex');
    const parts = Buffer.from(saved.cache, 'base64').toString('utf8').split('|');
    if (parts.length !== 3 || !/^[0-3]$/.test(parts[0]!)) return bad();
    const round = Number(parts[0]);
    const signers = parts[1] === '' ? [] : parts[1]!.split(',');
    const addr = parts[2]!;
    if (signers.some((k) => !KEY.test(k)) || (round === 0) !== (signers.length === 0) || (round > 0 && signers.length !== 3)) return bad();
    if (round === 3 ? addr !== stagingAddress(signers) : addr !== '') return bad();
    return new StagingMultisigSession(seedHex, round, signers, addr);
  }

  sync = notUsed;
  incoming = notUsed;
  exportState = notUsed;
  importState = notUsed;
  buildRelease = notUsed;
  cosign = notUsed;
  checkRelease = notUsed;
  signRelease = notUsed;
  submit = notUsed;
  txStatus = notUsed;
  txSeen = notUsed;
  spentBy = notUsed;
  async close(): Promise<void> {}
}
async function notUsed(): Promise<never> {
  throw new Error('not used in setup');
}

/** The engine of one role: create() uses the role's seed. */
const engineFor = (seedHex: string): EscrowEngine => ({
  create: async () => new StagingMultisigSession(seedHex),
  resume: async (saved) => StagingMultisigSession.resume(saved),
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
type Step = { kind: 'start'; now: number; resumed: boolean } | { kind: 'frame'; now: number; frame: string } | { kind: 'tick'; now: number } | { kind: 'reconnect'; now: number };

class Run {
  readonly steps: Record<Role, Array<{ step: Step; events: Ev[] }>> = { buyer: [], seller: [], mod: [] };
  private events: Record<Role, Ev[]> = { buyer: [], seller: [], mod: [] };
  readonly stores: Record<Role, PartyState | null> = { buyer: null, seller: null, mod: null };
  private inbox: Record<Role, unknown[]> = { buyer: [], seller: [], mod: [] };
  private waiter: Record<Role, ((v: unknown) => void) | null> = { buyer: null, seller: null, mod: null };
  private ticks: Partial<Record<Role, () => void>> = {};
  private reconnects: Partial<Record<Role, () => void>> = {};
  private generation: Record<Role, number> = { buyer: 0, seller: 0, mod: 0 };
  readonly parties: Partial<Record<Role, PartyHandle>> = {};
  /** Frames in flight: delivered by the script, in order. */
  pending: Array<{ to: Role; from: Role; frame: string; key: string }> = [];

  constructor(readonly name: string) {}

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
    this.steps[role].push({ step, events: evs });
  }

  async start(role: Role, at = now): Promise<void> {
    const resumed = this.stores[role] !== null;
    const gen = ++this.generation[role];
    const ev = (e: Ev): void => {
      if (this.generation[role] === gen) this.events[role].push(e);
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
        engine: engineFor(walletSeed(role)),
        daemonUri: 'http://127.0.0.1:1',
        password: `pw-${role}`,
        store: {
          load: async () => (this.stores[role] ? structuredClone(this.stores[role]) : null),
          save: async (s) => {
            this.stores[role] = structuredClone(s);
            ev({ kind: 'save', state: canonicalJson(s) });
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
        (address) => ev({ kind: 'ready', address }),
        (e: unknown) => ev({ kind: 'ready-rejected', code: errCode(e) }),
      );
    });
    // The timer is registered once the saved state loaded: pick it up after the start settled.
    if (lastInterval) {
      this.ticks[role] = lastInterval;
      lastInterval = null;
    }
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
        ROLES.filter((r) => this.steps[r].length > 0).map((r) => [r, { rng: `${this.name}/${r}`, walletSeed: walletSeed(r), steps: this.steps[r] }]),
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
  const r = new Run('honest');
  now = T0;
  for (const role of ROLES) await r.start(role);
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
  const r = new Run('lossy');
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
  const r = new Run('resume');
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
  const r = new Run('equivocation-echo');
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
  const r = new Run('equivocation-mine');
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
  const r = new Run('addr-prev');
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
  const r = new Run('two-versions');
  now = T0;
  for (const role of ROLES) await r.start(role);
  await r.deliver((p) => p.to === 'buyer' && p.from === 'seller');
  await r.frame('buyer', await craft({ from: 'seller', seq: 9, payload: { key: 'msig.prepare:0', hex: 'StagingMsigR1' + 'ab'.repeat(32) } }));
  traces.push(r.out({ note: 'a second, different copy of a setup message from the same peer: equivocation, fatal' }));
}

{
  // The seller reports another escrow address (its msig.addr, otherwise well formed): fatal address-mismatch.
  const r = new Run('address-mismatch');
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
  const r = new Run('ready-mismatch');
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
  const r = new Run('bad-multisig');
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
  const r = new Run('ignored');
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
  const r = new Run('after-ready');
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

// ── the staging engine on its own ─────────────────────────────────────

const staging = await (async () => {
  const s = Object.fromEntries(ROLES.map((r) => [r, new StagingMultisigSession(walletSeed(r))])) as Record<Role, StagingMultisigSession>;
  const out: Record<string, unknown> = { seeds: Object.fromEntries(ROLES.map((r) => [r, walletSeed(r)])) };
  const r1 = Object.fromEntries(await Promise.all(ROLES.map(async (r) => [r, await s[r].prepare()]))) as Record<Role, string>;
  const others = (r: Role, m: Record<Role, string>) => ROLES.filter((x) => x !== r).map((x) => m[x]);
  const r2 = Object.fromEntries(await Promise.all(ROLES.map(async (r) => [r, await s[r].make(others(r, r1))]))) as Record<Role, string>;
  const saved1 = await s.buyer.save();
  const x1 = Object.fromEntries(await Promise.all(ROLES.map(async (r) => [r, await s[r].exchange(others(r, r2))]))) as Record<Role, { hex: string }>;
  const r3 = Object.fromEntries(ROLES.map((r) => [r, x1[r].hex])) as Record<Role, string>;
  const x2 = Object.fromEntries(await Promise.all(ROLES.map(async (r) => [r, await s[r].exchange(others(r, r3))])));
  const addr = Object.fromEntries(await Promise.all(ROLES.map(async (r) => [r, await s[r].address()])));
  const refusals: Array<{ case: string; code: string }> = [];
  const tryCase = async (name: string, f: () => Promise<unknown>) => {
    try {
      await f();
      refusals.push({ case: name, code: 'ok' });
    } catch (e) {
      refusals.push({ case: name, code: errCode(e) });
    }
  };
  const fresh = () => new StagingMultisigSession(walletSeed('buyer'));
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
  await tryCase('resume-bad-keys', async () => StagingMultisigSession.resume({ v: 1, keys: 'AAAA', cache: '' }));
  await tryCase('resume-bad-cache', async () => StagingMultisigSession.resume({ v: 1, keys: saved1.keys, cache: Buffer.from('1||').toString('base64') }));
  const signersOf = (saved: SavedSession): string => Buffer.from(saved.cache, 'base64').toString('utf8').split('|')[1]!;
  await tryCase('resume-wrong-address', async () => StagingMultisigSession.resume({ v: 1, keys: saved1.keys, cache: Buffer.from(`3|${signersOf(saved1)}|4xyz`).toString('base64') }));
  await tryCase('resume-address-before-ready', async () => StagingMultisigSession.resume({ v: 1, keys: saved1.keys, cache: Buffer.from(`2|${signersOf(saved1)}|4xyz`).toString('base64') }));
  await tryCase('resume-ok', async () => StagingMultisigSession.resume(saved1));
  return { ...out, round1: r1, round2: r2, savedAfterMake: saved1, round3: r3, final: x2, address: addr, savedReady: await s.buyer.save(), refusals };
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
