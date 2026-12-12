// The ACast TV page (GitHub Pages): open it on a TV, computer or tablet and it leads to the receiver page that the
// ACast app serves on the Wi-Fi. This page has no server to ask where the phone is, so it finds out by
//  - a QR code: it describes a WebRTC socket waiting here. The app sends it one connectivity check whose priority is
//    the phone's IPv4 address and whose source port is the app's HTTP port; both show up in the connection's
//    statistics. (Browsers hide the address itself.) Counterpart: android/…/Pairing.kt.
//  - a number typed by the user: the same address in digits (LocalNet.code in Pairing.kt).
import qrcode from 'qrcode-generator';

const $ = <T extends HTMLElement>(id: string) => document.getElementById(id) as T;
const LAST = 'acast-phone';
const FIRST_PORT = 8765;
const PORTS = 10;
/** Must match PHONE_USER in Pairing.kt. */
const PHONE_USER = 'acst';

function isPhone(ip: number, port: number): boolean {
  const isPrivate = ip >>> 16 === 0xc0a8 || ip >>> 20 === 0xac1 || ip >>> 24 === 10;
  return isPrivate && port >= FIRST_PORT && port < FIRST_PORT + PORTS;
}

const addressOf = (ip: number, port: number) => `${[24, 16, 8, 0].map((s) => (ip >>> s) & 255).join('.')}:${port}`;

function remember(address: string): void {
  try {
    localStorage.setItem(LAST, address);
  } catch {
    /* private mode */
  }
}

function connect(address: string): void {
  remember(address);
  $('status').textContent = `Connecting to ${address}…`;
  location.href = `http://${address}/`;
}

/** 6 digits = 192.168.x.x, 8 = 172.16-31.x.x, 9 = 10.x.x.x; the rest of the number is the port's offset. */
function parseCode(text: string): string | null {
  const digits = text.replace(/\D/g, '');
  const range = ({ 6: [16, 0xc0a80000], 8: [20, 0xac100000], 9: [24, 0x0a000000] } as Record<number, [number, number]>)[digits.length];
  if (!range) return null;
  const [bits, base] = range;
  const n = Number(digits);
  const ip = (base + (n % 2 ** bits)) >>> 0;
  const port = FIRST_PORT + Math.floor(n / 2 ** bits);
  return isPhone(ip, port) ? addressOf(ip, port) : null;
}

let current: RTCPeerConnection | null = null;

/** Wait for the app's connectivity check, and show where to send it. */
async function listen(): Promise<void> {
  current?.close();
  const pc = (current = new RTCPeerConnection());
  pc.createDataChannel('acast');
  await pc.setLocalDescription(await pc.createOffer());
  await new Promise<void>((resolve) => {
    pc.onicegatheringstatechange = () => pc.iceGatheringState === 'complete' && resolve();
    if (pc.iceGatheringState === 'complete') resolve();
    setTimeout(resolve, 4000);
  });
  const sdp = pc.localDescription!.sdp;
  const user = /a=ice-ufrag:(\S+)/.exec(sdp)![1];
  const password = /a=ice-pwd:(\S+)/.exec(sdp)![1];
  const ports = new Set<string>();
  const addresses = new Set<string>();
  let hidden = false;
  const candidate = /a=candidate:\S+ \d+ udp \d+ (\S+) (\d+) typ host/gi; // no matchAll: TV browsers are old
  for (let m = candidate.exec(sdp); m; m = candidate.exec(sdp)) {
    ports.add(m[2]);
    if (/^\d+(\.\d+){3}$/.test(m[1])) addresses.add(m[1]);
    else hidden = true;
  }
  if (!ports.size) throw new Error('WebRTC is not available');

  // An answer nobody gave: only the user name matters, to let the app's check through.
  const answer = [
    'v=0', 'o=- 1 1 IN IP4 127.0.0.1', 's=-', 't=0 0', 'a=group:BUNDLE 0',
    'm=application 9 UDP/DTLS/SCTP webrtc-datachannel', 'c=IN IP4 0.0.0.0',
    `a=ice-ufrag:${PHONE_USER}`, 'a=ice-pwd:acastacastacastacastacast',
    `a=fingerprint:sha-256 ${Array(32).fill('AC').join(':')}`, 'a=setup:active', 'a=mid:0', 'a=sctp-port:5000', '',
  ].join('\r\n');
  await pc.setRemoteDescription({ type: 'answer', sdp: answer });

  const link = `${__ACAST_SITE_URL__}/tv.html#p=${[user, password, [...ports].join(','), hidden ? '' : [...addresses].join(',')].join('~')}`;
  const qr = qrcode(0, 'L');
  qr.addData(link);
  qr.make();
  $('qr').innerHTML = qr.createSvgTag({ scalable: true, margin: 4 });
  $('scan').hidden = false;

  while (current === pc) {
    await new Promise((r) => setTimeout(r, 400));
    // The browser gives up after a while without an answer; start over with a new code.
    if (pc.iceConnectionState === 'failed' || pc.connectionState === 'failed') return void listen();
    const stats = await pc.getStats();
    let found: string | null = null;
    stats.forEach((s: { type: string; priority?: number; port?: number }) => {
      if (s.type !== 'remote-candidate') return;
      const ip = (s.priority ?? 0) >>> 0;
      if (isPhone(ip, s.port ?? 0)) found = addressOf(ip, s.port!);
    });
    if (found) {
      pc.close();
      current = null;
      connect(found);
    }
  }
}

const scanned = /^#p=/.test(location.hash);
if (scanned) {
  // Scanned with the phone's camera app instead of ACast: pass it on.
  $('app').hidden = false;
  $('screen').hidden = true;
  $<HTMLAnchorElement>('open').href =
    `intent://pair#Intent;scheme=acast;package=ua.pp.chds.acast;` +
    `S.link=${encodeURIComponent(location.hash)};` +
    `S.browser_fallback_url=${encodeURIComponent('https://github.com/jncchds/ACast/releases')};end`;
} else {
  listen().catch(() => ($('scan').hidden = true));
  let last: string | null = null;
  try {
    last = localStorage.getItem(LAST);
  } catch {
    /* private mode */
  }
  if (last && /^[\d.]+:\d+$/.test(last)) {
    $('last').hidden = false;
    $('again').textContent = `Connect to the last phone (${last})`;
    $('again').addEventListener('click', () => connect(last!));
    $('again').focus();
  }
  $('form').addEventListener('submit', (ev) => {
    ev.preventDefault();
    const address = parseCode($<HTMLInputElement>('code').value);
    if (address) connect(address);
    else $('status').textContent = 'That is not a number from the ACast app. It has 6, 8 or 9 digits.';
  });
}
