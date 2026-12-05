import { Capacitor } from '@capacitor/core';
import { create } from 'zustand';
import { persist } from 'zustand/middleware';

export type TabId = 'guard' | 'remote' | 'voice' | 'settings';
export type AppTheme = 'dark' | 'light' | 'system';

interface AppState {
  theme: AppTheme;
  lowPowerGlass: boolean;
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
      // Native (Android WebView): low-power glass is the default. The
      // full glass (refraction lens + blur) is the most expensive thing
      // the phone GPU does, and on a mid-range device it makes the whole
      // app feel slow. The toggle in Settings still turns the full look
      // back on. This only sets the fresh-install default — a stored
      // value from an earlier install wins (persist rehydration).
      lowPowerGlass: Capacitor.isNativePlatform(),
      tab: 'guard',
      onboardingDone: false,
      enrollmentSheetOpen: false,
      setTheme: (theme) => set({ theme }),
      setLowPowerGlass: (lowPowerGlass) => set({ lowPowerGlass }),
      setTab: (tab) => set({ tab }),
      setOnboardingDone: (onboardingDone) => set({ onboardingDone }),
      setEnrollmentSheetOpen: (enrollmentSheetOpen) => set({ enrollmentSheetOpen }),
    }),
    { name: 'sedalock-app' },
  ),
);
