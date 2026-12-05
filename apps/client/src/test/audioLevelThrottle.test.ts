import { describe, expect, it } from 'vitest';
import { shouldForwardAudioLevel } from '../screens/GuardDashboard';

describe('shouldForwardAudioLevel — 6c throttle', () => {
  it('forwards the first post immediately (lastMs starts at 0)', () => {
    expect(
      shouldForwardAudioLevel({ lastMs: 0, lastRms: -1, lastSpeech: false }, 0.1, false, 1_000),
    ).toBe(true);
  });

  it('does not forward when nothing changed', () => {
    expect(
      shouldForwardAudioLevel({ lastMs: 1_000, lastRms: 0.1, lastSpeech: false }, 0.1, false, 1_100),
    ).toBe(false);
  });

  it('does not forward a level change smaller than 0.02', () => {
    expect(
      shouldForwardAudioLevel({ lastMs: 1_000, lastRms: 0.1, lastSpeech: false }, 0.11, false, 1_300),
    ).toBe(false);
  });

  it('forwards a visible level change after 200 ms', () => {
    expect(
      shouldForwardAudioLevel({ lastMs: 1_000, lastRms: 0.1, lastSpeech: false }, 0.15, false, 1_200),
    ).toBe(true);
  });

  it('holds a visible level change inside the 200 ms window', () => {
    expect(
      shouldForwardAudioLevel({ lastMs: 1_000, lastRms: 0.1, lastSpeech: false }, 0.15, false, 1_100),
    ).toBe(false);
  });

  it('holds a speech flip inside the 200 ms window — the 6c chatter hole', () => {
    // A VAD flag chattering in a noisy room used to re-render the whole
    // app on every flip (~12x/sec). A flip now waits for the gate.
    expect(
      shouldForwardAudioLevel({ lastMs: 1_000, lastRms: 0.1, lastSpeech: false }, 0.1, true, 1_050),
    ).toBe(false);
  });

  it('forwards the held speech flip on the next gated write', () => {
    expect(
      shouldForwardAudioLevel({ lastMs: 1_000, lastRms: 0.1, lastSpeech: false }, 0.1, true, 1_250),
    ).toBe(true);
  });
});
