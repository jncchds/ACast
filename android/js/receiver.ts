// The receiver page: the ACast app serves it to a browser on another device (TV, computer, tablet), which then plays
// what the app sends. Commands arrive on an event stream, the state goes back with POST. See WebScreens.kt.
import * as dashjs from 'dashjs';
import Hls from 'hls.js';

type Command =
  | { type: 'load'; media: string; url: string; kind: 'hls' | 'dash' | 'progressive'; title: string; poster: string; time: number }
  | { type: 'play' | 'pause' | 'stop' }
  | { type: 'seek'; time: number };

const $ = <T extends HTMLElement>(id: string) => document.getElementById(id) as T;
const video = $<HTMLVideoElement>('video');
const info = $('info');
const start = $<HTMLButtonElement>('start');

/** The same id after a reload, so the app sees one screen. Not crypto.randomUUID: this page is plain http. */
function screenId(): string {
  const KEY = 'acast-screen';
  try {
    const known = sessionStorage.getItem(KEY);
    if (known) return known;
  } catch {
    /* no storage */
  }
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  const id = Array.from(bytes, (b) => ('0' + b.toString(16)).slice(-2)).join('');
  try {
    sessionStorage.setItem(KEY, id);
  } catch {
    /* no storage */
  }
  return id;
}

function deviceName(): string {
  const ua = navigator.userAgent;
  const is = (re: RegExp) => re.test(ua);
  if (is(/Web0S|webOS/i)) return 'LG TV';
  if (is(/Tizen/) && is(/TV/i)) return 'Samsung TV';
  if (is(/BRAVIA/i)) return 'Sony TV';
  if (is(/AFT[A-Z]/)) return 'Fire TV';
  if (is(/PlayStation/)) return 'PlayStation';
  if (is(/Xbox/)) return 'Xbox';
  if (is(/SmartTV|SMART-TV|HbbTV|\bTV\b|GoogleTV/i)) return 'TV';
  const browser = is(/Edg\//) ? 'Edge' : is(/Firefox\//) ? 'Firefox' : is(/OPR\//) ? 'Opera' : is(/Chrome\//) ? 'Chrome' : is(/Safari\//) ? 'Safari' : 'Browser';
  const system = is(/iPad/) ? 'iPad' : is(/iPhone/) ? 'iPhone' : is(/Android/) ? 'Android' : is(/Windows/) ? 'Windows' : is(/Mac OS/) ? 'Mac' : is(/CrOS/) ? 'Chromebook' : is(/Linux/) ? 'Linux' : '';
  return system ? `${browser} on ${system}` : browser;
}

const id = screenId();
let media = '';
let state: 'idle' | 'loading' | 'playing' | 'paused' | 'ended' | 'error' = 'idle';
let failure = '';
let hls: Hls | null = null;
let dash: dashjs.MediaPlayerClass | null = null;

function report(extra: object = {}): void {
  const body = JSON.stringify({
    id,
    media,
    state,
    error: failure,
    time: video.currentTime || 0,
    duration: isFinite(video.duration) ? video.duration : 0,
    ...extra,
  });
  fetch('/api/state', { method: 'POST', body }).catch(() => {});
}

function set(next: typeof state, error = ''): void {
  if (!media) return;
  state = next;
  failure = error;
  report();
}

function show(title: string, status: string): void {
  $('title').textContent = title;
  $('status').textContent = status;
  info.hidden = false;
  video.hidden = true;
}

const ready = () => show('Ready', 'Pick a video in the ACast app on your phone.');

function unload(): void {
  media = '';
  state = 'idle';
  start.hidden = true;
  hls?.destroy();
  hls = null;
  dash?.destroy();
  dash = null;
  video.removeAttribute('src');
  video.removeAttribute('poster');
  video.load();
}

function fail(reason: string): void {
  if (!media || state === 'error') return;
  set('error', reason);
  unload();
  show('Could not play this video', reason);
}

function play(): void {
  const p = video.play();
  if (!p) return; // very old browsers
  p.then(
    () => (start.hidden = true),
    (e: Error) => {
      // Browsers don't start sound by themselves until someone pressed something on the page.
      if (e.name !== 'NotAllowedError') return;
      start.hidden = false;
      start.focus();
      set('paused');
    },
  );
}

function load(c: Extract<Command, { type: 'load' }>): void {
  unload();
  media = c.media;
  set('loading');
  document.title = c.title;
  info.hidden = true;
  video.hidden = false;
  if (c.poster) video.poster = c.poster;
  if (c.kind === 'hls' && Hls.isSupported()) {
    const h = (hls = new Hls({ startPosition: c.time > 1 ? c.time : -1 }));
    let recovered = false;
    h.on(Hls.Events.ERROR, (_, data) => {
      if (!data.fatal) return;
      if (data.type === Hls.ErrorTypes.MEDIA_ERROR && !recovered) {
        recovered = true;
        h.recoverMediaError();
        return;
      }
      fail(data.response?.code ? `${data.details} (HTTP ${data.response.code})` : data.details);
    });
    h.loadSource(c.url);
    h.attachMedia(video);
  } else if (c.kind === 'dash') {
    const d = (dash = dashjs.MediaPlayer().create());
    d.on(dashjs.MediaPlayer.events.ERROR, (e) => {
      const error = (e as { error?: { message?: string } | string }).error;
      fail((typeof error === 'object' && error?.message) || String(error));
    });
    d.initialize(video, c.url, false, c.time > 1 ? c.time : undefined);
  } else {
    // A plain file, or HLS in a browser without MediaSource (iPhone), which plays it natively.
    video.src = c.url;
    if (c.time > 1) {
      video.addEventListener('loadedmetadata', () => (video.currentTime = c.time), { once: true });
    }
  }
  play();
}

function onCommand(c: Command): void {
  switch (c.type) {
    case 'load':
      return load(c);
    case 'play':
      return play();
    case 'pause':
      return video.pause();
    case 'seek':
      video.currentTime = c.time;
      return;
    case 'stop':
      unload();
      return ready();
  }
}

video.addEventListener('playing', () => {
  start.hidden = true;
  set('playing');
});
video.addEventListener('waiting', () => set('loading'));
video.addEventListener('pause', () => !video.ended && set('paused'));
video.addEventListener('seeked', () => report());
video.addEventListener('ended', () => {
  set('ended');
  unload();
  ready();
});
video.addEventListener('error', () => {
  if (hls || dash || !video.getAttribute('src')) return; // those report their own
  fail(video.error?.message || 'This browser can’t play the format.');
});
start.addEventListener('click', play);
// Remote controls: OK anywhere plays, when the browser held playback back.
addEventListener('keydown', (ev) => {
  if (!start.hidden && ev.key === 'Enter' && ev.target !== start) play();
});

let connected = false;
const events = new EventSource(`/api/events?id=${id}&name=${encodeURIComponent(deviceName())}`);
events.onopen = () => {
  connected = true;
  // "fresh": after a reload nothing plays here any more, so the app should not go on thinking so.
  if (media) report();
  else {
    report({ fresh: true });
    if (info.hidden || $('title').textContent !== 'Could not play this video') ready();
  }
};
events.onerror = () => {
  if (!media) show(connected ? 'Phone disconnected' : 'ACast', 'Open the ACast app on your phone. This page connects by itself.');
};
events.onmessage = (ev) => onCommand(JSON.parse(ev.data) as Command);

let ticks = 0;
setInterval(() => {
  // The app treats a screen that stays silent as switched off.
  if (state === 'playing' || ++ticks % 10 === 0) report();
}, 1000);
