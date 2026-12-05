/**
 * R2 §2 — throttled audio-level forwarding with a REAL pending slot.
 *
 * The native guard posts an audio level ~12x/sec while listening. Every
 * post used to write to the guard store twice (level, then speech), and
 * each write re-rendered the whole app tree. Two rules now govern the
 * path from a native post to a store write:
 *
 * 1. At most one forwarded write per 200 ms, and only when something
 *    actually changed (rms moved >= 0.02 or the speech flag flipped) —
 *    decided by the pure `shouldForwardAudioLevel` predicate below.
 * 2. A speech flip that arrives inside the window is NEVER dropped: the
 *    LATEST value is kept in a pending slot and a timer forwards it at
 *    the first allowed moment (last forwarded write + 200 ms), even if
 *    the audio stream then goes quiet and no further post arrives. A
 *    later in-window flip overwrites the slot, so a rapid true/false
 *    chatter coalesces into a single delayed write carrying the last
 *    value. Level-only changes inside the window are still dropped —
 *    the level is lossy by nature; only the speech flag gets the slot.
 *
 * The lock decision never depends on any of this: isSpeech only drives
 * the aurora glow / level indicator, and the native engine remains the
 * security decision reference.
 */

export interface AudioLevelThrottleState {
  lastMs: number;
  lastRms: number;
  lastSpeech: boolean;
}

/**
 * Pure gate decision (tested in audioLevelThrottle.test.ts): forward a
 * native audio-level post to the guard store at most once per 200 ms,
 * and only when something actually changed. The first post is immediate
 * (lastMs starts at 0).
 */
export function shouldForwardAudioLevel(
  prev: AudioLevelThrottleState,
  rms: number,
  speech: boolean,
  nowMs: number,
): boolean {
  const speechChanged = speech !== prev.lastSpeech;
  const levelChanged = Math.abs(rms - prev.lastRms) >= 0.02;
  return (speechChanged || levelChanged) && nowMs - prev.lastMs >= 200;
}

export interface AudioForward {
  rms: number;
  speech: boolean;
}

export interface AudioLevelGateOptions {
  /** Throttle window in ms. Default 200. */
  windowMs?: number;
  /** Clock source (injectable for tests). Default `Date.now`. */
  now?: () => number;
  /** Timer setter (injectable for tests). Default `setTimeout`. The
   * handle type is deliberately `unknown`: Node's `setTimeout` returns
   * a `Timeout` while the DOM one returns a `number`, and the gate
   * never inspects the handle — it only passes it back to `clearTimer`. */
  setTimer?: (handler: () => void, timeoutMs: number) => unknown;
  /** Timer clearer (injectable for tests). Default `clearTimeout`. */
  clearTimer?: (id: unknown) => void;
}

export interface AudioLevelGate {
  /** Feed one native audio-level post through the gate. */
  post: (rms: number, speech: boolean) => void;
  /** Deliver the pending value immediately, if one is queued. */
  flush: () => void;
  /** Drop the pending value without delivering it. */
  cancel: () => void;
  /** Forget the throttle baseline (fresh start forwards immediately). */
  reset: () => void;
  /** The currently queued value, or null when nothing is pending. */
  getPending: () => AudioForward | null;
}

const INITIAL_THROTTLE: AudioLevelThrottleState = { lastMs: 0, lastRms: -1, lastSpeech: false };

export function createAudioLevelGate(
  onForward: (forward: AudioForward) => void,
  options: AudioLevelGateOptions = {},
): AudioLevelGate {
  const windowMs = options.windowMs ?? 200;
  const now = options.now ?? Date.now;
  const setTimer: (handler: () => void, timeoutMs: number) => unknown =
    options.setTimer ?? ((handler, timeoutMs) => setTimeout(handler, timeoutMs));
  const clearTimer: (id: unknown) => void =
    options.clearTimer ?? ((id) => clearTimeout(id as ReturnType<typeof setTimeout>));

  let prev: AudioLevelThrottleState = { ...INITIAL_THROTTLE };
  let pending: AudioForward | null = null;
  let timer: unknown = null;

  const forward = (rms: number, speech: boolean, atMs: number) => {
    prev = { lastMs: atMs, lastRms: rms, lastSpeech: speech };
    onForward({ rms, speech });
  };

  const clearPendingTimer = () => {
    if (timer !== null) {
      clearTimer(timer);
      timer = null;
    }
  };

  return {
    post(rms: number, speech: boolean) {
      const atMs = now();
      if (shouldForwardAudioLevel(prev, rms, speech, atMs)) {
        // A direct forward supersedes anything queued — the queued
        // value is older than this post.
        clearPendingTimer();
        pending = null;
        forward(rms, speech, atMs);
        return;
      }
      if (speech !== prev.lastSpeech) {
        // Deferred flip: keep the LATEST value in the pending slot.
        pending = { rms, speech };
        if (timer === null) {
          // One timer is enough — it flushes whatever the slot holds
          // when it fires, so later in-window flips need no reschedule.
          const delayMs = Math.max(0, prev.lastMs + windowMs - atMs);
          timer = setTimer(() => {
            timer = null;
            const queued = pending;
            pending = null;
            if (queued !== null) {
              forward(queued.rms, queued.speech, now());
            }
          }, delayMs);
        }
      }
      // Otherwise the speech flag is unchanged inside the window (a
      // level-only change): dropped on purpose — the level is lossy.
    },

    flush() {
      clearPendingTimer();
      const queued = pending;
      pending = null;
      if (queued !== null) {
        forward(queued.rms, queued.speech, now());
      }
    },

    cancel() {
      clearPendingTimer();
      pending = null;
    },

    reset() {
      clearPendingTimer();
      pending = null;
      prev = { ...INITIAL_THROTTLE };
    },

    getPending() {
      return pending;
    },
  };
}
