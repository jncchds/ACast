import type { TvRemote } from '../remote';
import type { PlaybackReport } from '../sender';
import type { CastRequest } from '../types';

/** Where a cast request ends up: the web Cast SDK, the Android app, … */
export interface CastHost {
  /** Warm up (e.g. load the SDK) once a cast button is visible. */
  prepare?(): void;
  /**
   * Cast the request. Called directly from the user's click. Resolves with a short status
   * for the toast ("Casting to Living Room TV"); rejects with an Error ("Cancelled." is silent).
   * Hosts that can follow the TV's media status call onPlayback once it starts or fails.
   */
  cast(req: CastRequest, onPlayback?: PlaybackReport): Promise<string>;
  /** Playback controls, for hosts that can drive the TV from the page. */
  remote?: TvRemote;
  /** true when every frame can cast by itself, so iframes don't hand the request to the top frame. */
  castsInAnyFrame?: boolean;
  /** true when the host can fetch streams for the TV, so a stream the TV can't reach is no problem. */
  relays?: boolean;
}
