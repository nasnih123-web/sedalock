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
  /**
   * خروج: فقط نشست را پایان می‌دهد — توکن‌ها، نام نمایشی و ایمیل/تلفن
   * پاک می‌شوند. وضعیتِ سطحِ دستگاه دست نمی‌خورد: deviceId/deviceName
   * (ثبت دستگاه؛ ورود دوباره با همان توکن FCM همان device_id را از
   * سرور می‌گیرد)، اثر صدا (TrustStore بومی) و دسترسی‌های داده‌شده
   * (میکروفون، اعلان، مدیر دستگاه، دسترس‌پذیری) سر جایشان می‌مانند و
   * کاربر پس از ورود دوباره نه ثبت صدا را تکرار می‌کند و نه دسترسی‌ها
   * را از نو می‌دهد. دکمهٔ «خروج» باید همین را صدا بزند، نه clearAuth.
   */
  logout: () => void;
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
      // پاک‌سازی کامل (نشست + ثبت دستگاه): فقط برای بازنشانی در تست‌ها
      // و خطای جبران‌ناپذیر احراز هویت. خروج عادی هرگز این را صدا
      // نمی‌زند — logout() را ببینید.
      clearAuth: () =>
        set({
          accessToken: null,
          refreshToken: null,
          displayName: null,
          phoneOrEmail: null,
          deviceId: null,
          deviceName: null,
        }),
      logout: () =>
        set({
          accessToken: null,
          refreshToken: null,
          displayName: null,
          phoneOrEmail: null,
        }),
      setApiBaseUrl: (apiBaseUrl) => set({ apiBaseUrl }),
    }),
    { name: 'sedalock-auth' },
  ),
);
