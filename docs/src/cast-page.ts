// The ACast cast page (GitHub Pages). Used when a site's Content Security Policy blocks the Cast SDK:
// the extension opens this page with the cast request in the #fragment, and casting runs from here.
import { createControls } from '../../core/controls';
import { diagnose, VERDICT_LABEL } from '../../core/diagnose';
import { parseCastRequest } from '../../core/fallback';
import { webRemote } from '../../core/remote';
import { castMedia, loadCastSdk } from '../../core/sender';

const $ = <T extends HTMLElement>(id: string) => document.getElementById(id) as T;

function host(url?: string): string {
  try {
    return url ? new URL(url).hostname : 'unknown site';
  } catch {
    return 'unknown site';
  }
}

const req = parseCastRequest(location.hash);
if (!req) {
  $('empty').hidden = false;
} else {
  $('item').hidden = false;
  document.title = `Cast: ${req.title}`;
  $('title').textContent = req.title;
  $('kind').textContent = req.kind.toUpperCase();
  $('from').textContent = `from ${host(req.pageUrl)}`;
  $('url').textContent = req.url;
  if (req.poster) {
    const img = $<HTMLImageElement>('poster');
    img.referrerPolicy = 'no-referrer';
    img.onerror = () => (img.hidden = true);
    img.src = req.poster;
    img.hidden = false;
  }

  // From this page the check is a true cross-site test, like the TV's.
  void diagnose(req.url, req.kind).then((d) => {
    const el = $('verdict');
    el.dataset.verdict = d.verdict;
    el.textContent = `${VERDICT_LABEL[d.verdict]}: ${d.detail}`;
  });

  loadCastSdk().catch((e: Error) => {
    $('status').textContent = e.message;
  });

  const castBtn = $<HTMLButtonElement>('cast');
  let failed = false; // keep the TV's error on screen when the player closes after it
  castBtn.addEventListener('click', async () => {
    castBtn.disabled = true;
    $('status').textContent = 'Connecting…';
    // A fast TV can report back before castMedia() returns.
    let playback: string | null = null;
    failed = false;
    try {
      const device = await castMedia(req, (text, ok) => {
        playback = ok ? `${text} You can close this tab; playback continues.` : text;
        failed = !ok;
        $('status').textContent = playback;
      });
      $('status').textContent = playback ?? `Sent to ${device}. Waiting for it to start…`;
    } catch (e) {
      $('status').textContent = (e as Error).message === 'Cancelled.' ? '' : (e as Error).message;
    } finally {
      castBtn.disabled = false;
    }
  });

  const controls = createControls(webRemote);
  $('controls').append(controls.element);
  let wasPlaying = false;
  webRemote.onChange((s) => {
    controls.update(s);
    if (wasPlaying && !s && !failed) $('status').textContent = 'Playback on the TV has ended.';
    wasPlaying = !!s;
  });
}
