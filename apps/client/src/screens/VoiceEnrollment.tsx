import { useEffect, useRef, useState } from 'react';
import type { CSSProperties } from 'react';
import { Button, Input, Progress, Sheet } from 'glisse';
import { voiceLock } from '../bridge/voiceLockPlugin';
import type { ModelDownloadProgress, ModelStatusResult } from '../bridge/voiceLockPlugin';
import { MODEL_CATALOG, formatMegabytes } from '../lib/modelCatalog';
import type { ModelFileKey } from '../lib/modelCatalog';
import { runNetworkDiagnostics } from '../lib/networkDiagnostics';
import type { NetworkDiagnostics } from '../lib/networkDiagnostics';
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

function modelStateFa(state: string): string {
  if (state === 'ready') {
    return 'آماده';
  }
  if (state === 'partial') {
    return 'نیمه‌کاره';
  }
  return 'دانلود نشده';
}

function sourceHostOf(sourceUrl: string, fallback: string): string {
  try {
    return new URL(sourceUrl).hostname;
  } catch {
    return fallback;
  }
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

  // Model download (issue 2): status is read from the native side when
  // the sheet opens; the section below renders one row per model with
  // name, source, size and progress, plus the network diagnostics box.
  const [modelStatus, setModelStatus] = useState<ModelStatusResult | null>(null);
  const [modelsLoading, setModelsLoading] = useState(false);
  const [downloading, setDownloading] = useState(false);
  const [downloadErrorFa, setDownloadErrorFa] = useState('');
  const [diagnostics, setDiagnostics] = useState<NetworkDiagnostics | null>(null);
  const [diagnosticsRunning, setDiagnosticsRunning] = useState(false);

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

  useEffect(() => {
    if (!open) {
      return;
    }
    let cancelled = false;
    setModelsLoading(true);
    void voiceLock
      .getModelStatus()
      .then((status) => {
        if (!cancelled) {
          setModelStatus(status);
        }
      })
      .catch(() => {
        if (!cancelled) {
          setModelStatus(null);
        }
      })
      .finally(() => {
        if (!cancelled) {
          setModelsLoading(false);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [open ]);

  useEffect(() => {
    if (!open) {
      return;
    }
    let remove: (() => Promise<void>) | undefined;
    void voiceLock
      .addListener('onModelDownloadProgress', (progress: ModelDownloadProgress) => {
        setModelStatus((previous) => {
          if (previous === null) {
            return previous;
          }
          return {
            ...previous,
            downloadedBytes: Math.round(progress.overallFraction * previous.totalBytes),
            models: previous.models.map((model) =>
              model.key === progress.key
                ? {
                    ...model,
                    downloadedBytes: progress.fileDownloadedBytes,
                    state:
                      progress.fileDownloadedBytes >= progress.fileTotalBytes
                        ? 'ready'
                        : 'partial',
                  }
                : model,
            ),
          };
        });
      })
      .then((handle) => {
        remove = handle.remove;
      });
    return () => {
      void remove?.();
    };
  }, [open ]);

  async function handleDownloadModels() {
    setDownloadErrorFa('');
    setDownloading(true);
    try {
      const result = await voiceLock.downloadModels();
      // Re-read the real status after every attempt: a failed download
      // still leaves partial .tmp files, and the screen must show the
      // resumed position instead of starting from zero.
      const status = await voiceLock.getModelStatus();
      setModelStatus(status);
      if (!result.ready) {
        setDownloadErrorFa(result.errorFa ?? 'دانلود مدل‌ها کامل نشد؛ دوباره تلاش کنید.');
      }
    } catch (error) {
      setDownloadErrorFa(errorMessageFa(error));
    } finally {
      setDownloading(false);
    }
  }

  async function handleRunDiagnostics() {
    setDiagnosticsRunning(true);
    try {
      setDiagnostics(await runNetworkDiagnostics());
    } catch {
      setDiagnostics(null);
    } finally {
      setDiagnosticsRunning(false);
    }
  }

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
    // Counter guard (issue 2): once 5 samples are accepted, a further
    // tap must retry finalization — never record a 6th sample, which
    // used to display "6 از 5 نمونه ثبت شد" and store a sample the
    // voiceprint was never supposed to include.
    if (completedSamplesRef.current >= SAMPLE_COUNT) {
      await finalizeVoiceprint();
      return;
    }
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

  // The counter is clamped so the progress bar and the text can never
  // show a numerator above the total (see the guard in handleRecord).
  const shownSamples = Math.min(completedSamples, SAMPLE_COUNT);
  const modelsKnownNotReady = modelStatus !== null && !modelStatus.ready;
  const overallDownloadPercent =
    modelStatus !== null && modelStatus.totalBytes > 0
      ? (modelStatus.downloadedBytes / modelStatus.totalBytes) * 100
      : 0;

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
        {modelStatus !== null && !modelStatus.ready && (
          <section aria-label="دانلود مدل‌های صدا" className="flex flex-col gap-3">
            <h2>دانلود مدل‌های صدا</h2>
            <p>
              برای ثبت اثر صدا، مدل‌ها باید یک بار دانلود شوند و روی گوشی می‌مانند. دانلود
              ناقص از همان‌جا ادامه پیدا می‌کند؛ نیازی به دانلود دوباره از اول نیست.
            </p>
            <Progress
              value={overallDownloadPercent}
              max={100}
              aria-label="پیشرفت کلی دانلود مدل‌ها"
            />
            <p className="text-center">
              {`${formatMegabytes(modelStatus.downloadedBytes)} از ${formatMegabytes(modelStatus.totalBytes)}`}
            </p>
            <ul className="flex flex-col gap-3">
              {modelStatus.models.map((model) => {
                const entry = MODEL_CATALOG[model.key as ModelFileKey];
                const filePercent =
                  model.sizeBytes > 0 ? (model.downloadedBytes / model.sizeBytes) * 100 : 0;
                return (
                  <li key={model.key} className="flex flex-col gap-1">
                    <div className="flex items-center justify-between gap-2">
                      <span>{entry?.nameFa ?? model.key}</span>
                      <span>{modelStateFa(model.state)}</span>
                    </div>
                    <p>
                      {`منبع: ${sourceHostOf(model.sourceUrl, entry?.sourceHost ?? '')} — ${formatMegabytes(model.downloadedBytes)} از ${formatMegabytes(model.sizeBytes)}`}
                    </p>
                    {entry !== undefined && <p>{entry.roleFa}</p>}
                    <Progress
                      value={filePercent}
                      max={100}
                      aria-label={`پیشرفت دانلود ${entry?.nameFa ?? model.key}`}
                    />
                  </li>
                );
              })}
            </ul>
            {modelStatus.legacyBytes > 0 && (
              <p>
                {`مدل قدیمی ویسپر (${formatMegabytes(modelStatus.legacyBytes)}) هنوز روی گوشی است؛ پس از کامل‌شدن دانلود جدید حذف می‌شود.`}
              </p>
            )}
            <Button
              variant="glass"
              size="lg"
              loading={diagnosticsRunning}
              disabled={diagnosticsRunning}
              onClick={handleRunDiagnostics}
            >
              بررسی اتصال
            </Button>
            {diagnostics !== null && (
              <div className="flex flex-col gap-1">
                <p>
                  {`موقعیت آی‌پی: ${diagnostics.ipCountry ?? 'نامشخص'}${diagnostics.ipAddress !== null ? ` (${diagnostics.ipAddress})` : ''}`}
                </p>
                <p>
                  {`huggingface.co: ${diagnostics.huggingfaceReachable ? 'در دسترس' : 'در دسترس نیست'}`}
                </p>
                <p>
                  {`github.com: ${diagnostics.githubReachable ? 'در دسترس' : 'در دسترس نیست'}`}
                </p>
                <p>{diagnostics.adviceFa}</p>
              </div>
            )}
            {downloadErrorFa !== '' && <p>{downloadErrorFa}</p>}
            <Button
              variant="filled"
              size="lg"
              loading={downloading}
              disabled={downloading}
              onClick={handleDownloadModels}
            >
              {modelStatus.downloadedBytes > 0 ? 'ادامهٔ دانلود' : 'دانلود مدل‌ها'}
            </Button>
          </section>
        )}

        {modelStatus !== null && modelStatus.ready && <p>مدل‌های صدا آماده‌اند.</p>}

        {modelStatus === null && !modelsLoading && (
          <p>وضعیت مدل‌ها خوانده نشد؛ با باز کردن دوبارهٔ این صفحه تلاش کنید.</p>
        )}

        <Input
          aria-label="عبارت قفل آفلاین"
          value={customPhraseFa}
          onValueChange={setCustomPhraseFa}
          placeholder="گوشی قفل شو"
        />
        <Progress
          value={(shownSamples / SAMPLE_COUNT) * 100}
          max={100}
          aria-label="پیشرفت ثبت صدا"
        />
        <p className="text-center">
          {done
            ? accessToken
              ? 'اثر صدا ثبت و همگام شد'
              : 'اثر صدا به‌صورت محلی ثبت شد'
            : `${shownSamples} از ${SAMPLE_COUNT} نمونه ثبت شد`}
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
          disabled={done || isRecording || isFinalizing || modelsKnownNotReady}
          onClick={handleRecord}
        >
          {completedSamples >= SAMPLE_COUNT && !done
            ? 'تکمیل ثبت اثر صدا'
            : 'نگه دارید و عبارت را بگویید'}
        </Button>
      </div>
    </Sheet>
  );
}
