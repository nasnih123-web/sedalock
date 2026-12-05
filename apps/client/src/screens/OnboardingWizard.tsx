import { useState } from 'react';
import { Button, Glass, Input, Progress, SegmentedControl } from 'glisse';
import { KeyRound, Mail, ShieldCheck, User } from 'lucide-react';
import { voiceLock } from '../bridge/voiceLockPlugin';
import { ensureDeviceRegistered } from '../lib/deviceRegistration';
import { useAppStore } from '../store/useAppStore';
import { useAuthStore } from '../store/useAuthStore';
import { login, register, type ApiError } from '../api/client';
import { ForgotPassword } from './ForgotPassword';

type AuthMode = 'login' | 'register';

function errorMessageFa(error: unknown): string {
  if (typeof error === 'object' && error !== null && 'message_fa' in error) {
    const messageFa = (error as ApiError).message_fa;
    if (typeof messageFa === 'string' && messageFa.length > 0) {
      return messageFa;
    }
  }
  if (error instanceof Error && error.message.length > 0) {
    return error.message;
  }
  return 'خطایی رخ داد؛ دوباره تلاش کنید.';
}

function readPermissionFlag(result: unknown, keys: string[]): boolean | null {
  if (typeof result !== 'object' || result === null) {
    return null;
  }
  const record = result as Record<string, unknown>;
  for (const key of keys) {
    const value = record[key];
    if (typeof value === 'boolean') {
      return value;
    }
    if (value === 'granted') {
      return true;
    }
    if (value === 'denied') {
      return false;
    }
  }
  return null;
}

function permissionLine(label: string, granted: boolean | null): string {
  if (granted === true) {
    return `${label}: فعال`;
  }
  if (granted === false) {
    return `${label}: داده نشد`;
  }
  return `${label}: نامشخص`;
}

export function OnboardingWizard() {
  const [step, setStep] = useState(1);
  const [showForgotPassword, setShowForgotPassword] = useState(false);
  const [mode, setMode] = useState<AuthMode>('login');
  const [phoneOrEmail, setPhoneOrEmail] = useState('');
  const [password, setPassword] = useState('');
  const [displayName, setDisplayName] = useState('');
  const [emergencyPin, setEmergencyPin] = useState('');
  const [authBusy, setAuthBusy] = useState(false);
  const [authErrorFa, setAuthErrorFa] = useState('');
  const [deviceTrustErrorFa, setDeviceTrustErrorFa] = useState('');
  const [micGranted, setMicGranted] = useState<boolean | null>(null);
  const [notificationsGranted, setNotificationsGranted] = useState<boolean | null>(null);
  const [permBusy, setPermBusy] = useState(false);
  const [permChecked, setPermChecked] = useState(false);
  const [deviceAdminNote, setDeviceAdminNote] = useState('');
  const [deviceAdminBusy, setDeviceAdminBusy] = useState(false);
  const [batteryBusy, setBatteryBusy] = useState(false);

  const setAuth = useAuthStore((state) => state.setAuth);
  const storedDisplayName = useAuthStore((state) => state.displayName);
  const onboardingDone = useAppStore((state) => state.onboardingDone);
  const setOnboardingDone = useAppStore((state) => state.setOnboardingDone);

  async function handleAuth() {
    setAuthErrorFa('');
    setAuthBusy(true);
    try {
      if (mode === 'login') {
        const result = await login({ phone_or_email: phoneOrEmail, password });
        setAuth({
          accessToken: result.access_token,
          refreshToken: result.refresh_token,
          displayName: storedDisplayName || phoneOrEmail,
          phoneOrEmail,
        });
      } else {
        const result = await register({
          phone_or_email: phoneOrEmail,
          password,
          display_name: displayName,
          emergency_pin: emergencyPin,
        });
        setAuth({
          accessToken: result.access_token,
          refreshToken: result.refresh_token,
          displayName,
          phoneOrEmail,
        });
      }
      // Login / register succeeded: the local (offline) guard does not
      // need the server, so a failed device registration must NOT block
      // onboarding. It only means remote lock stays unavailable until a
      // later login retries it; the Persian note below says so.
      const registration = await ensureDeviceRegistered();
      if (registration.errorFa !== null) {
        setDeviceTrustErrorFa(registration.errorFa);
      }
      // کاربرِ برگشتی (خروج کرده و دوباره وارد شده): راه‌اندازی از پیش
      // انجام شده است — مرحله‌های ۲ تا ۴ را رد نمی‌کنیم، مستقیم به
      // داشبورد می‌رویم. کاربرِ تازه همچنان از مرحلهٔ ۲ ادامه می‌دهد.
      if (mode === 'login' && onboardingDone) {
        setOnboardingDone(true);
      } else {
        setStep(2);
      }
    } catch (error) {
      setAuthErrorFa(errorMessageFa(error));
    } finally {
      setAuthBusy(false);
    }
  }

  async function handlePermissions() {
    setPermBusy(true);
    try {
      const result = await voiceLock.requestRequiredPermissions();
      setMicGranted(readPermissionFlag(result, ['microphone', 'mic']));
      setNotificationsGranted(readPermissionFlag(result, ['notifications']));
      setPermChecked(true);
    } catch (error) {
      setAuthErrorFa(errorMessageFa(error));
    } finally {
      setPermBusy(false);
    }
  }

  async function handleDeviceAdmin() {
    setDeviceAdminNote('');
    setDeviceAdminBusy(true);
    try {
      const result = await voiceLock.requestDeviceAdmin();
      if (result.active === false) {
        setDeviceAdminNote('در مرورگر وب فعال‌سازی مدیر دستگاه ممکن نیست؛ روی گوشی اندروید انجام می‌شود');
      }
    } catch (error) {
      setDeviceAdminNote(errorMessageFa(error));
    } finally {
      setDeviceAdminBusy(false);
    }
  }

  async function handleBatterySettings() {
    setBatteryBusy(true);
    try {
      await voiceLock.openBatteryOptimizationSettings();
    } finally {
      setBatteryBusy(false);
    }
  }

  if (showForgotPassword) {
    return (
      <ForgotPassword
        onBack={() => setShowForgotPassword(false)}
        onDone={() => setShowForgotPassword(false)}
      />
    );
  }

  return (
    <div className="flex min-h-full flex-col items-center justify-center px-4 py-8">
      <Glass variant="regular" className="w-full max-w-md" style={{ borderRadius: 24, padding: 24 }}>
        <div className="flex flex-col gap-5">
          <Progress value={step} max={4} aria-label="پیشرفت راه‌اندازی" />

          {step === 1 && (
            <div className="flex flex-col gap-4">
              <h1 className="text-center text-xl font-bold">ورود به سپر صوتی</h1>
              <SegmentedControl
                aria-label="نوع ورود"
                className="sedalock-segmented-fill"
                style={{ direction: 'ltr' }}
                items={[
                  { value: 'register', label: 'ثبت‌نام' },
                  { value: 'login', label: 'ورود' },
                ]}
                value={mode}
                onValueChange={(value) => setMode(value === 'register' ? 'register' : 'login')}
              />
              <Input
                aria-label="ایمیل یا شماره تلفن"
                icon={<Mail />}
                clearable
                value={phoneOrEmail}
                onValueChange={setPhoneOrEmail}
                placeholder="ایمیل یا شماره تلفن"
              />
              <Input
                aria-label="رمز عبور"
                icon={<KeyRound />}
                type="password"
                value={password}
                onValueChange={setPassword}
                placeholder="رمز عبور"
              />
              {mode === 'register' && (
                <>
                  <Input
                    aria-label="نام نمایشی"
                    icon={<User />}
                    clearable
                    value={displayName}
                    onValueChange={setDisplayName}
                    placeholder="نام نمایشی"
                  />
                  <Input
                    aria-label="پین اضطراری ۶ رقمی"
                    icon={<ShieldCheck />}
                    inputMode="numeric"
                    maxLength={6}
                    value={emergencyPin}
                    onValueChange={setEmergencyPin}
                    placeholder="پین اضطراری ۶ رقمی"
                  />
                </>
              )}
              {authErrorFa !== '' && <p>{authErrorFa}</p>}
              {mode === 'login' && (
                <Button size="lg" onClick={() => setShowForgotPassword(true)}>
                  رمز عبور را فراموش کرده‌ام
                </Button>
              )}
              <Button variant="filled" size="lg" loading={authBusy} onClick={handleAuth}>
                ورود به سپر صوتی
              </Button>
            </div>
          )}

          {step === 2 && (
            <div className="flex flex-col gap-4">
              <h1 className="text-center text-xl font-bold">دسترسی‌های لازم</h1>
              <p>
                سپر صوتی برای گوش دادن به عبارت قفل، به میکروفون نیاز دارد و برای خبررسانی درباره
                رویدادهای امنیتی، به اعلان‌ها نیاز دارد. بدون این دسترسی‌ها نگهبان کار نمی‌کند.
              </p>
              <Button size="lg" loading={permBusy} onClick={handlePermissions}>
                درخواست دسترسی‌ها
              </Button>
              {deviceTrustErrorFa !== '' && (
                <p>
                  ثبت دستگاه برای قفل از راه دور انجام نشد: {deviceTrustErrorFa} قفل محلی همچنان
                  کار می‌کند؛ با ورود دوباره تلاش می‌شود.
                </p>
              )}
              {permChecked && (
                <div className="flex flex-col gap-1">
                  <p>{permissionLine('میکروفون', micGranted)}</p>
                  <p>{permissionLine('اعلان‌ها', notificationsGranted)}</p>
                </div>
              )}
              {authErrorFa !== '' && <p>{authErrorFa}</p>}
              <Button variant="filled" size="lg" onClick={() => setStep(3)}>
                ادامه
              </Button>
            </div>
          )}

          {step === 3 && (
            <div className="flex flex-col gap-4">
              <h1 className="text-center text-xl font-bold">قفل امنیتی دستگاه</h1>
              <p>
                سپر صوتی از دسترسی مدیر دستگاه صرفاً برای قفل فوری صفحه استفاده می‌کند و هیچ دسترسی
                به پاک‌کردن اطلاعات ندارد.
              </p>
              <Button variant="filled" size="lg" loading={deviceAdminBusy} onClick={handleDeviceAdmin}>
                فعال‌سازی قفل امنیتی
              </Button>
              {deviceAdminNote !== '' && <p>{deviceAdminNote}</p>}
              <Button size="lg" onClick={() => setStep(4)}>
                ادامه
              </Button>
            </div>
          )}

          {step === 4 && (
            <div className="flex flex-col gap-4">
              <h1 className="text-center text-xl font-bold">جلوگیری از خواب برنامه</h1>
              <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
                <div className="flex flex-col gap-3">
                  <p>
                    <strong>سامسونگ:</strong> تنظیمات ← باتری ← محدودیت‌های پس‌زمینه ← سپر صوتی ←
                    بدون محدودیت
                  </p>
                  <p>
                    <strong>شیائومی:</strong> تنظیمات ← باتری ← صرفه‌جویی باتری برنامه ← سپر صوتی
                    ← بدون محدودیت + اجرای خودکار
                  </p>
                  <p>
                    <strong>پیکسل:</strong> تنظیمات ← برنامه‌ها ← سپر صوتی ← باتری ← بدون محدودیت
                  </p>
                </div>
              </Glass>
              <Button size="lg" loading={batteryBusy} onClick={handleBatterySettings}>
                باز کردن تنظیمات باتری
              </Button>
              <Button variant="filled" size="lg" onClick={() => setOnboardingDone(true)}>
                پایان راه‌اندازی
              </Button>
            </div>
          )}
        </div>
      </Glass>
    </div>
  );
}
