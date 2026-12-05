/**
 * R2 §1 — low-power-glass migration (v0 → v1, useAppStore.ts).
 *
 * The d44db534 build defaulted `lowPowerGlass` to true on native and
 * persisted that imposed value for fresh installs, with no record of
 * whether the user chose it. The migration must tell imposed apart from
 * chosen: a stored `true` WITHOUT the explicit-choice marker
 * (`lowPowerGlassChosen`) resets to the original default (false); a
 * stored `true` WITH the marker is a real user choice and is kept.
 *
 * Each test seeds localStorage with a v0 persisted state and imports a
 * fresh copy of the store module, so rehydration + migrate run against
 * exactly that stored state. The two tests together prove rehydration
 * really happened: if the store never rehydrated, the "kept" test would
 * see the initial `false` and fail.
 */
import { beforeEach, describe, expect, it, vi } from 'vitest';

function seedV0StoredState(state: Record<string, unknown>) {
  window.localStorage.setItem(
    'sedalock-app',
    JSON.stringify({
      state: {
        theme: 'dark',
        lowPowerGlass: false,
        tab: 'guard',
        onboardingDone: false,
        enrollmentSheetOpen: false,
        ...state,
      },
      version: 0,
    }),
  );
}

async function importFreshStore() {
  vi.resetModules();
  return import('../store/useAppStore');
}

beforeEach(() => {
  window.localStorage.clear();
  vi.resetModules();
});

describe('lowPowerGlass migration v0 → v1 (R2 §1)', () => {
  it('resets an imposed stored `true` (no choice marker) to false', async () => {
    seedV0StoredState({ lowPowerGlass: true });
    const { useAppStore } = await importFreshStore();
    expect(useAppStore.getState().lowPowerGlass).toBe(false);
    expect(useAppStore.getState().lowPowerGlassChosen).toBe(false);
  });

  it('keeps a stored `true` that carries the explicit-choice marker', async () => {
    seedV0StoredState({ lowPowerGlass: true, lowPowerGlassChosen: true });
    const { useAppStore } = await importFreshStore();
    expect(useAppStore.getState().lowPowerGlass).toBe(true);
    expect(useAppStore.getState().lowPowerGlassChosen).toBe(true);
  });

  it('leaves a stored `false` untouched', async () => {
    seedV0StoredState({ lowPowerGlass: false });
    const { useAppStore } = await importFreshStore();
    expect(useAppStore.getState().lowPowerGlass).toBe(false);
  });

  it('the toggle records the choice marker (fresh install default is false)', async () => {
    const { useAppStore } = await importFreshStore();
    expect(useAppStore.getState().lowPowerGlass).toBe(false);
    expect(useAppStore.getState().lowPowerGlassChosen).toBe(false);
    useAppStore.getState().setLowPowerGlass(true);
    expect(useAppStore.getState().lowPowerGlass).toBe(true);
    expect(useAppStore.getState().lowPowerGlassChosen).toBe(true);
  });
});
