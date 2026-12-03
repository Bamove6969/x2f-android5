// Node loader for running the generator straight from the X2F TypeScript sources (see the generator's header).
import { register } from 'node:module';
register('./hooks.mjs', import.meta.url);
