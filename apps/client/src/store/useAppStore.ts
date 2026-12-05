import { create } from 'zustand';
import { persist } from 'zustand/middleware';

export type TabId = 'guard' | 'remote' | 'voice' | 'settings';
export type AppTheme = 'dark' | 'light' | 'system';

interface AppState {
  theme: AppTheme;
  lowPowerGlass: boolean;
  /**
   * R2 §1 — explicit-choice marker for `lowPowerGlass`. True only when
   * the user flipped the low-power toggle in Settings (the ONLY caller
   * of `setLowPowerGlass`). It is what lets the v0 → v1 migration tell
   * an imposed value apart from a chosen one.
   */
  lowPowerGlassChosen: boolean;
  tab: TabId;
  onboardingDone: boolean;
  enrollmentSheetOpen: boolean;
  setTheme: (theme: AppTheme) => void;
  setLowPowerGlass: (value: boolean) => void;
  setTab: (tab: TabId) => void;
  setOnboardingDone: (value: boolean) => void;
  setEnrollmentSheetOpen: (open: boolean) => void;
}

export const useAppStore = create<AppState>()(
  persist(
    (set) => ({
      theme: 'dark',
      // R2 §1 — the original Glisse look is non-violable: full glass is
      // the default for a fresh install (false). The d44db534 build made
      // low-power glass the default on native; that imposed value must
      // not be mistaken for a user choice (see `migrate` below).
      lowPowerGlass: false,
      lowPowerGlassChosen: false,
      tab: 'guard',
      onboardingDone: false,
      enrollmentSheetOpen: false,
      setTheme: (theme) => set({ theme }),
      // The Settings toggle is the only caller, so calling this setter
      // IS an explicit user choice — the choice is recorded alongside
      // the value, in the same write.
      setLowPowerGlass: (lowPowerGlass) => set({ lowPowerGlass, lowPowerGlassChosen: true }),
      setTab: (tab) => set({ tab }),
      setOnboardingDone: (onboardingDone) => set({ onboardingDone }),
      setEnrollmentSheetOpen: (enrollmentSheetOpen) => set({ enrollmentSheetOpen }),
    }),
    {
      name: 'sedalock-app',
      version: 1,
      migrate: (persistedState, version) => {
        const state = persistedState as Partial<AppState> | undefined;
        if (state === undefined) {
          return persistedState as AppState;
        }
        // R2 §1 migration (v0 → v1): the d44db534 build defaulted
        // `lowPowerGlass` to true on native and persisted that imposed
        // value for fresh installs, with no record of whether the user
        // chose it. A stored `true` with no explicit-choice marker is
        // treated as imposed and reset to the original default (false);
        // a stored value WITH the marker is a real user choice and is
        // kept exactly as stored. Known edge: a user who explicitly
        // enabled low-power BEFORE the marker existed also has no marker
        // and is reset once — they can re-enable it with one tap in
        // Settings, and from then on the marker protects their choice.
        if ((version ?? 0) < 1 && state.lowPowerGlass === true && state.lowPowerGlassChosen !== true) {
          return { ...state, lowPowerGlass: false } as AppState;
        }
        return state as AppState;
      },
    },
  ),
);
