import { useEffect, useRef, useState } from 'react';
import type { CSSProperties } from 'react';
import { Button, Input, Progress, Sheet } from 'glisse';
import { voiceLock } from '../bridge/voiceLockPlugin';
import { useAuthStore } from '../store/useAuthStore';
import { useGuardStore } from '../store/useGuardStore';
import { syncVoiceprint } from '../api/client';

const SAMPLE_COUNT = 5;
const MAX_LEVELS = 60;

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

function errorMessageFa(error: unknown): string {
  if (error instanceof Error && error.message.length > 0) {
    return error.message;
  }
  return 'خطایی رخ داد؛ دوباره تلاش کنید.';
}

export function VoiceEnrollment({
  open,
  onOpenChange,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
}) {
  const [customPhraseFa, setCustomPhraseFa] = useState('گوشی قفل شو');
  const [completedSamples, setCompletedSamples] = useState(0);
  const [isRecording, setIsRecording] = useState(false);
  const [isFinalizing, setIsFinalizing] = useState(false);
  const [errorFa, setErrorFa] = useState('');
  const [noteFa, setNoteFa] = useState('');
  const [done, setDone] = useState(false);
  const [levels, setLevels] = useState<number[]>([]);
  const completedSamplesRef = useRef(0);

  const accessToken = useAuthStore((state) => state.accessToken);
  const setGuard = useGuardStore((state) => state.setGuard);

  useEffect(() => {
    if (!open) {
      return;
    }
    let remove: (() => Promise<void>) | undefined;
    void voiceLock
      .addListener('onAudioLevel', (payload) => {
        const rms = extractRms(payload);
        setLevels((previous) => [...previous.slice(-(MAX_LEVELS - 1)), rms]);
      })
      .then((handle) => {
        remove = handle.remove;
      });
    return () => {
      void remove?.();
    };
  }, [open ]);

  async function finalizeVoiceprint() {
    setIsFinalizing(true);
    try {
      const result = await voiceLock.finalizeVoiceprint({ customPhraseFa });
      if (accessToken) {
        await syncVoiceprint({
          model_version: result.modelVersion,
          centroid_embedding: result.centroidEmbedding,
          intra_speaker_std: result.intraSpeakerStd,
          sample_count: result.sampleCount,
          custom_local_phrase_fa: customPhraseFa,
        });
        const status = await voiceLock.getGuardStatus();
        if (status !== null) {
          setGuard(status);
        }
        setDone(true);
        setErrorFa('');
      } else {
        const status = await voiceLock.getGuardStatus();
        if (status !== null) {
          setGuard(status);
        }
        setDone(true);
        setErrorFa('');
        setNoteFa('اثر صدا به‌صورت محلی ثبت شد؛ چون وارد نشده‌اید، همگام‌سازی با سرور انجام نشد.');
      }
    } catch (error) {
      setErrorFa(errorMessageFa(error));
    } finally {
      setIsFinalizing(false);
    }
  }

  async function handleRecord() {
    setErrorFa('');
    setNoteFa('');
    setIsRecording(true);
    try {
      const result = await voiceLock.recordEnrollmentSample({
        sampleIndex: completedSamplesRef.current,
        maxDurationMs: 6000,
      });
      if (!result.accepted) {
        setErrorFa(result.rejectionReasonFa || 'این نمونه پذیرفته نشد؛ دوباره تلاش کنید.');
        return;
      }
      const next = completedSamplesRef.current + 1;
      completedSamplesRef.current = next;
      setCompletedSamples(next);
      if (next >= SAMPLE_COUNT) {
        await finalizeVoiceprint();
      }
    } catch (error) {
      setErrorFa(errorMessageFa(error));
    } finally {
      setIsRecording(false);
    }
  }

  const points = levels
    .map((rms, index) => {
      const x = levels.length > 1 ? (index / (levels.length - 1)) * 100 : 50;
      const y = 20 - Math.min(Math.max(rms, 0), 1) * 18;
      return `${x.toFixed(1)},${y.toFixed(1)}`;
    })
    .join(' ');

  return (
    <Sheet
      open={open}
      onOpenChange={onOpenChange}
      title="ثبت اثر صدای مالک"
      closeButton
      snapPoints={[0.88]}
      style={{ '--lg-glass': 'var(--sedalock-sheet-glass)' } as CSSProperties}
    >
      <div className="flex flex-col gap-5 px-4 pb-6">
        <Input
          aria-label="عبارت قفل آفلاین"
          value={customPhraseFa}
          onValueChange={setCustomPhraseFa}
          placeholder="گوشی قفل شو"
        />
        <Progress
          value={(completedSamples / SAMPLE_COUNT) * 100}
          max={100}
          aria-label="پیشرفت ثبت صدا"
        />
        <p className="text-center">
          {done
            ? accessToken
              ? 'اثر صدا ثبت و همگام شد'
              : 'اثر صدا به‌صورت محلی ثبت شد'
            : `${completedSamples} از ${SAMPLE_COUNT} نمونه ثبت شد`}
        </p>

        <svg
          viewBox="0 0 100 40"
          preserveAspectRatio="none"
          role="img"
          aria-label="موج صدا"
          className="w-full"
          style={{ height: 64 }}
        >
          <polyline
            points={points}
            fill="none"
            stroke="currentColor"
            strokeWidth={1.5}
            strokeLinejoin="round"
            strokeLinecap="round"
          />
        </svg>

        {errorFa !== '' && <p>{errorFa}</p>}
        {noteFa !== '' && <p>{noteFa}</p>}

        <Button
          variant="filled"
          size="lg"
          loading={isRecording || isFinalizing}
          disabled={done || isRecording || isFinalizing}
          onClick={handleRecord}
        >
          نگه دارید و عبارت را بگویید
        </Button>
      </div>
    </Sheet>
  );
}
