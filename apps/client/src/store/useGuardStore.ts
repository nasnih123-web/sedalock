import { create } from 'zustand';
import type { GuardStatus } from '../bridge/voiceLockPlugin';

export type GuardEventType = 'MATCH_LOCKED' | 'REJECTED_SPEAKER' | 'REJECTED_PHRASE' | 'REJECTED_SPOOF' | 'SERVICE_STOPPED';

export interface GuardLastEvent {
  type: GuardEventType;
  score?: number;
  transcript?: string;
}

interface GuardState {
  guard: GuardStatus | null;
  isListening: boolean;
  isSpeech: boolean;
  audioLevel: number;
  lastEvent: GuardLastEvent | null;
  setGuard: (guard: GuardStatus | null) => void;
  setListening: (isListening: boolean) => void;
  setSpeech: (isSpeech: boolean) => void;
  setAudioLevel: (audioLevel: number) => void;
  /**
   * R2 §2 — one write per audio event: level + speech in a single
   * `set`, so subscribers are notified once instead of twice (two
   * separate `setAudioLevel`/`setSpeech` calls used to notify twice and
   * cause two render passes). The individual setters stay for the
   * stop path and other single-field writes.
   */
  setAudio: (audioLevel: number, isSpeech: boolean) => void;
  setLastEvent: (lastEvent: GuardLastEvent | null) => void;
}

// وضعیت نگهبان، وضعیتِ سطحِ دستگاه است، نه نشست: اثر صدا، دسترسی‌ها
// و پیکربندی قفل در TrustStore بومی و سیستم‌عامل زندگی می‌کنند. خروج
// (useAuthStore.logout) فقط توکن‌ها را پاک می‌کند و هرگز این استور را
// خالی نمی‌کند — پس این استور نه persisted است و نه تابعی برای
// پاک‌کردن هنگام خروج دارد؛ داشبورد با هر mount، وضعیت تازه را از
// getGuardStatus می‌خواند.
export const useGuardStore = create<GuardState>()((set) => ({
  guard: null,
  isListening: false,
  isSpeech: false,
  audioLevel: 0,
  lastEvent: null,
  setGuard: (guard) => set({ guard }),
  setListening: (isListening) => set({ isListening }),
  setSpeech: (isSpeech) => set({ isSpeech }),
  setAudioLevel: (audioLevel) => set({ audioLevel }),
  setAudio: (audioLevel, isSpeech) => set({ audioLevel, isSpeech }),
  setLastEvent: (lastEvent) => set({ lastEvent }),
}));
