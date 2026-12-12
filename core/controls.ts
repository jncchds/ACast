import type { TvRemote, TvState } from './remote';

const ICONS = {
  play: 'M8 5v14l11-7z',
  pause: 'M6 5h4v14H6zM14 5h4v14h-4z',
  back: 'M11 18V6l-8.5 6zM20 18V6l-8.5 6z',
  forward: 'M4 18l8.5-6L4 6zM13 6v12l8.5-6z',
  volume: 'M3 9v6h4l5 5V4L7 9zM16.5 12A4.5 4.5 0 0 0 14 8v8a4.5 4.5 0 0 0 2.5-4z',
  muted: 'M3 9v6h4l5 5V4L7 9zM21 9.4 19.6 8 17 10.6 14.4 8 13 9.4l2.6 2.6L13 14.6l1.4 1.4 2.6-2.6 2.6 2.6 1.4-1.4-2.6-2.6z',
  stop: 'M6 6h12v12H6z',
};

const CSS = `
:host { all: initial; display: block; pointer-events: auto; width: min(92vw, 460px); color-scheme: dark; }
:host([hidden]) { display: none; }
.panel { background: #202124; color: #e8eaed; font: 13px/1.4 system-ui, sans-serif; padding: 10px 14px;
  border-radius: 12px; box-shadow: 0 2px 10px rgba(0,0,0,.4); }
.row { display: flex; align-items: center; gap: 4px; }
.title { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-weight: 600; }
.where { color: #9aa0a6; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.time { color: #9aa0a6; font-variant-numeric: tabular-nums; white-space: nowrap; }
.gap { flex: 1; }
[hidden] { display: none !important; }
button { flex: none; width: 36px; height: 36px; padding: 7px; border: 0; border-radius: 50%; background: none;
  color: inherit; font: inherit; cursor: pointer; box-sizing: border-box; touch-action: manipulation; }
button:hover { background: #3c4043; }
button:disabled { opacity: .4; cursor: default; background: none; }
button:focus-visible, input:focus-visible, select:focus-visible { outline: 2px solid #8ab4f8; outline-offset: 1px; }
button svg { width: 22px; height: 22px; display: block; fill: currentColor; }
input { flex: 1; min-width: 0; margin: 0 8px; accent-color: #8ab4f8; cursor: pointer; }
select { max-width: 150px; min-width: 0; font: inherit; color: inherit; background: #3c4043; border: 0; border-radius: 6px; padding: 5px; }
`;

function formatTime(seconds: number): string {
  const s = Math.max(0, Math.floor(seconds));
  const h = Math.floor(s / 3600);
  const mm = String(Math.floor(s / 60) % 60);
  const ss = String(s % 60).padStart(2, '0');
  return h ? `${h}:${mm.padStart(2, '0')}:${ss}` : `${mm}:${ss}`;
}

export interface Controls {
  element: HTMLElement;
  update(state: TvState | null): void;
}

/** Playback controls for the TV. Hidden while nothing plays. Used in the page overlay and on the cast page. */
export function createControls(remote: TvRemote, onDismiss?: () => void): Controls {
  const host = document.createElement('div');
  host.hidden = true;
  const root = host.attachShadow({ mode: 'closed' });
  // Constructed sheets and createElement keep working on pages whose CSP forbids inline styles.
  const sheet = new CSSStyleSheet();
  sheet.replaceSync(CSS);
  root.adoptedStyleSheets = [sheet];

  const el = <K extends keyof HTMLElementTagNameMap>(tag: K, className = ''): HTMLElementTagNameMap[K] => {
    const e = document.createElement(tag);
    e.className = className;
    return e;
  };
  const setIcon = (b: HTMLButtonElement, icon: keyof typeof ICONS, label: string) => {
    if (b.title === label) return;
    b.title = label;
    b.setAttribute('aria-label', label);
    b.querySelector('path')!.setAttribute('d', ICONS[icon]);
  };
  const button = (icon: keyof typeof ICONS, label: string, onClick: () => void) => {
    const b = el('button');
    b.type = 'button';
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('aria-hidden', 'true');
    svg.appendChild(document.createElementNS('http://www.w3.org/2000/svg', 'path'));
    b.appendChild(svg);
    setIcon(b, icon, label);
    b.addEventListener('click', onClick);
    return b;
  };
  const row = (...children: HTMLElement[]) => {
    const r = el('div', 'row');
    r.append(...children);
    return r;
  };
  const skip = (seconds: number) => () => {
    const s = remote.state();
    if (s) remote.seek(s.time + seconds);
  };

  const title = el('div', 'title');
  const where = el('div', 'where');
  const time = el('span', 'time');
  const total = el('span', 'time');
  const slider = el('input');
  slider.type = 'range';
  slider.min = '0';
  slider.step = '1';
  slider.setAttribute('aria-label', 'Position');
  const playPause = button('pause', 'Pause', () => remote.playPause());
  const back = button('back', 'Back 10 seconds', skip(-10));
  const forward = button('forward', 'Forward 30 seconds', skip(30));
  const mute = button('volume', 'Mute', () => remote.mute());
  const stop = button('stop', 'Stop casting', () => remote.stop());
  const subtitles = el('select');
  subtitles.title = 'Subtitles';
  subtitles.setAttribute('aria-label', 'Subtitles');
  const head = row(title);
  if (onDismiss) {
    const hide = el('button');
    hide.type = 'button';
    hide.textContent = '✕';
    hide.title = 'Hide controls (the Cast button brings them back)';
    hide.setAttribute('aria-label', 'Hide controls');
    hide.addEventListener('click', onDismiss);
    head.append(hide);
  }
  const seekRow = row(time, slider, total);
  const panel = el('div', 'panel');
  panel.setAttribute('role', 'group');
  panel.setAttribute('aria-label', 'TV playback');
  panel.append(head, where, seekRow, row(back, playPause, forward, el('span', 'gap'), subtitles, mute, stop));
  root.append(panel);

  // Keep the page's player from reacting to our clicks and keys (space, arrows, …).
  for (const t of ['pointerdown', 'pointerup', 'mousedown', 'mouseup', 'touchstart', 'touchend', 'click', 'dblclick', 'keydown', 'keyup', 'keypress']) {
    host.addEventListener(t, (ev) => ev.stopPropagation());
  }

  let dragging = false;
  slider.addEventListener('input', () => {
    dragging = true;
    time.textContent = formatTime(Number(slider.value));
  });
  slider.addEventListener('change', () => {
    dragging = false;
    remote.seek(Number(slider.value));
  });
  subtitles.addEventListener('change', () => remote.setSubtitle(subtitles.value ? Number(subtitles.value) : null));

  let trackKey = '';
  return {
    element: host,
    update(s) {
      host.hidden = !s;
      if (!s) {
        dragging = false;
        return;
      }
      title.textContent = s.title;
      title.title = s.title;
      where.textContent = `${s.buffering ? 'Buffering' : s.paused ? 'Paused' : 'Playing'} on ${s.device}`;
      setIcon(playPause, s.paused ? 'play' : 'pause', s.paused ? 'Play' : 'Pause');
      playPause.disabled = !s.canPause;
      setIcon(mute, s.muted ? 'muted' : 'volume', s.muted ? 'Unmute' : 'Mute');
      mute.hidden = !s.canMute;

      seekRow.hidden = !s.duration;
      back.hidden = forward.hidden = !s.canSeek;
      slider.disabled = !s.canSeek;
      if (!dragging) {
        slider.max = String(Math.floor(s.duration));
        slider.value = String(Math.floor(s.time));
        slider.setAttribute('aria-valuetext', formatTime(s.time));
        time.textContent = formatTime(s.time);
      }
      total.textContent = formatTime(s.duration);

      // Rebuild the menu only when the tracks change, so it doesn't close under the user.
      const key = JSON.stringify(s.subtitles);
      if (key !== trackKey) {
        trackKey = key;
        subtitles.replaceChildren(
          ...[{ id: '', label: 'Subtitles off' }, ...s.subtitles].map((t) => {
            const o = el('option');
            o.value = String(t.id);
            o.textContent = t.label;
            return o;
          }),
        );
      }
      subtitles.hidden = !s.subtitles.length;
      subtitles.value = s.activeSubtitle === null ? '' : String(s.activeSubtitle);
    },
  };
}
