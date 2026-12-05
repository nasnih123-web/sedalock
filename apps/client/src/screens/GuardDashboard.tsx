import { useCallback, useEffect, useRef, useState } from 'react';
import { Button, Glass, Menu, Toolbar, ToolbarTitle } from 'glisse';
import { Mic } from 'lucide-react';
import { isNative, voiceLock } from '../bridge/voiceLockPlugin';
import { useAppStore } from '../store/useAppStore';
import { useAuthStore } from '../store/useAuthStore';
import { useGuardStore } from '../store/useGuardStore';
import { SafeTestModal } from './SafeTestModal';
import { AuditLogSheet } from './AuditLogSheet';

function extractRms(payload: unknown): number {
  if (typeof payload === 'number') {
    return payload;
  }
  if (typeof payload === 'object' && payload !== null) {
    const record = payload as { rms?: unknown; level?: unknown; audioLevel?: unknown };
    if (typeof record.rms === 'number') {
      return record.rms;
    }
    if (typeof record.level === 'number') {
      return record.level;
    }
    if (typeof record.audioLevel === 'number') {
      return record.audioLevel;
    }
  }
  return 0;
}

function extractIsSpeech(payload: unknown, rms: number): boolean {
  if (typeof payload === 'object' && payload !== null) {
    const record = payload as { isSpeech?: unknown; speech?: unknown };
    if (typeof record.isSpeech === 'boolean') {
      return record.isSpeech;
    }
    if (typeof record.speech === 'boolean') {
      return record.speech;
    }
  }
  return rms > 0.02;
}

export interface AudioLevelThrottleState {
  lastMs: number;
  lastRms: number;
  lastSpeech: boolean;
}

/**
 * 6c throttle decision (pure, tested): forward a native audio-level post
 * to the guard store at most once per 200 ms, and only when something
 * actually changed (rms moved >= 0.02 or the speech flag flipped).
 *
 * The speech flip MUST respect the same 200 ms gate as the level. The
 * earlier version let a flip through immediately, and in a noisy room
 * the VAD flag chatters around the threshold — each flip re-rendered
 * the whole app, up to ~12x/sec, defeating the throttle. A flip is
 * never lost: prev.lastSpeech only updates on a forwarded write, so a
 * flip that arrives inside the window is carried by the next gated
 * write, at most 200 ms later. The first flip is immediate (lastMs
 * starts at 0). isSpeech only drives the backdrop glow — never the lock
 * decision, which is native — so a <=200 ms delay is harmless.
 */
export function shouldForwardAudioLevel(
  prev: AudioLevelThrottleState,
  rms: number,
  speech: boolean,
  nowMs: number,
): boolean {
  const speechChanged = speech !== prev.lastSpeech;
  const levelChanged = Math.abs(rms - prev.lastRms) >= 0.02;
  return (speechChanged || levelChanged) && nowMs - prev.lastMs >= 200;
}

function startedOk(value: unknown): boolean {
  if (value === undefined || value === null) {
    return true;
  }
  if (typeof value === 'boolean') {
    return value;
  }
  if (typeof value === 'object') {
    const record = value as { started?: unknown; success?: unknown; ok?: unknown };
    if (typeof record.started === 'boolean') {
      return record.started;
    }
    if (typeof record.success === 'boolean') {
      return record.success;
    }
    if (typeof record.ok === 'boolean') {
      return record.ok;
    }
  }
  return true;
}

function eventLabelFa(type: string): string {
  switch (type) {
    case 'MATCH_LOCKED':
      return 'قفل شد';
    case 'REJECTED_SPEAKER':
      return 'گوینده تأیید نشد';
    case 'REJECTED_PHRASE':
      return 'عبارت مطابقت نداشت';
    case 'SERVICE_STOPPED':
      return 'سرویس متوقف شد';
    default:
      return type;
  }
}

function eventInfo(event: unknown): { label: string; score: number | null } | null {
  if (typeof event !== 'object' || event === null) {
    return null;
  }
  const record = event as { type?: unknown; score?: unknown };
  if (typeof record.type !== 'string') {
    return null;
  }
  return {
    label: eventLabelFa(record.type),
    score: typeof record.score === 'number' ? record.score : null,
  };
}

export function GuardDashboard() {
  const [safeTestOpen, setSafeTestOpen] = useState(false);
  const [auditOpen, setAuditOpen] = useState(false);
  const [guardErrorFa, setGuardErrorFa] = useState('');
  const unsubscribersRef = useRef<Array<() => void>>([]);
  // 6c — throttle for the onAudioLevel listener (see toggleGuard below
  // and shouldForwardAudioLevel above): the native guard posts a level
  // ~12x/sec while listening, and every post used to write to the guard
  // store, re-rendering the entire app ~12x/sec. Forward at most every
  // 200 ms, and only when the value actually changed (rms moved >= 0.02
  // or speech flipped); a silent room then produces zero store writes
  // at all. Speech flips share the same 200 ms gate — a chattering VAD
  // flag in a noisy room no longer re-renders the app on every flip.
  const audioLevelThrottleRef = useRef({ lastMs: 0, lastRms: -1, lastSpeech: false });

  const guard = useGuardStore((state) => state.guard);
  const isListening = useGuardStore((state) => state.isListening);
  const lastEvent = useGuardStore((state) => state.lastEvent);
  const setGuard = useGuardStore((state) => state.setGuard);
  const setListening = useGuardStore((state) => state.setListening);
  const setAudioLevel = useGuardStore((state) => state.setAudioLevel);
  const setSpeech = useGuardStore((state) => state.setSpeech);
  const setLastEvent = useGuardStore((state) => state.setLastEvent);

  const deviceId = useAuthStore((state) => state.deviceId);
  const deviceName = useAuthStore((state) => state.deviceName);
  const logout = useAuthStore((state) => state.logout);
  const setEnrollmentSheetOpen = useAppStore((state) => state.setEnrollmentSheetOpen);

  const unsubscribeAll = useCallback(() => {
    for (const unsubscribe of unsubscribersRef.current) {
      unsubscribe();
    }
    unsubscribersRef.current = [];
  }, []);

  useEffect(() => {
    let cancelled = false;
    voiceLock
      .getGuardStatus()
      .then((status) => {
        if (!cancelled && status !== null) {
          setGuard(status);
        }
      })
      .catch(() => {
        // در وب وضعیت نگهبان در دسترس نیست؛ نگهبان خالی می‌ماند.
      });
    return () => {
      cancelled = true;
    };
  }, [setGuard]);

  useEffect(() => unsubscribeAll, [unsubscribeAll]);

  async function toggleGuard() {
    setGuardErrorFa('');
    if (!isListening) {
      try {
        const result = await voiceLock.startGuardService();
        if (!startedOk(result)) {
          setGuardErrorFa(
            isNative
              ? 'نگهبان راه‌اندازی نشد؛ دوباره تلاش کنید.'
              : 'در مرورگر وب نگهبان صوتی در دسترس نیست؛ روی گوشی اندروید فعال می‌شود.',
          );
          return;
        }
        setListening(true);
        const status = await voiceLock.getGuardStatus();
        if (status !== null) {
          setGuard(status);
        }
        void voiceLock
          .addListener('onAudioLevel', (payload) => {
            const rms = extractRms(payload);
            const speech = extractIsSpeech(payload, rms);
            const prev = audioLevelThrottleRef.current;
            // 6c — throttled: see shouldForwardAudioLevel above. A speech
            // flip propagates at most once per 200 ms (never lost — it
            // rides the next gated write); a plain level change only
            // every 200 ms and only if it moved visibly.
            if (shouldForwardAudioLevel(prev, rms, speech, Date.now())) {
              prev.lastMs = Date.now();
              prev.lastRms = rms;
              prev.lastSpeech = speech;
              setAudioLevel(rms);
              setSpeech(speech);
            }
          })
          .then((handle) => {
            unsubscribersRef.current.push(() => {
              void handle.remove();
            });
          });
        void voiceLock
          .addListener('onGuardEvent', (event) => {
            setLastEvent(event);
          })
          .then((handle) => {
            unsubscribersRef.current.push(() => {
              void handle.remove();
            });
          });
      } catch (error) {
        setGuardErrorFa(error instanceof Error ? error.message : 'نگهبان راه‌اندازی نشد.');
      }
      return;
    }
    // توقف: وضعیت نمایشی فقط از وضعیت واقعیِ نگهبان گرفته می‌شود.
    // stopGuardService بومی stopped=false را هم وقتی سرویس اصلاً در حال
    // اجرا نبود برمی‌گرداند و هم وقتی توقف با خطا روبه‌رو شد؛ پس «خاموش»
    // نشان دادنِ بی‌قید، دروغ است. بعد از توقف، وضعیت را دوباره
    // می‌خوانیم و گوش دادن را همان‌چه بومی می‌گوید نشان می‌دهیم.
    try {
      const result = await voiceLock.stopGuardService();
      const status = await voiceLock.getGuardStatus().catch(() => null);
      if (status !== null) {
        setGuard(status);
        setListening(status.isListening);
        if (status.isListening) {
          setGuardErrorFa('توقف نگهبان با خطا روبه‌رو شد.');
        } else {
          unsubscribeAll();
          setAudioLevel(0);
          setSpeech(false);
        }
      } else if (result.stopped) {
        unsubscribeAll();
        setListening(false);
        setAudioLevel(0);
        setSpeech(false);
      } else {
        setGuardErrorFa('توقف نگهبان با خطا روبه‌رو شد.');
      }
    } catch {
      setGuardErrorFa('توقف نگهبان با خطا روبه‌رو شد.');
    }
  }

  function handleLensKeyDown(event: React.KeyboardEvent) {
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      void toggleGuard();
    }
  }

  const lastEventInfo = eventInfo(lastEvent);

  return (
    <div className="relative flex min-h-full flex-col gap-5 px-4 pb-28 pt-4">
      <Toolbar
        aria-label="نوار ابزار سپر صوتی"
        items={[
          <ToolbarTitle
            key="title"
            title="سپر صوتی"
            subtitle={isListening ? 'در حال گوش دادن…' : 'نگهبان خاموش است'}
          />,
          'spacer',
          <Menu
            key="menu"
            aria-label="منوی سریع"
            items={[
              { label: 'تست ایمن قفل', onSelect: () => setSafeTestOpen(true) },
              { label: 'بازآموزی صدا', onSelect: () => setEnrollmentSheetOpen(true) },
              'separator',
              {
                label: 'خروج',
                destructive: true,
                onSelect: () => {
                  // خروج فقط نشست را پایان می‌دهد (توکن‌ها پاک می‌شوند).
                  // اثر صدا، ثبت دستگاه و دسترسی‌ها سطح دستگاه‌اند و
                  // می‌مانند؛ راه‌اندازی هم تکمیل‌شده می‌ماند، پس ورود
                  // دوباره کاربر را به راه‌اندازی چهارمرحله‌ای
                  // برنمی‌گرداند.
                  logout();
                },
              },
            ]}
          />,
        ]}
      />

      <div className="flex flex-col items-center gap-3">
        <Glass
          variant="clear"
          interactive
          className="sedalock-lens-orb"
          tint={isListening ? '#38bdf8' : '#94a3b8'}
          aria-label="روشن یا خاموش کردن نگهبان صوتی"
          role="button"
          tabIndex={0}
          onClick={() => void toggleGuard()}
          onKeyDown={handleLensKeyDown}
          style={{ width: 184, height: 184, borderRadius: '50%' }}
        >
          <div className="flex h-full flex-col items-center justify-center gap-2 text-center">
            <Mic />
            <strong>{isListening ? 'در حال گوش دادن' : 'خاموش'}</strong>
            <span>{guard?.customPhraseFa ?? 'گوشی قفل شو'}</span>
          </div>
        </Glass>
        {guardErrorFa !== '' && <p>{guardErrorFa}</p>}
      </div>

      <div className="flex flex-col gap-3">
        <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
          <p>
            <strong>روش قفل فعال: </strong>
            {guard?.lockMode === 'accessibility' ? 'قفل سریع (دسترس‌پذیری)' : 'قفل سخت (مدیر دستگاه)'}
          </p>
        </Glass>
        {guard !== null && (
          <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
            <p>
              <strong>اثر صدا: </strong>
              {guard.hasLocalVoiceprint
                ? `ثبت شده است — عبارت قفل: «${guard.customPhraseFa}»؛ آن را بگویید تا گوشی قفل شود`
                : 'ثبت نشده است — از زبانهٔ «اثر صدا» ثبت کنید'}
            </p>
          </Glass>
        )}
        <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
          <p>
            <strong>اتصال از راه دور: </strong>
            {deviceId ? `ثبت‌شده — ${deviceName ?? 'دستگاه'}` : 'دستگاه ثبت نشده است'}
          </p>
          {!deviceId && <p>دستگاه ثبت نشده است — با ورود دوباره ثبت می‌شود.</p>}
        </Glass>
        {lastEventInfo !== null && (
          <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
            <p>
              <strong>آخرین رویداد: </strong>
              {lastEventInfo.label}
              {lastEventInfo.score !== null ? ` — امتیاز ${lastEventInfo.score}` : ''}
            </p>
          </Glass>
        )}
      </div>

      <div className="flex flex-col gap-3">
        <Button variant="filled" destructive size="lg" onClick={() => setSafeTestOpen(true)}>
          قفل فوری آزمایشی
        </Button>
        <Button size="lg" onClick={() => setAuditOpen(true)}>
          گزارش رویدادها
        </Button>
      </div>

      <SafeTestModal open={safeTestOpen} onOpenChange={setSafeTestOpen} />
      <AuditLogSheet open={auditOpen} onOpenChange={setAuditOpen} />
    </div>
  );
}
