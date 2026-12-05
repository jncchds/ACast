// The ACast cast page (GitHub Pages). Used when a site's Content Security Policy blocks the Cast SDK:
// the extension opens this page with the cast request in the #fragment, and casting runs from here.
import { diagnose, VERDICT_LABEL } from '../../core/diagnose';
import { parseCastRequest } from '../../core/fallback';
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
  const stopBtn = $<HTMLButtonElement>('stop');
  castBtn.addEventListener('click', async () => {
    castBtn.disabled = true;
    $('status').textContent = 'Connecting…';
    try {
      const device = await castMedia(req);
      $('status').textContent = `Casting to ${device}. You can close this tab; playback continues on the TV.`;
      stopBtn.hidden = false;
    } catch (e) {
      $('status').textContent = (e as Error).message === 'Cancelled.' ? '' : (e as Error).message;
    } finally {
      castBtn.disabled = false;
    }
  });
  stopBtn.addEventListener('click', () => {
    cast.framework.CastContext.getInstance().endCurrentSession(true);
    stopBtn.hidden = true;
    $('status').textContent = 'Stopped.';
  });
}
