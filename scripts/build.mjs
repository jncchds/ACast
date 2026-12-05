// Builds two self-contained outputs:
//   build/extension/  unpacked MV3 extension (zipped by the release workflow)
//   build/site/       GitHub Pages site: landing, test page, fallback cast page, bookmarklet
//   build/android-assets/  script the Android app injects into pages (bundled into the APK)
//
// Environment:
//   ACAST_VERSION   version to stamp (default: package.json); a "v" prefix and "-suffix" are handled
//   ACAST_SITE_URL  public URL of build/site (default: GitHub Pages URL in Actions, localhost otherwise)
import * as esbuild from 'esbuild';
import { cp, mkdir, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';

const root = resolve(import.meta.dirname, '..');
const out = join(root, 'build');
const watch = process.argv.includes('--watch');

const pkg = JSON.parse(await readFile(join(root, 'package.json'), 'utf8'));
const fullVersion = (process.env.ACAST_VERSION || pkg.version).replace(/^v/, '');
// Chrome wants 1-4 dot-separated integers; keep the full string in version_name.
const manifestVersion = fullVersion.split(/[-+]/)[0];

function siteUrl() {
  if (process.env.ACAST_SITE_URL) return process.env.ACAST_SITE_URL.replace(/\/+$/, '');
  const repo = process.env.GITHUB_REPOSITORY; // "Owner/Name" inside GitHub Actions
  if (repo) {
    const [owner, name] = repo.split('/');
    const host = `${owner.toLowerCase()}.github.io`;
    return name.toLowerCase() === host ? `https://${host}` : `https://${host}/${name}`;
  }
  return 'http://localhost:8080/build/site';
}

const define = {
  __ACAST_VERSION__: JSON.stringify(fullVersion),
  __ACAST_SITE_URL__: JSON.stringify(siteUrl()),
};

const common = { bundle: true, format: 'iife', target: 'chrome110', logLevel: 'info', define };

const extension = {
  ...common,
  entryPoints: {
    page: 'extension/src/page.ts',
    isolated: 'extension/src/isolated.ts',
    background: 'extension/src/background.ts',
  },
  outdir: join(out, 'extension'),
  sourcemap: watch ? 'inline' : false,
};

const site = {
  ...common,
  entryPoints: { cast: 'docs/src/cast-page.ts', acast: 'docs/src/bookmarklet.ts' },
  outdir: join(out, 'site'),
  minify: !watch,
};

const android = {
  ...common,
  entryPoints: { 'acast-page': 'android/js/page.ts' },
  outdir: join(out, 'android-assets'),
  minify: !watch,
};

/** The bookmarklet is a javascript: URL, written into bookmarklet.html. */
async function writeBookmarklet() {
  const src = await readFile(join(root, 'docs/src/loader.js'), 'utf8');
  const { code } = await esbuild.transform(src, { minify: true, define, target: 'chrome100' });
  const url = `javascript:${encodeURIComponent(code.trim())}`;
  const page = join(out, 'site', 'bookmarklet.html');
  const html = await readFile(page, 'utf8');
  await writeFile(page, html.replace('"__BOOKMARKLET__"', JSON.stringify(url)));
}

async function writeManifest() {
  const m = JSON.parse(await readFile(join(root, 'extension/manifest.json'), 'utf8'));
  m.version = manifestVersion;
  if (manifestVersion !== fullVersion) m.version_name = fullVersion;
  await writeFile(join(out, 'extension/manifest.json'), JSON.stringify(m, null, 2));
}

async function copyStatic() {
  for (const f of await readdir(join(root, 'docs'), { withFileTypes: true })) {
    if (f.isFile()) await cp(join(root, 'docs', f.name), join(out, 'site', f.name));
  }
}

await rm(out, { recursive: true, force: true });
await mkdir(join(out, 'extension'), { recursive: true });
await mkdir(join(out, 'site'), { recursive: true });
await mkdir(join(out, 'android-assets'), { recursive: true });
await writeManifest();
await copyStatic();
await writeBookmarklet();

if (watch) {
  for (const o of [extension, site, android]) await (await esbuild.context(o)).watch();
} else {
  await Promise.all([esbuild.build(extension), esbuild.build(site), esbuild.build(android)]);
  console.log(`ACast ${fullVersion} → build/ (site: ${define.__ACAST_SITE_URL__})`);
}
