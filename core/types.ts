export type MediaKind = 'hls' | 'dash' | 'progressive';

export type HlsSegmentFormat = 'ts' | 'fmp4' | 'aac';

/** Where a candidate URL was discovered. */
export type CandidateSource = 'element' | 'fetch' | 'xhr' | 'webRequest' | 'resource';

/** A media URL that could be handed to a Cast receiver. */
export interface Candidate {
  url: string;
  kind: MediaKind;
  /** true = HLS master playlist / DASH manifest; false = HLS media playlist; undefined = unknown. */
  isMaster?: boolean;
  hlsSegmentFormat?: HlsSegmentFormat;
  /** Total length in seconds for on-demand streams (undefined: live or not known yet). Used to match players. */
  duration?: number;
  source: CandidateSource;
  seenAt: number;
}

/** Everything the sender needs to start playback on the TV. */
export interface CastRequest {
  url: string;
  kind: MediaKind;
  contentType: string;
  hlsSegmentFormat?: HlsSegmentFormat;
  currentTime: number;
  isLive: boolean;
  title: string;
  poster?: string;
  /** Origin of the page the video came from (for the compatibility report). */
  pageUrl?: string;
}

/** Messages exchanged between frames and between extension worlds via window.postMessage. */
export type BridgeMessage =
  | { tag: string; type: 'manifest'; url: string; kind: MediaKind }
  | { tag: string; type: 'cast-request'; req: CastRequest };
