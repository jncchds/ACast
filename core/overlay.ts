import { APP_ID } from './ids';

export interface ToastAction {
  label: string;
  title?: string;
  onClick: () => void;
}

export type ButtonState = 'ready' | 'warn' | 'unknown' | 'busy' | 'casting' | 'error';

const CAST_ICON = `<svg viewBox="0 0 24 24" aria-hidden="true"><path fill="currentColor" d="M21 3H3a2 2 0 0 0-2 2v3h2V5h18v14h-7v2h7a2 2 0 0 0 2-2V5a2 2 0 0 0-2-2ZM1 18v3h3a3 3 0 0 0-3-3Zm0-4v2a5 5 0 0 1 5 5h2a7 7 0 0 0-7-7Zm0-4v2a9 9 0 0 1 9 9h2A11 11 0 0 0 1 10Z"/></svg>`;

const CSS = `
:host { all: initial; }
.layer { position: fixed; inset: 0; pointer-events: none; z-index: 2147483647; }
button.cast {
  position: fixed; width: 36px; height: 36px; padding: 7px; border: 0; border-radius: 50%;
  background: rgba(20,20,20,.62); color: #fff; cursor: pointer; pointer-events: auto;
  opacity: .7; transition: opacity .15s, background .15s; box-sizing: border-box;
  display: none; touch-action: manipulation;
}
button.cast:hover, button.cast:focus-visible { opacity: 1; background: rgba(20,20,20,.85); }
button.cast svg { width: 22px; height: 22px; display: block; }
button.cast[data-state="unknown"] { color: #bbb; }
button.cast[data-state="warn"] { color: #fdd663; }
button.cast[data-state="busy"] { animation: pulse 1s infinite; }
button.cast[data-state="casting"] { color: #8ab4f8; opacity: 1; }
button.cast[data-state="error"] { color: #f28b82; }
@keyframes pulse { 50% { opacity: .35; } }
.dock { position: fixed; left: 50%; bottom: 24px; transform: translateX(-50%);
  display: flex; flex-direction: column; gap: 8px; align-items: center; }
.toasts { display: flex; flex-direction: column; gap: 8px; align-items: center; max-width: min(92vw, 480px); }
.toast { pointer-events: auto; background: #202124; color: #e8eaed; font: 14px/1.4 system-ui, sans-serif;
  padding: 10px 14px; border-radius: 8px; box-shadow: 0 2px 10px rgba(0,0,0,.4);
  display: flex; gap: 12px; align-items: center; }
.toast.choice { flex-wrap: wrap; }
.toast.choice span { flex-basis: 100%; }
.toast button { font: 600 14px system-ui, sans-serif; color: #8ab4f8; background: none; border: 0;
  cursor: pointer; padding: 4px 6px; white-space: nowrap; }
`;

interface Entry {
  video: HTMLVideoElement;
  button: HTMLButtonElement;
}

export interface Overlay {
  attach(video: HTMLVideoElement): void;
  setState(video: HTMLVideoElement, state: ButtonState, title?: string): void;
  toast(text: string, actions?: ToastAction | ToastAction[], timeoutMs?: number): void;
  /** Show an element at the bottom of the page, below the toasts. */
  dock(element: HTMLElement): void;
  refresh(): void;
}

/** One shadow root per frame holds all cast buttons and toasts, positioned over their videos. */
export function createOverlay(onCast: (video: HTMLVideoElement) => void, onFirstVisible: () => void): Overlay {
  const host = document.createElement(`${APP_ID.replace(/\./g, '-')}-overlay`);
  const root = host.attachShadow({ mode: 'closed' });
  root.innerHTML = `<style>${CSS}</style><div class="layer"><div class="dock"><div class="toasts"></div></div></div>`;
  const layer = root.querySelector('.layer') as HTMLDivElement;
  const toasts = root.querySelector('.toasts') as HTMLDivElement;
  const entries = new Map<HTMLVideoElement, Entry>();
  let seenVisible = false;

  const mount = () => {
    // In fullscreen only the fullscreen element's subtree is rendered, so move the layer there.
    const fs = document.fullscreenElement;
    const parent = fs && !(fs instanceof HTMLVideoElement) ? fs : document.documentElement;
    if (host.parentNode !== parent) parent.appendChild(host);
  };

  const position = (e: Entry) => {
    const v = e.video;
    const r = v.getBoundingClientRect();
    const visible =
      v.isConnected &&
      r.width >= 160 &&
      r.height >= 90 &&
      r.bottom > 0 &&
      r.right > 0 &&
      r.top < innerHeight &&
      r.left < innerWidth &&
      getComputedStyle(v).visibility !== 'hidden';
    if (!visible) {
      e.button.style.display = 'none';
      return;
    }
    e.button.style.display = 'block';
    e.button.style.top = `${Math.max(r.top, 0) + 8}px`;
    e.button.style.left = `${Math.min(r.right, innerWidth) - 44}px`;
    if (!seenVisible) {
      seenVisible = true;
      onFirstVisible();
    }
  };

  let scheduled = false;
  const refresh = () => {
    if (scheduled) return;
    scheduled = true;
    requestAnimationFrame(() => {
      scheduled = false;
      mount();
      for (const [v, e] of entries) {
        if (!v.isConnected) {
          e.button.remove();
          entries.delete(v);
          continue;
        }
        position(e);
      }
    });
  };

  addEventListener('scroll', refresh, { capture: true, passive: true });
  addEventListener('resize', refresh, { passive: true });
  document.addEventListener('fullscreenchange', refresh);
  setInterval(refresh, 500);

  const swallow = (ev: Event) => {
    ev.stopPropagation();
    ev.stopImmediatePropagation();
  };

  return {
    attach(video) {
      if (entries.has(video)) return;
      const button = document.createElement('button');
      button.className = 'cast';
      button.dataset.state = 'unknown';
      button.title = 'Cast to TV (ACast)';
      button.setAttribute('aria-label', 'Cast to TV');
      button.innerHTML = CAST_ICON;
      // Keep players from treating our click as "toggle pause".
      for (const t of ['pointerdown', 'pointerup', 'mousedown', 'mouseup', 'touchstart', 'touchend', 'dblclick']) {
        button.addEventListener(t, swallow);
      }
      button.addEventListener('click', (ev) => {
        swallow(ev);
        ev.preventDefault();
        onCast(video);
      });
      layer.appendChild(button);
      entries.set(video, { video, button });
      refresh();
    },
    setState(video, state, title) {
      const e = entries.get(video);
      if (!e) return;
      e.button.dataset.state = state;
      if (title) e.button.title = title;
    },
    toast(text, actions, timeoutMs = 5000) {
      mount();
      const list = actions ? (Array.isArray(actions) ? actions : [actions]) : [];
      // Replace rather than stack: a repeated message, or an older question of the "pick one" kind.
      for (const old of [...toasts.children] as HTMLElement[]) {
        if (old.dataset.text === text || (list.length > 1 && old.classList.contains('choice'))) old.remove();
      }
      const el = document.createElement('div');
      el.dataset.text = text;
      el.className = 'toast';
      const span = document.createElement('span');
      span.textContent = text;
      el.appendChild(span);
      if (list.length > 1) el.classList.add('choice');
      for (const action of list) {
        const b = document.createElement('button');
        b.textContent = action.label;
        if (action.title) b.title = action.title;
        b.addEventListener('click', (ev) => {
          swallow(ev);
          el.remove();
          action.onClick();
        });
        el.appendChild(b);
      }
      const close = document.createElement('button');
      close.textContent = '✕';
      close.setAttribute('aria-label', 'Dismiss');
      close.addEventListener('click', () => el.remove());
      el.appendChild(close);
      toasts.appendChild(el);
      if (timeoutMs > 0) setTimeout(() => el.remove(), timeoutMs);
    },
    dock(element) {
      mount();
      root.querySelector('.dock')!.append(element);
    },
    refresh,
  };
}
