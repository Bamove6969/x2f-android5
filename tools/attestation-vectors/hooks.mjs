// Resolves the X2F workspace packages to their src/index.ts and `./x.js` imports to `./x.ts` (X2F_WT = the checkout).
import { existsSync } from 'node:fs';
import { fileURLToPath, pathToFileURL } from 'node:url';
const W = process.env.X2F_WT;
const pkg = (p) => `${W}/${p}/src/index.ts`;
const ALIAS = { '@x2f/core': pkg('packages/core'), '@x2f/escrow': pkg('packages/escrow'), '@x2f/protocol': pkg('packages/protocol'), '@x2f/trade': pkg('packages/trade'), '@x2f/staff': pkg('packages/staff'), '@x2f/logchain': pkg('packages/logchain') };
export async function resolve(spec, ctx, next) {
  if (ALIAS[spec]) return { url: pathToFileURL(ALIAS[spec]).href, shortCircuit: true, format: 'module-typescript' };
  if (spec.endsWith('.js') && ctx.parentURL?.startsWith('file:')) {
    const ts = fileURLToPath(new URL(spec.replace(/\.js$/, '.ts'), ctx.parentURL));
    if (existsSync(ts)) return { url: pathToFileURL(ts).href, shortCircuit: true, format: 'module-typescript' };
  }
  if (spec.endsWith('.ts') && ctx.parentURL?.startsWith('file:')) {
    return { url: new URL(spec, ctx.parentURL).href, shortCircuit: true, format: 'module-typescript' };
  }
  return next(spec, ctx);
}
