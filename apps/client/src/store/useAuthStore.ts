import { create } from 'zustand';
import { persist } from 'zustand/middleware';

interface AuthData {
  accessToken: string | null;
  refreshToken: string | null;
  displayName: string | null;
  phoneOrEmail: string | null;
  deviceId: string | null;
  deviceName: string | null;
  apiBaseUrl: string;
}

interface AuthState extends AuthData {
  setAuth: (patch: Partial<AuthData>) => void;
  clearAuth: () => void;
  setApiBaseUrl: (apiBaseUrl: string) => void;
}

const defaultApiBaseUrl =
  import.meta.env.VITE_API_BASE_URL !== undefined && import.meta.env.VITE_API_BASE_URL !== ''
    ? import.meta.env.VITE_API_BASE_URL
    : 'http://localhost:8000';

export const useAuthStore = create<AuthState>()(
  persist(
    (set) => ({
      accessToken: null,
      refreshToken: null,
      displayName: null,
      phoneOrEmail: null,
      deviceId: null,
      deviceName: null,
      apiBaseUrl: defaultApiBaseUrl,
      setAuth: (patch) => set(patch),
      clearAuth: () =>
        set({
          accessToken: null,
          refreshToken: null,
          displayName: null,
          phoneOrEmail: null,
          deviceId: null,
          deviceName: null,
        }),
      setApiBaseUrl: (apiBaseUrl) => set({ apiBaseUrl }),
    }),
    { name: 'sedalock-auth' },
  ),
);
