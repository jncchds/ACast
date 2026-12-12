import { diagnose, VERDICT_LABEL } from './diagnose';
import type { CastRequest } from './types';

/** Outcome of cast attempts on this page, for the compatibility log (COMPAT.md). */
interface Entry {
  req: CastRequest;
  outcome: string;
  at: Date;
}

const entries = new Map<string, Entry>();

export function recordOutcome(req: CastRequest, outcome: string): void {
  entries.set(req.url, { req, outcome, at: new Date() });
  void rowFor(req, outcome, new Date()).then((row) => console.info(`[ACast] compat row:\n${row}`));
}

function host(url: string | undefined): string {
  try {
    return url ? new URL(url).hostname.replace(/^www\./, '') : '?';
  } catch {
    return '?';
  }
}

async function rowFor(req: CastRequest, outcome: string, at: Date): Promise<string> {
  const d = await diagnose(req.url, req.kind);
  const verdict = `${VERDICT_LABEL[d.verdict]}${d.approximate ? ' (approx.)' : ''}`;
  const cells = [
    at.toISOString().slice(0, 10),
    host(req.pageUrl ?? location.origin),
    req.kind.toUpperCase() + (req.hlsSegmentFormat ? `/${req.hlsSegmentFormat}` : ''),
    host(req.url),
    verdict,
    outcome,
    '',
  ];
  return `| ${cells.map((c) => c.replace(/\|/g, '\\|')).join(' | ')} |`;
}

/** Markdown rows for every cast attempt on this page; paste them into COMPAT.md. */
export async function report(): Promise<string> {
  const rows = await Promise.all([...entries.values()].map((e) => rowFor(e.req, e.outcome, e.at)));
  return rows.join('\n');
}
