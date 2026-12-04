import { useEffect, useRef, useState } from 'react';
import type { JSX } from 'react';
import { Button, Dialog, Glass, ScrollArea, SegmentedControl, Slider, Switch } from 'glisse';
import { voiceLock } from '../bridge/voiceLockPlugin';
import { useAppStore } from '../store/useAppStore';
import { useAuthStore } from '../store/useAuthStore';
import { useGuardStore } from '../store/useGuardStore';
import { patchDeviceSettings } from '../api/client';

type LockMode = 'device_admin' | 'accessibility';
type ThemeChoice = 'dark' | 'light' | 'system';

const DEFAULT_THRESHOLD = 0.65;
const COMMIT_DEBOUNCE_MS = 500;

export function SecuritySettings(): JSX.Element {
  const theme = useAppStore((state) => state.theme);
  const setTheme = useAppStore((state) => state.setTheme);
  const lowPowerGlass = useAppStore((state) => state.lowPowerGlass);
  const setLowPowerGlass = useAppStore((state) => state.setLowPowerGlass);

  const deviceId = useAuthStore((state) => state.deviceId);
  const accessToken = useAuthStore((state) => state.accessToken);

  const guard = useGuardStore((state) => state.guard);
  const setGuard = useGuardStore((state) => state.setGuard);

  const [thresholdPct, setThresholdPct] = useState(() =>
    Math.round((guard?.similarityThreshold ?? DEFAULT_THRESHOLD) * 100),
  );
  const [lockMode, setLockMode] = useState<LockMode>(guard?.lockMode ?? 'device_admin');
  const [savedNote, setSavedNote] = useState(false);
  const [saveError, setSaveError] = useState<string | null>(null);
  const [accessibilityDialogOpen, setAccessibilityDialogOpen] = useState(false);
  const [deleteDialogOpen, setDeleteDialogOpen] = useState(false);
  const [deleteNote, setDeleteNote] = useState<string | null>(null);
  const [deletingVoiceprint, setDeletingVoiceprint] = useState(false);

  const thresholdFirstRunRef = useRef(true);

  // همگام نگه داشتن اسلایدر با مقداری که از نگهبان بارگذاری می‌شود.
  useEffect(() => {
    if (guard) {
      setThresholdPct(Math.round(guard.similarityThreshold * 100));
      setLockMode(guard.lockMode);
    }
  }, [guard]);

  // ثبت حساسیت با debounce ۵۰۰ میلی‌ثانیه‌ای (trailing).
  useEffect(() => {
    if (thresholdFirstRunRef.current) {
      thresholdFirstRunRef.current = false;
      return undefined;
    }
    const currentPct = Math.round((guard?.similarityThreshold ?? DEFAULT_THRESHOLD) * 100);
    if (thresholdPct === currentPct) {
      return undefined;
    }
    const id = window.setTimeout(() => {
      const commit = async (): Promise<void> => {
        setSaveError(null);
        try {
          await voiceLock.updateGuardConfig({
            lockMode: guard?.lockMode ?? 'device_admin',
            similarityThreshold: thresholdPct / 100,
            customPhraseFa: guard?.customPhraseFa ?? '',
          });
          if (deviceId && accessToken) {
            await patchDeviceSettings(deviceId, { similarity_threshold: thresholdPct / 100 });
          }
          if (guard) {
            setGuard({ ...guard, similarityThreshold: thresholdPct / 100 });
          }
          setSavedNote(true);
        } catch {
          setSavedNote(false);
          // ذخیره ناموفق: اسلایدر نباید مقدار ذخیره‌نشده را نشان دهد؛
          // به مقدار واقعیِ نگهبان برمی‌گردد (اثر دوباره اجرا می‌شود،
          // ولی چون مقدار با نگهبان برابر است زود برمی‌گردد).
          setThresholdPct(Math.round((guard?.similarityThreshold ?? DEFAULT_THRESHOLD) * 100));
          setSaveError('ذخیره نشد — دوباره تلاش کنید');
        }
      };
      void commit();
    }, COMMIT_DEBOUNCE_MS);
    return () => window.clearTimeout(id);
  }, [thresholdPct, guard, deviceId, accessToken, setGuard]);

  const applyLockMode = async (mode: LockMode): Promise<void> => {
    setSaveError(null);
    const previousMode = guard?.lockMode ?? 'device_admin';
    setLockMode(mode);
    try {
      await voiceLock.updateGuardConfig({
        lockMode: mode,
        similarityThreshold: thresholdPct / 100,
        customPhraseFa: guard?.customPhraseFa ?? '',
      });
      if (deviceId && accessToken) {
        await patchDeviceSettings(deviceId, { lock_mode: mode });
      }
      if (guard) {
        setGuard({ ...guard, lockMode: mode });
      }
    } catch {
      setLockMode(previousMode);
      setSaveError('تغییر روش قفل ذخیره نشد — دوباره تلاش کنید');
    }
  };

  const handleLockModeChange = (value: string): void => {
    if (value === 'accessibility') {
      // انتخاب قفل سریع اول باید رضایت صریح برای سرویس دسترس‌پذیری بگیرد.
      setAccessibilityDialogOpen(true);
    } else if (value === 'device_admin') {
      void applyLockMode('device_admin');
    }
  };

  const handleDeleteVoiceprint = async (): Promise<void> => {
    setDeletingVoiceprint(true);
    try {
      await voiceLock.deleteLocalVoiceprint();
      if (guard) {
        setGuard({ ...guard, hasLocalVoiceprint: false });
      }
      setDeleteNote('اثر صدا حذف شد');
      setDeleteDialogOpen(false);
    } catch {
      setDeleteNote('حذف اثر صدا ناموفق بود — دوباره تلاش کنید');
      setDeleteDialogOpen(false);
    } finally {
      setDeletingVoiceprint(false);
    }
  };

  return (
    <div className="relative flex min-h-full flex-col">
      <ScrollArea bar={72} foot={92}>
        <div className="flex flex-col gap-4 p-4 pb-24">
          <h1>تنظیمات امنیتی</h1>

          <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
            <div className="flex flex-col gap-3">
              <p>حساسیت تشخیص صدا</p>
              <Slider
                min={50}
                max={85}
                step={1}
                value={thresholdPct}
                onValueChange={(value) => {
                  setSavedNote(false);
                  setThresholdPct(value);
                }}
                aria-label="درصد حساسیت تشخیص صدا"
              />
              <p>{thresholdPct.toLocaleString('fa-IR')}٪</p>
              <p>۵۵٪: فاصلهٔ دور — ۶۵٪: متعادل (پیشنهادی) — ۷۵٪: سخت‌گیرانه</p>
              {savedNote ? <p>ذخیره شد</p> : null}
              {saveError ? <p>{saveError}</p> : null}
            </div>
          </Glass>

          <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
            <div className="flex flex-col gap-3">
              <p>روش قفل صفحه</p>
              <SegmentedControl
                aria-label="روش قفل صفحه"
                className="sedalock-segmented-fill"
                style={{ direction: 'ltr' }}
                items={[
                  { value: 'accessibility', label: 'قفل سریع (حفظ اثرانگشت)' },
                  { value: 'device_admin', label: 'قفل سخت (پین اجباری)' },
                ]}
                value={lockMode}
                onValueChange={handleLockModeChange}
              />
            </div>
          </Glass>

          <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
            <div className="flex flex-col gap-3">
              <p>پوسته</p>
              <SegmentedControl
                aria-label="پوسته"
                className="sedalock-segmented-fill"
                style={{ direction: 'ltr' }}
                items={[
                  { value: 'system', label: 'سیستمی' },
                  { value: 'light', label: 'روشن' },
                  { value: 'dark', label: 'تیره' },
                ]}
                value={theme}
                onValueChange={(value) => {
                  setTheme(value as ThemeChoice);
                }}
              />
            </div>
          </Glass>

          <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
            <label className="flex items-center justify-between gap-3">
              حالت بهینه گرافیکی
              <Switch
                aria-label="حالت بهینه گرافیکی"
                checked={lowPowerGlass}
                onCheckedChange={setLowPowerGlass}
              />
            </label>
          </Glass>

          <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
            <div className="flex flex-col gap-3">
              <p>اثر صدا</p>
              <Button
                destructive
                loading={deletingVoiceprint}
                onClick={() => {
                  setDeleteDialogOpen(true);
                }}
              >
                حذف اثر صدا
              </Button>
              {deleteNote ? <p>{deleteNote}</p> : null}
            </div>
          </Glass>
        </div>
      </ScrollArea>

      <Dialog
        open={accessibilityDialogOpen}
        onOpenChange={setAccessibilityDialogOpen}
        dismissible={false}
        title="دسترسی دسترس‌پذیری"
        description="سپر صوتی از سرویس دسترس‌پذیری صرفاً برای قفل کردن صفحه استفاده می‌کند و هیچ محتوای صفحه را نمی‌خواند و ذخیره نمی‌کند."
        actions={
          <>
            <Button
              onClick={() => {
                setAccessibilityDialogOpen(false);
              }}
            >
              لغو
            </Button>
            <Button
              variant="filled"
              onClick={() => {
                setAccessibilityDialogOpen(false);
                void applyLockMode('accessibility');
              }}
            >
              تأیید
            </Button>
          </>
        }
      />

      <Dialog
        open={deleteDialogOpen}
        onOpenChange={setDeleteDialogOpen}
        title="حذف اثر صدا"
        description="اثر صدای ذخیره‌شده روی گوشی حذف می‌شود."
        actions={
          <>
            <Button
              onClick={() => {
                setDeleteDialogOpen(false);
              }}
            >
              انصراف
            </Button>
            <Button
              destructive
              loading={deletingVoiceprint}
              onClick={() => {
                void handleDeleteVoiceprint();
              }}
            >
              حذف
            </Button>
          </>
        }
      />
    </div>
  );
}
