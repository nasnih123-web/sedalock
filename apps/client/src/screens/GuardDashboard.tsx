import { lazy, Suspense, useCallback, useEffect, useRef, useState } from 'react';
import { Button, Glass, Menu, Toolbar, ToolbarTitle } from 'glisse';
import { Mic } from 'lucide-react';
import { isNative, voiceLock } from '../bridge/voiceLockPlugin';
import { LazyFallback } from '../components/LazyFallback';
import { createAudioLevelGate } from '../lib/audioLevelGate';
import type { AudioLevelGate } from '../lib/audioLevelGate';
import { useAppStore } from '../store/useAppStore';
import { useAuthStore } from '../store/useAuthStore';
import { useGuardStore } from '../store/useGuardStore';

// R2 §3 — the two overlays are split out of the initial bundle and load
// on first use. They stay mounted after the first open: unmounting on
// close would cut the close animation and drop their local state
// (audit rows, test mode) on every close/reopen.
const SafeTestModal = lazy(() =>
  import('./SafeTestModal').then((module) => ({ default: module.SafeTestModal })),
);
const AuditLogSheet = lazy(() =>
  import('./AuditLogSheet').then((module) => ({ default: module.AuditLogSheet })),
);

// Re-exported so the existing throttle tests keep importing from here;
// the implementation lives in lib/audioLevelGate.ts.
export { shouldForwardAudioLevel } from '../lib/audioLevelGate';
export type { AudioLevelThrottleState } from '../lib/audioLevelGate';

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
  // R2 §3 — mount-on-first-open flags for the lazy overlays (see the
  // lazy() calls above): the chunk loads on first open, and the
  // component then stays mounted so close animations and local state
  // survive a close/reopen.
  const [safeTestMounted, setSafeTestMounted] = useState(false);
  const [auditMounted, setAuditMounted] = useState(false);
  useEffect(() => {
    if (safeTestOpen) {
      setSafeTestMounted(true);
    }
  }, [safeTestOpen]);
  useEffect(() => {
    if (auditOpen) {
      setAuditMounted(true);
    }
  }, [auditOpen]);
  const unsubscribersRef = useRef<Array<() => void>>([]);
  // R2 §2 — the onAudioLevel gate (see lib/audioLevelGate.ts): the native
  // guard posts a level ~12x/sec while listening, and every post used to
  // write to the guard store, re-rendering the entire app ~12x/sec.
  // The gate forwards at most one write per 200 ms, only when something
  // actually changed, and a speech flip inside the window is queued in a
  // real pending slot and delivered at the first allowed moment — never
  // dropped, even if the stream then goes quiet. The single forwarded
  // write carries level + speech together (setAudio, one store write).
  const audioGateRef = useRef<AudioLevelGate | null>(null);

  const guard = useGuardStore((state) => state.guard);
  const isListening = useGuardStore((state) => state.isListening);
  const lastEvent = useGuardStore((state) => state.lastEvent);
  const setGuard = useGuardStore((state) => state.setGuard);
  const setListening = useGuardStore((state) => state.setListening);
  const setAudio = useGuardStore((state) => state.setAudio);
  const setLastEvent = useGuardStore((state) => state.setLastEvent);

  // Lazily created on first use (the onAudioLevel listener): the gate's
  // callback closes over the stable `setAudio` setter, so one gate per
  // mounted dashboard is enough, and it never goes stale.
  const getAudioGate = () => {
    if (audioGateRef.current === null) {
      audioGateRef.current = createAudioLevelGate((forward) => {
        setAudio(forward.rms, forward.speech);
      });
    }
    return audioGateRef.current;
  };

  const deviceId = useAuthStore((state) => state.deviceId);
  const deviceName = useAuthStore((state) => state.deviceName);
  const logout = useAuthStore((state) => state.logout);
  const setEnrollmentSheetOpen = useAppStore((state) => state.setEnrollmentSheetOpen);

  const unsubscribeAll = useCallback(() => {
    for (const unsubscribe of unsubscribersRef.current) {
      unsubscribe();
    }
    unsubscribersRef.current = [];
    // No listener, no pending audio: a queued speech flip must not be
    // delivered after the guard stopped (it would light the glow for a
    // guard that is off), and the throttle baseline resets so a fresh
    // start forwards immediately.
    audioGateRef.current?.cancel();
    audioGateRef.current?.reset();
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
            // R2 §2 — one gate call per post: at most one store write per
            // 200 ms, level + speech together, a flip inside the window
            // queued and delivered at the first allowed moment.
            getAudioGate().post(rms, speech);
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
          setAudio(0, false);
        }
      } else if (result.stopped) {
        unsubscribeAll();
        setListening(false);
        setAudio(0, false);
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

      {safeTestMounted && (
        <Suspense fallback={<LazyFallback />}>
          <SafeTestModal open={safeTestOpen} onOpenChange={setSafeTestOpen} />
        </Suspense>
      )}
      {auditMounted && (
        <Suspense fallback={<LazyFallback />}>
          <AuditLogSheet open={auditOpen} onOpenChange={setAuditOpen} />
        </Suspense>
      )}
    </div>
  );
}
