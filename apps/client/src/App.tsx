import { lazy, Suspense, useEffect, useState } from 'react';
import { Capacitor, SystemBars, SystemBarsStyle } from '@capacitor/core';
import { AppTabBar } from './components/AppTabBar';
import { AuroraBackdrop } from './components/backdrop/AuroraBackdrop';
import { LazyFallback } from './components/LazyFallback';
import { GuardDashboard } from './screens/GuardDashboard';
import { OnboardingWizard } from './screens/OnboardingWizard';
import { useAppStore } from './store/useAppStore';
import { useAuthStore } from './store/useAuthStore';
import { ensureDeviceRegistered } from './lib/deviceRegistration';

// R2 §3 — these screens are NOT in the initial JS bundle; each loads on
// first use. RemoteLockPortal / SecuritySettings render only when their
// tab is active, so plain lazy() is enough for them. VoiceEnrollment is
// a Sheet that used to stay mounted while closed: it mounts on first
// open and then stays mounted (see enrollmentMounted below), so the
// chunk loads on first open and the close animation + enrollment
// progress survive a close/reopen.
const RemoteLockPortal = lazy(() =>
  import('./screens/RemoteLockPortal').then((module) => ({ default: module.RemoteLockPortal })),
);
const SecuritySettings = lazy(() =>
  import('./screens/SecuritySettings').then((module) => ({ default: module.SecuritySettings })),
);
const VoiceEnrollment = lazy(() =>
  import('./screens/VoiceEnrollment').then((module) => ({ default: module.VoiceEnrollment })),
);

export function App() {
  // R2 §2 — one Zustand selector per field: the old bare `useAppStore()`
  // subscribed this component to the WHOLE store, so every store write
  // (theme, tab, enrollment sheet, …) re-rendered the entire app tree.
  // Each selector below re-renders App only when its own field changes.
  // isSpeech is deliberately NOT read here any more — AuroraBackdrop
  // subscribes to it itself, so a VAD flip re-renders only the backdrop.
  const theme = useAppStore((state) => state.theme);
  const lowPowerGlass = useAppStore((state) => state.lowPowerGlass);
  const tab = useAppStore((state) => state.tab);
  const onboardingDone = useAppStore((state) => state.onboardingDone);
  const enrollmentSheetOpen = useAppStore((state) => state.enrollmentSheetOpen);
  const setTab = useAppStore((state) => state.setTab);
  const setEnrollmentSheetOpen = useAppStore((state) => state.setEnrollmentSheetOpen);
  const accessToken = useAuthStore((state) => state.accessToken);

  // R2 §3 — mount-on-first-open for the lazy enrollment Sheet (see the
  // lazy() comment above).
  const [enrollmentMounted, setEnrollmentMounted] = useState(false);
  useEffect(() => {
    if (enrollmentSheetOpen) {
      setEnrollmentMounted(true);
    }
  }, [enrollmentSheetOpen]);

  useEffect(() => {
    const root = document.documentElement;
    const effectiveTheme =
      theme === 'system'
        ? window.matchMedia('(prefers-color-scheme: light)').matches
          ? 'light'
          : 'dark'
        : theme;
    root.dataset.theme = effectiveTheme;
    if (lowPowerGlass) {
      root.dataset.glisseRefraction = 'off';
    } else {
      delete root.dataset.glisseRefraction;
    }
    if (Capacitor.isNativePlatform()) {
      void SystemBars.setStyle({
        style: effectiveTheme === 'dark' ? SystemBarsStyle.Dark : SystemBarsStyle.Light,
      }).catch(() => undefined);
    }
  }, [theme, lowPowerGlass]);

  // نشستِ ماندگار: کاربرِ برگشتی از صفحهٔ ورود عبور نمی‌کند، پس
  // OnboardingWizard برای او ensureDeviceRegistered() را اجرا نمی‌کند.
  // اگر اعتمادِ بومی پاک شده باشد (یا هرگز ذخیره نشده باشد)، قفل از راه
  // دور تا ورود بعدی کار نمی‌کند. پس با شروع برنامه — وقتی نشست وجود
  // دارد — ثبت دستگاه را اجرا می‌کنیم. نگهبانِ «دقیقاً یک بار به‌ازای هر
  // توکن» در deviceRegistration.ts این فراخوانی را پس از ورود تازه
  // بی‌اثر می‌کند و فراخوانی‌های هم‌زمان یک وعدهٔ در حال انجام را شریک
  // می‌شوند، پس StrictMode هم ثبت دوباره نمی‌سازد. آتش و فراموش: خطا
  // اینجا برنامه را متوقف نمی‌کند — نگهبان محلی آفلاین کار می‌کند و
  // ورود بعدی ثبت را دوباره می‌آزماید.
  useEffect(() => {
    if (onboardingDone && accessToken) {
      void ensureDeviceRegistered();
    }
  }, [onboardingDone, accessToken]);

  // Tapping the "اثر صدا" tab opens the enrollment Sheet (it used to
  // only highlight the tab; the sheet opened solely from the Dashboard
  // menu). Closing the sheet resets the tab to guard, see onOpenChange.
  useEffect(() => {
    if (tab === 'voice') {
      setEnrollmentSheetOpen(true);
    }
  }, [tab, setEnrollmentSheetOpen]);

  // خروج، راه‌اندازی را به عقب برنمی‌گرداند (دستگاه قبلاً راه‌اندازی
  // شده و اثر صدا و دسترسی‌ها سر جایشان‌اند) — فقط توکن را پاک
  // می‌کند. پس نبودِ توکن، حتی با onboardingDone=true، یعنی کاربر
  // باید دوباره وارد شود: صفحهٔ ورود نشان داده می‌شود، نه داشبوردِ
  // بی‌نشست. توجه: ویزارد فعلاً همیشه از مرحلهٔ ۱ شروع می‌شود، پس
  // کاربرِ برگشتی پس از ورود، مرحله‌های ۲ تا ۴ را هم (با یک ضربه در
  // هر مرحله، چون دسترسی‌ها از پیش داده شده‌اند) رد می‌کند؛ مسیر
  // «فقط ورود» برای کاربر برگشتی کارِ OnboardingWizard است، نه اینجا.
  return (
    <>
      <AuroraBackdrop />
      {!onboardingDone || accessToken === null ? (
        <OnboardingWizard />
      ) : (
        <>
          {tab === 'guard' || tab === 'voice' ? (
            <GuardDashboard />
          ) : tab === 'remote' ? (
            <Suspense fallback={<LazyFallback />}>
              <RemoteLockPortal />
            </Suspense>
          ) : (
            <Suspense fallback={<LazyFallback />}>
              <SecuritySettings />
            </Suspense>
          )}
          <AppTabBar />
          {enrollmentMounted && (
            <Suspense fallback={<LazyFallback />}>
              <VoiceEnrollment
                open={enrollmentSheetOpen}
                onOpenChange={(open) => {
                  setEnrollmentSheetOpen(open);
                  if (!open && tab === 'voice') {
                    setTab('guard');
                  }
                }}
              />
            </Suspense>
          )}
        </>
      )}
    </>
  );
}
