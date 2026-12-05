// Static server for local testing on http://localhost:8080 (localhost is a secure context, which the Cast SDK needs).
//
// Also serves HLS fixtures that imitate real-world restrictions, for testing ACast's TV-reachability check.
// They all reuse Mux's public test stream (absolute variant URLs), so they really play:
//   /fixtures/open.m3u8        CORS open to everyone (note: Chrome blocks sandboxed/opaque-origin requests to
//                              localhost, so the check mislabels it; the fixtures page uses the public Mux URL instead)
//   /fixtures/sitelocked.m3u8  no CORS headers (same-site only) → "CORS-locked"
//   /fixtures/locked.m3u8      needs cookie acast_fixture=1     → "needs cookies/Referer"
import { createServer } from 'node:http';
import { readFile, stat } from 'node:fs/promises';
import { extname, join, normalize, resolve } from 'node:path';

const root = resolve(import.meta.dirname, '..');
const port = Number(process.env.PORT) || 8080;
const types = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json',
  '.md': 'text/markdown; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
};

const UPSTREAM = 'https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8';
let fixture = null;
async function fixturePlaylist() {
  if (fixture) return fixture;
  const text = await (await fetch(UPSTREAM)).text();
  // Make variant URIs absolute so the playlist works from any host.
  fixture = text
    .split(/\r?\n/)
    .map((l) => (l && !l.startsWith('#') ? new URL(l, UPSTREAM).href : l))
    .join('\n');
  return fixture;
}

async function serveFixture(name, req, res) {
  const headers = { 'content-type': 'application/vnd.apple.mpegurl', 'cache-control': 'no-store' };
  if (name === 'open.m3u8') headers['access-control-allow-origin'] = '*';
  else if (name === 'locked.m3u8') {
    if (!/(?:^|;\s*)acast_fixture=1/.test(req.headers.cookie ?? '')) {
      res.writeHead(403, { 'content-type': 'text/plain' }).end('cookie required');
      return;
    }
  } else if (name !== 'sitelocked.m3u8') {
    res.writeHead(404).end('no such fixture');
    return;
  }
  res.writeHead(200, headers).end(await fixturePlaylist());
}

createServer(async (req, res) => {
  try {
    const urlPath = decodeURIComponent(new URL(req.url, "http://x").pathname);
    const path = normalize(urlPath);
    const fx = /^\/fixtures\/([\w.-]+)$/.exec(urlPath);
    if (fx) return await serveFixture(fx[1], req, res);
    let file = join(root, path);
    if (!file.startsWith(root)) throw new Error('outside root');
    if ((await stat(file)).isDirectory()) file = join(file, 'index.html');
    const body = await readFile(file);
    const headers = { 'content-type': types[extname(file)] ?? 'application/octet-stream', 'cache-control': 'no-store' };
    // ?csp imitates a strict site: only our own scripts and the player CDN may load, so the Cast SDK is blocked.
    if (new URL(req.url, 'http://x').searchParams.has('csp')) {
      headers['content-security-policy'] = "script-src 'self' 'unsafe-inline' https://cdn.jsdelivr.net; frame-src 'self'";
    }
    res.writeHead(200, headers);
    res.end(body);
  } catch {
    if (!res.headersSent) res.writeHead(404).end('not found');
  }
}).listen(port, () => {
  console.log(`Test page:     http://localhost:${port}/docs/test.html?dev`);
  console.log(`Fixtures page: http://localhost:${port}/docs/fixtures.html?dev`);
});
