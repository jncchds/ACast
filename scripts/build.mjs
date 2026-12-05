import * as esbuild from 'esbuild';

const watch = process.argv.includes('--watch');

const options = {
  entryPoints: {
    page: 'extension/src/page.ts',
    isolated: 'extension/src/isolated.ts',
    background: 'extension/src/background.ts',
  },
  outdir: 'extension/dist',
  bundle: true,
  format: 'iife',
  target: 'chrome110',
  sourcemap: 'inline',
  logLevel: 'info',
};

if (watch) {
  const ctx = await esbuild.context(options);
  await ctx.watch();
} else {
  await esbuild.build(options);
}
