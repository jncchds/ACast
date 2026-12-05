/** Project-wide identifiers, all derived from the reverse domain `ua.pp.chds.acast`. */
export const APP_ID = 'ua.pp.chds.acast';

/** Cast custom message namespace (used by the custom receiver in later milestones). */
export const CAST_NAMESPACE = `urn:x-cast:${APP_ID}`;

/** Tag carried by every window.postMessage we send, so we can recognise our own messages. */
export const MSG_TAG = APP_ID;

/** Global flag that prevents the core from being started twice in one frame. */
export const GLOBAL_FLAG = `__${APP_ID.replace(/\./g, '_')}`;
