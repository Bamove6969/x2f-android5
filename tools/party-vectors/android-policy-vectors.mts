// Policy vectors for X2F-Android's EscrowSettlePolicy: the web's own cosignPolicy, outcomeFor,
// rulingOutcomeFor, settledPayouts and deviceAmount (apps/web/src/escrow/policy.ts at origin/main),
// run over a matrix of contexts (role, poster, trade state, balance, pinned payout, signed ruling
// statements good and bad, lien recoveries and owed fees, API/deal mismatches) and candidate outcomes
// (every shape's payout set, tampered copies of it, under every builder/co-signer pair).
//
// Run from an X2F checkout's tools/ directory (imports are relative to it), e.g.
//   npx tsx tools/android-policy-vectors.mts > app/src/test/resources/policy-vectors.json
// The moderation key is a fixed seed and Ed25519 signatures are deterministic, so the output is stable.
import sodium from 'libsodium-wrappers';
import type { Outcome, Payout } from '@x2f/escrow';
import { escrowPlan, payoutsFor, rulingStatementBytes, type RulingKind, type RulingStatement, type SettleKind, type TradeState } from '@x2f/trade';
import { cosignPolicy, deviceAmount, outcomeFor, rulingOutcomeFor, settledPayouts, type Deal, type PolicyContext } from '../apps/web/src/escrow/policy.js';

await sodium.ready;

const BUYER = '4BuyerPayoutAddress';
const SELLER = '4SellerRefundAddress';
const FEE = '4FeeWalletAddress';
const PAYROLL = '4PayrollWalletAddress';
const ATTACKER = '4SomeoneElse';
const CREDITOR = '4CreditorAddress';
const SELLER_CREDITOR = '4SellerCreditorAddress';
const AMOUNT = 1_250_000_000_000n;
const CODE = 'AB12-CD34-EF56-GH78';
const ESCROW = '5EscrowMultisigAddress';
const seed = (label: string): Uint8Array => sodium.crypto_generichash(32, sodium.from_string(`policy-vectors/${label}`));
const mod = sodium.crypto_sign_seed_keypair(seed('mod'));
const impostor = sodium.crypto_sign_seed_keypair(seed('impostor'));

const KINDS: (SettleKind | RulingKind)[] = ['release', 'lapse-refund', 'auto-refund', 'buyer-cancel', 'mutual-cancel', 'dispute-buyer', 'dispute-seller'];
const SETTLE_KINDS: SettleKind[] = ['release', 'lapse-refund', 'auto-refund', 'buyer-cancel', 'mutual-cancel'];
type Party = Outcome['builder'];
const ROUTES: [Party, Party][] = [['seller', 'buyer'], ['buyer', 'seller'], ['seller', 'mod'], ['buyer', 'mod'], ['mod', 'buyer'], ['mod', 'seller'], ['seller', 'seller']];

function expected(kind: SettleKind | RulingKind, c: Omit<PolicyContext, 'ruling'>): Payout[] {
  const plan = escrowPlan({
    amountAtomic: c.deal.amountAtomic, poster: c.deal.poster,
    sellerLienRecoveryAtomic: c.signedTerms.sellerLienRecovery?.amountAtomic ?? 0n, sellerFeeOwedAtomic: c.signedTerms.sellerFeeOwedAtomic ?? 0n,
  });
  return payoutsFor({
    kind, amountAtomic: c.deal.amountAtomic, feeAtomic: plan.feeAtomic, poster: c.deal.poster, sellerFundsAtomic: plan.sellerFundsAtomic,
    balanceAtomic: c.balance, buyerPayout: c.signedTerms.payout, sellerRefund: c.signedTerms.refund, feeWallet: c.trade.feeWallet, payrollWallet: c.trade.payrollWallet,
    ...(c.signedTerms.lienRecovery !== undefined ? { lienRecovery: c.signedTerms.lienRecovery } : {}),
    ...(c.signedTerms.sellerLienRecovery !== undefined ? { sellerLienRecovery: c.signedTerms.sellerLienRecovery } : {}),
    ...(c.signedTerms.buyerFeeOwedAtomic !== undefined ? { buyerFeeOwedAtomic: c.signedTerms.buyerFeeOwedAtomic } : {}),
    ...(c.signedTerms.sellerFeeOwedAtomic !== undefined ? { sellerFeeOwedAtomic: c.signedTerms.sellerFeeOwedAtomic } : {}),
  });
}

type RulingVariant = 'valid' | 'other-winner' | 'round-2' | 'wrong-key' | 'wrong-trade' | 'wrong-escrow' | 'wrong-payouts' | 'bad-sig' | 'round-3' | 'extra-key' | 'sig-number' | 'code-normalized' | 'none';
const RULINGS: RulingVariant[] = ['valid', 'other-winner', 'round-2', 'wrong-key', 'wrong-trade', 'wrong-escrow', 'wrong-payouts', 'bad-sig', 'round-3', 'extra-key', 'sig-number', 'code-normalized', 'none'];

function rulingFor(c: Omit<PolicyContext, 'ruling'>, v: RulingVariant): PolicyContext['ruling'] {
  if (v === 'none') return null;
  const other = c.role === 'buyer' ? 'seller' : 'buyer';
  const winner = v === 'other-winner' ? other : c.role;
  let to: Payout[];
  try {
    to = expected(winner === 'buyer' ? 'dispute-buyer' : 'dispute-seller', c);
  } catch {
    to = [{ address: SELLER, amountAtomic: 1n }];
  }
  if (v === 'wrong-payouts') to = [{ ...to[0]!, address: ATTACKER }, ...to.slice(1)];
  const statement: Record<string, unknown> = {
    v: 1, trade: v === 'wrong-trade' ? 'ZZ12-CD34-EF56-GH78' : CODE, escrowAddress: v === 'wrong-escrow' ? '5AnotherEscrow' : ESCROW,
    round: v === 'round-2' ? 2 : v === 'round-3' ? 3 : 1, rulingId: '7f0c1f9e-0000-4000-8000-000000000001',
    outcome: winner === 'buyer' ? 'release-to-buyer' : 'refund-to-seller', winner,
    payouts: to.map((p) => ({ address: p.address, amountAtomic: p.amountAtomic.toString() })), issuedAt: '2026-11-12T10:00:00.000Z',
  };
  if (v === 'extra-key') statement.note = 'x';
  let sig: unknown = sodium.to_hex(sodium.crypto_sign_detached(rulingStatementBytes(statement as unknown as RulingStatement), v === 'wrong-key' ? impostor.privateKey : mod.privateKey));
  if (v === 'bad-sig') sig = (sig as string).slice(0, -1) + ((sig as string).endsWith('0') ? '1' : '0');
  if (v === 'sig-number') sig = 12345;
  return { code: v === 'code-normalized' ? 'ab12cd34ef56gh78' : CODE, escrowAddress: ESCROW, modSigningPublic: sodium.to_hex(mod.publicKey), statement, sig };
}

interface Var {
  role: 'buyer' | 'seller';
  poster: 'seller' | 'buyer';
  state: TradeState;
  balance?: bigint | 'funds' | 'surplus' | 'under';
  paidAt?: string | null;
  settling?: string | null;
  own?: 'pinned' | 'unpinned' | 'other';
  ruling?: RulingVariant;
  terms?: 'none' | 'lien' | 'lien-unaccepted' | 'seller-lien' | 'seller-lien-unaccepted' | 'owed' | 'owed-unaccepted';
  mismatch?: 'none' | 'poster' | 'amount';
}

function contextOf(v: Var): PolicyContext {
  const terms = v.terms ?? 'none';
  const signedTerms: PolicyContext['signedTerms'] = { payout: BUYER, refund: SELLER };
  const own: PolicyContext['own'] = {};
  if (terms === 'lien' || terms === 'lien-unaccepted') {
    signedTerms.lienRecovery = { address: CREDITOR, amountAtomic: 20_000_000_000n };
    if (terms === 'lien' && v.role === 'buyer') own.lienRecoveryAtomic = 20_000_000_000n;
  }
  if (terms === 'seller-lien' || terms === 'seller-lien-unaccepted') {
    signedTerms.sellerLienRecovery = { address: SELLER_CREDITOR, amountAtomic: 30_000_000_000n };
    if (terms === 'seller-lien' && v.role === 'seller') own.sellerLienRecoveryAtomic = 30_000_000_000n;
  }
  if (terms === 'owed' || terms === 'owed-unaccepted') {
    signedTerms.buyerFeeOwedAtomic = 11_000_000_000n;
    signedTerms.sellerFeeOwedAtomic = 12_000_000_000n;
    if (terms === 'owed') {
      if (v.role === 'buyer') own.buyerFeeOwedAtomic = 11_000_000_000n;
      else own.sellerFeeOwedAtomic = 12_000_000_000n;
    }
  }
  if (v.role === 'buyer') {
    const o = v.own ?? 'pinned';
    if (o === 'pinned') own.payout = BUYER;
    if (o === 'other') own.payout = ATTACKER;
  } else {
    own.refund = SELLER;
  }
  const funds = escrowPlan({
    amountAtomic: AMOUNT, poster: v.poster,
    sellerLienRecoveryAtomic: signedTerms.sellerLienRecovery?.amountAtomic ?? 0n, sellerFeeOwedAtomic: signedTerms.sellerFeeOwedAtomic ?? 0n,
  }).sellerFundsAtomic;
  const b = v.balance ?? 'funds';
  const balance = b === 'funds' ? funds : b === 'surplus' ? funds + 123_456_789n : b === 'under' ? 400_000_000_000n : b;
  const m = v.mismatch ?? 'none';
  const base: Omit<PolicyContext, 'ruling'> = {
    role: v.role,
    own,
    balance,
    trade: {
      state: v.state, poster: m === 'poster' ? (v.poster === 'seller' ? 'buyer' : 'seller') : v.poster, amountAtomic: m === 'amount' ? AMOUNT + 1n : AMOUNT,
      feeWallet: FEE, payrollWallet: PAYROLL, paidAt: v.paidAt ?? null, settling: v.settling ?? null,
    },
    deal: { poster: v.poster, amountAtomic: AMOUNT },
    signedTerms,
  };
  const r = v.ruling ?? (v.state === 'disputed' ? 'valid' : 'none');
  return { ...base, ruling: rulingFor(base, r) };
}

const variants: Var[] = [];
const STATES: TradeState[] = ['funding', 'securing', 'secured', 'paid', 'settling', 'disputed', 'lapsed', 'completed', 'cancelled'] as TradeState[];
const PAID = '2026-10-30T10:00:00.000Z';
for (const role of ['buyer', 'seller'] as const) {
  for (const poster of ['seller', 'buyer'] as const) {
    const at = (o: Omit<Var, 'role' | 'poster'>): void => void variants.push({ role, poster, ...o });
    for (const state of STATES) {
      for (const paidAt of [null, PAID]) {
        if (state === 'settling') for (const settling of [null, 'mutual-cancel', 'auto-refund', 'buyer-cancel', 'release']) at({ state, paidAt, settling });
        else at({ state, paidAt });
      }
    }
    for (const balance of ['surplus', 'under', 1n, 0n] as const) for (const state of ['secured', 'paid', 'lapsed', 'disputed'] as TradeState[]) at({ state, balance });
    at({ state: 'settling', settling: 'auto-refund', balance: 'under' });
    at({ state: 'settling', settling: 'mutual-cancel', balance: 'surplus' });
    if (role === 'buyer') for (const own of ['unpinned', 'other'] as const) for (const state of ['secured', 'paid', 'lapsed', 'disputed'] as TradeState[]) at({ state, own, balance: state === 'lapsed' ? 'under' : 'funds' });
    for (const ruling of RULINGS) {
      at({ state: 'disputed', ruling });
      if (role === 'buyer') at({ state: 'disputed', ruling, own: 'unpinned' });
      at({ state: 'secured', ruling });
    }
    at({ state: 'disputed', ruling: 'other-winner', balance: 'surplus' });
    for (const terms of ['lien', 'lien-unaccepted', 'seller-lien', 'seller-lien-unaccepted', 'owed', 'owed-unaccepted'] as const) {
      for (const state of ['paid', 'lapsed', 'disputed'] as TradeState[]) at({ state, terms, balance: state === 'lapsed' ? 'under' : 'funds' });
      at({ state: 'disputed', terms, ruling: 'other-winner' });
      at({ state: 'settling', settling: 'mutual-cancel', terms });
    }
    for (const mismatch of ['poster', 'amount'] as const) for (const state of ['paid', 'disputed', 'settling'] as TradeState[]) at({ state, mismatch, settling: state === 'settling' ? 'mutual-cancel' : null });
  }
}

const sets: string[] = [];
const setIndex = new Map<string, number>();
const json = (x: unknown): string => JSON.stringify(x, (_k, v) => (typeof v === 'bigint' ? v.toString() : v));
function setOf(to: Payout[]): number {
  const s = json(to.map((p) => ({ address: p.address, amountAtomic: p.amountAtomic, bearsNetworkFee: p.bearsNetworkFee === true })));
  let i = setIndex.get(s);
  if (i === undefined) {
    i = sets.length;
    sets.push(s);
    setIndex.set(s, i);
  }
  return i;
}
function tampered(to: Payout[]): Payout[][] {
  const out: Payout[][] = [to];
  out.push([{ ...to[0]!, address: ATTACKER }, ...to.slice(1)]);
  out.push([{ ...to[0]!, amountAtomic: to[0]!.amountAtomic + 1n }, ...to.slice(1)]);
  const last = to.length - 1;
  out.push(to.map((p, i) => (i === last ? { ...p, bearsNetworkFee: p.bearsNetworkFee !== true } : p)));
  if (to.length > 1) {
    out.push([...to].reverse());
    out.push(to.slice(0, -1));
  }
  return out;
}

const contexts = variants.map((v) => {
  const c = contextOf(v);
  const cands: [number, number][] = [];
  let verdicts = '';
  const seen = new Set<string>();
  for (const kind of KINDS) {
    let to: Payout[];
    try {
      to = expected(kind, c);
    } catch {
      continue;
    }
    for (const t of tampered(to)) {
      const s = setOf(t);
      ROUTES.forEach(([builder, cosigner], r) => {
        const key = `${s}/${r}`;
        if (seen.has(key)) return;
        seen.add(key);
        cands.push([s, r]);
        verdicts += cosignPolicy(c, { kind: 'release', to: t, builder, cosigner }) ? '1' : '0';
      });
    }
  }
  const idx = (o: Outcome | null): unknown => (o === null ? null : { set: setOf(o.to), builder: o.builder, cosigner: o.cosigner });
  return {
    name: json(v),
    context: JSON.parse(json(c)),
    candidates: cands,
    verdicts,
    outcomeFor: Object.fromEntries(SETTLE_KINDS.map((k) => [k, idx(outcomeFor(k, c))])),
    rulingOutcomeFor: { default: idx(rulingOutcomeFor(c)), buyer: idx(rulingOutcomeFor(c, 'buyer')), seller: idx(rulingOutcomeFor(c, 'seller')) },
    settledPayouts: Object.fromEntries(KINDS.map((k) => {
      const p = settledPayouts(k, c);
      return [k, p === null ? null : setOf(p)];
    })),
  };
});

const deviceCases: unknown[] = [];
for (const poster of ['seller', 'buyer'] as const) {
  for (const maxFiatCents of [200_000n, 160_000n]) {
    const d: Deal = { poster, takeAmountAtomic: 1_000_000_000_000n, currency: 'EUR', centsPerXmr: 15_000n, maxFiatCents };
    const take = escrowPlan({ amountAtomic: d.takeAmountAtomic, poster }).sellerFundsAtomic;
    for (const current of [1_000_000_000_000n, 1_100_000_000_000n]) {
      for (const balance of [0n, 1n, take - 1n, take, take + 1n, take + 5_000_000_000n, 1_200_000_000_000n, 1_500_000_000_000n, 3_000_000_000_000n]) {
        for (const lockedPart of [0n, 1n]) {
          for (const [lien, owed] of [[0n, 0n], [30_000_000_000n, 0n], [0n, 12_000_000_000n]] as const) {
            const unlocked = balance - lockedPart < 0n ? 0n : balance - lockedPart;
            let result: string;
            try {
              result = deviceAmount(d, current, balance, unlocked, lien, owed).toString();
            } catch {
              result = 'error';
            }
            deviceCases.push({ deal: JSON.parse(json(d)), current: current.toString(), balance: balance.toString(), unlocked: unlocked.toString(), sellerLienRecoveryAtomic: lien.toString(), sellerFeeOwedAtomic: owed.toString(), result });
          }
        }
      }
    }
  }
}

process.stdout.write(json({
  source: 'Bamove6969/X2F origin/main apps/web/src/escrow/policy.ts (tools/party-vectors/android-policy-vectors.mts)',
  routes: ROUTES,
  sets: sets.map((s) => JSON.parse(s)),
  contexts,
  deviceAmount: deviceCases,
}) + '\n');
