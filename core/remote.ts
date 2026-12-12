/** What the TV is playing right now, as far as this page's Cast session knows. */
export interface TvState {
  /** The stream URL we sent. */
  url: string;
  title: string;
  device: string;
  paused: boolean;
  buffering: boolean;
  canPause: boolean;
  canSeek: boolean;
  time: number;
  /** 0 = live or not known yet. */
  duration: number;
  muted: boolean;
  canMute: boolean;
  subtitles: { id: number; label: string }[];
  /** Track id, or null when subtitles are off. */
  activeSubtitle: number | null;
}

/** Remote control for the TV, shown to the user by core/controls.ts. */
export interface TvRemote {
  /** null when nothing is playing on the TV from here. */
  state(): TvState | null;
  onChange(fn: (state: TvState | null) => void): void;
  playPause(): void;
  seek(seconds: number): void;
  mute(): void;
  setSubtitle(id: number | null): void;
  /** Stop playback and disconnect from the TV. */
  stop(): void;
}

let player: cast.framework.RemotePlayer | null = null;
let controller: cast.framework.RemotePlayerController | null = null;
let stoppedAt = 0;
const listeners = new Set<(state: TvState | null) => void>();

/** Start following the TV. Call once, after the Cast context has its options. */
export function attachRemote(): void {
  if (player) return;
  player = new cast.framework.RemotePlayer();
  controller = new cast.framework.RemotePlayerController(player);
  controller.addEventListener(cast.framework.RemotePlayerEventType.ANY_CHANGE, emit);
}

/** true just after the user pressed Stop here, so the end of playback is not reported as a failure. */
export const stoppedByUser = () => Date.now() - stoppedAt < 5000;

function emit(): void {
  const s = state();
  for (const fn of listeners) fn(s);
}

const session = () => cast.framework.CastContext.getInstance().getCurrentSession();
const mediaSession = () => session()?.getMediaSession() ?? null;

function textTracks(): chrome.cast.media.Track[] {
  return (mediaSession()?.media?.tracks ?? []).filter((t) => t.type === chrome.cast.media.TrackType.TEXT);
}

function trackLabel(t: chrome.cast.media.Track, index: number): string {
  if (t.name) return t.name;
  try {
    if (t.language) return new Intl.DisplayNames(undefined, { type: 'language' }).of(t.language) ?? t.language;
  } catch {
    /* not a valid language tag */
  }
  return t.language || `Subtitles ${index + 1}`;
}

function state(): TvState | null {
  if (!player?.isConnected || !player.isMediaLoaded || !player.mediaInfo) return null;
  const subtitles = textTracks().map((t, i) => ({ id: t.trackId, label: trackLabel(t, i) }));
  const active = mediaSession()?.activeTrackIds ?? [];
  const live = player.mediaInfo.streamType === chrome.cast.media.StreamType.LIVE;
  return {
    url: player.mediaInfo.contentId,
    title: player.title || 'Video',
    device: session()?.getCastDevice().friendlyName ?? 'TV',
    paused: player.isPaused,
    buffering: player.playerState === chrome.cast.media.PlayerState.BUFFERING,
    canPause: player.canPause,
    canSeek: player.canSeek && !live && player.duration > 0,
    time: player.currentTime,
    duration: live ? 0 : player.duration || 0,
    muted: player.isMuted,
    canMute: player.canControlVolume,
    subtitles,
    activeSubtitle: subtitles.find((s) => active.includes(s.id))?.id ?? null,
  };
}

/** Drives the TV through the Cast Web Sender SDK. Does nothing until attachRemote(). */
export const webRemote: TvRemote = {
  state,
  onChange: (fn) => void listeners.add(fn),
  playPause: () => controller?.playOrPause(),
  seek(seconds) {
    if (!player) return;
    player.currentTime = Math.min(Math.max(seconds, 0), player.duration || seconds);
    controller?.seek();
  },
  mute: () => controller?.muteOrUnmute(),
  setSubtitle(id) {
    const media = mediaSession();
    if (!media) return;
    const text = new Set(textTracks().map((t) => t.trackId));
    // The list also holds the audio and video tracks in use; leave those alone.
    const ids = (media.activeTrackIds ?? []).filter((t) => !text.has(t));
    if (id !== null) ids.push(id);
    media.editTracksInfo(new chrome.cast.media.EditTracksInfoRequest(ids), emit, (e) => {
      console.warn('[ACast] Could not switch subtitles:', e);
      emit(); // puts the menu back to what the TV really shows
    });
  },
  stop() {
    stoppedAt = Date.now();
    session()?.endSession(true);
  },
};
