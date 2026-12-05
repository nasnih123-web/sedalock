/**
 * R2 §2 — the audio-level gate's pending slot (lib/audioLevelGate.ts).
 *
 * Proves, with a manual clock + manual timers (fully deterministic, no
 * fake-timer globals): rapid true/false speech toggles are coalesced
 * into one delayed write (no render storm), the LAST value is never
 * lost even when the stream then goes quiet, and it is delivered within
 * the 200 ms throttle window (at the first allowed moment).
 */
import { describe, expect, it } from 'vitest';
import { createAudioLevelGate } from '../lib/audioLevelGate';
import type { AudioForward } from '../lib/audioLevelGate';
import { useGuardStore } from '../store/useGuardStore';

function createManualTime(startMs = 1_000) {
  let nowMs = startMs;
  let nextId = 1;
  const timers = new Map<number, { at: number; fn: () => void }>();
  return {
    now: () => nowMs,
    // Move the clock WITHOUT firing timers: simulates a post being
    // processed before a due timer callback runs (the event loop was
    // busy) — the race in which a direct forward supersedes a queued
    // flip instead of the timer flushing it first.
    setNow: (ms: number) => {
      nowMs = ms;
    },
    setTimer: (fn: () => void, ms: number) => {
      const id = nextId++;
      timers.set(id, { at: nowMs + ms, fn });
      return id;
    },
    clearTimer: (id: unknown) => {
      timers.delete(id as number);
    },
    advance: (ms: number) => {
      nowMs += ms;
      // Fire due timers in scheduled order. A flush schedules nothing
      // new, so one pass over the due set is enough.
      const due = [...timers.entries()]
        .filter(([, timer]) => timer.at <= nowMs)
        .sort((a, b) => a[1].at - b[1].at);
      for (const [id, timer] of due) {
        timers.delete(id);
        timer.fn();
      }
    },
  };
}

function createGate() {
  const time = createManualTime();
  const forwards: AudioForward[] = [];
  const gate = createAudioLevelGate((forward) => forwards.push(forward), {
    now: time.now,
    setTimer: time.setTimer,
    clearTimer: time.clearTimer,
  });
  return { time, forwards, gate };
}

describe('createAudioLevelGate — pending speech slot (R2 §2)', () => {
  it('coalesces rapid true/false toggles into one delayed write carrying the last value', () => {
    const { time, forwards, gate } = createGate();
    gate.post(0.1, true); // first post forwards immediately
    expect(forwards).toEqual([{ rms: 0.1, speech: true }]);

    time.advance(50);
    gate.post(0.1, false);
    time.advance(50);
    gate.post(0.1, true);
    time.advance(50);
    gate.post(0.1, false);
    // Three flips inside the window: no render storm — nothing more
    // forwarded yet, and the slot holds the latest value.
    expect(forwards).toHaveLength(1);
    expect(gate.getPending()).toEqual({ rms: 0.1, speech: false });

    // The stream goes quiet (no further posts) — the last value is
    // still delivered by the pending slot.
    time.advance(500);
    expect(forwards).toHaveLength(2);
    expect(forwards[1]).toEqual({ rms: 0.1, speech: false });
    expect(gate.getPending()).toBeNull();
  });

  it('delivers the queued flip within the 200 ms window, at the first allowed moment', () => {
    const { time, forwards, gate } = createGate();
    gate.post(0.1, true); // forwarded at t=1000
    time.advance(50);
    gate.post(0.1, false); // queued, due at t=1200
    expect(forwards).toHaveLength(1);

    time.advance(149); // t=1199 — not yet
    expect(forwards).toHaveLength(1);
    time.advance(1); // t=1200 — the first allowed moment
    expect(forwards).toHaveLength(2);
    expect(forwards[1]).toEqual({ rms: 0.1, speech: false });
  });

  it('a direct forward supersedes a queued flip (no stale delivery later)', () => {
    const { time, forwards, gate } = createGate();
    gate.post(0.1, true); // t=1000
    time.advance(50);
    gate.post(0.1, false); // queued, timer due at t=1200
    // The window has elapsed (t=1250) but the due timer callback has
    // not run yet — the post is processed first and supersedes the
    // queued value instead of the timer flushing it.
    time.setNow(1_250);
    gate.post(0.3, true); // direct forward; the queued `false` is older
    expect(forwards).toHaveLength(2);
    expect(forwards[1]).toEqual({ rms: 0.3, speech: true });
    expect(gate.getPending()).toBeNull();

    time.advance(500);
    expect(forwards).toHaveLength(2);
  });

  it('cancel() drops the queued flip (guard stopped)', () => {
    const { time, forwards, gate } = createGate();
    gate.post(0.1, true);
    time.advance(50);
    gate.post(0.1, false);
    gate.cancel();
    expect(gate.getPending()).toBeNull();

    time.advance(500);
    expect(forwards).toHaveLength(1);
  });

  it('flush() delivers the queued flip immediately', () => {
    const { time, forwards, gate } = createGate();
    gate.post(0.1, true);
    time.advance(50);
    gate.post(0.1, false);
    gate.flush();
    expect(forwards).toHaveLength(2);
    expect(forwards[1]).toEqual({ rms: 0.1, speech: false });

    time.advance(500);
    expect(forwards).toHaveLength(2);
  });

  it('level-only changes inside the window are dropped, not queued', () => {
    const { time, forwards, gate } = createGate();
    gate.post(0.1, false); // forwarded at t=1000
    time.advance(50);
    gate.post(0.15, false); // visible level change, but inside the window and speech unchanged
    expect(gate.getPending()).toBeNull();

    time.advance(500);
    expect(forwards).toHaveLength(1);

    // After the window the same level change forwards normally.
    gate.post(0.15, false);
    expect(forwards).toHaveLength(2);
    expect(forwards[1]).toEqual({ rms: 0.15, speech: false });
  });

  it('reset() restores the immediate first forward after a stop', () => {
    const { time, forwards, gate } = createGate();
    gate.post(0.1, true);
    time.advance(50);
    gate.post(0.1, false); // queued
    gate.reset();
    expect(gate.getPending()).toBeNull();

    // A fresh start forwards immediately again.
    gate.post(0.2, true);
    expect(forwards).toHaveLength(2);
    expect(forwards[1]).toEqual({ rms: 0.2, speech: true });
  });
});

describe('useGuardStore.setAudio — one write per audio event (R2 §2)', () => {
  it('writes audioLevel + isSpeech together', () => {
    useGuardStore.getState().setAudio(0.42, true);
    const state = useGuardStore.getState();
    expect(state.audioLevel).toBe(0.42);
    expect(state.isSpeech).toBe(true);
  });
});
