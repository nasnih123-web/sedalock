import { useEffect, useState } from 'react';
import type { CSSProperties, JSX } from 'react';
import { Sheet, Spinner } from 'glisse';
import { voiceLock } from '../bridge/voiceLockPlugin';
import { useAuthStore } from '../store/useAuthStore';
import { listEvents } from '../api/client';

type AuditRow = {
  key: string;
  timeMs: number;
  sourceLabel: string;
  outcomeLabel: string;
  cosineScore: number | null;
  spoofProbability: number | null;
};

const SOURCE_LABELS: Record<string, string> = {
  remote_voice: 'صدا از راه دور',
  offline_voice: 'صدای آفلاین',
  remote_pin_fallback: 'پین اضطراری',
  local: 'آفلاین (دستگاه)',
};

const OUTCOME_LABELS: Record<string, string> = {
  LOCK_DISPATCHED: 'فرمان قفل ارسال شد',
  LOCK_ACKED: 'قفل تأیید شد',
  REJECTED_SPEAKER: 'گوینده رد شد',
  REJECTED_SPOOF: 'جعل رد شد',
  REJECTED_PHRASE: 'عبارت رد شد',
  EXPIRED: 'منقضی شد',
};

function sourceLabel(source: string): string {
  return SOURCE_LABELS[source] ?? source;
}

function outcomeLabel(outcome: string): string {
  return OUTCOME_LABELS[outcome] ?? outcome;
}

export function AuditLogSheet({
  open,
  onOpenChange,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
}): JSX.Element {
  const deviceId = useAuthStore((state) => state.deviceId);
  const accessToken = useAuthStore((state) => state.accessToken);

  const [rows, setRows] = useState<AuditRow[]>([]);
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);

  useEffect(() => {
    if (!open) {
      return undefined;
    }
    let cancelled = false;
    setLoading(true);
    setLoadError(null);
    setRows([]);
    const load = async (): Promise<void> => {
      const [serverResult, localResult] = await Promise.all([
        deviceId && accessToken
          ? listEvents(deviceId, 30).catch(() => null)
          : Promise.resolve(null),
        voiceLock.getLocalAuditLogs({ limit: 30 }).catch(() => null),
      ]);
      if (cancelled) {
        return;
      }
      if (serverResult === null && localResult === null) {
        setLoadError('بارگذاری تاریخچه ناموفق بود — دوباره تلاش کنید');
        setLoading(false);
        return;
      }
      const merged: AuditRow[] = [];
      if (serverResult) {
        for (const event of serverResult.events) {
          merged.push({
            key: `server-${event.id}`,
            timeMs: Date.parse(event.created_at),
            sourceLabel: sourceLabel(event.trigger_source),
            outcomeLabel: outcomeLabel(event.outcome),
            cosineScore: event.cosine_score ?? null,
            spoofProbability: event.spoof_bonafide_prob ?? null,
          });
        }
      }
      if (localResult) {
        for (const event of localResult.events) {
          merged.push({
            key: `local-${event.id}`,
            timeMs: event.timestampMs,
            sourceLabel: sourceLabel(event.source),
            outcomeLabel: outcomeLabel(event.outcome),
            cosineScore: event.cosineScore ?? null,
            spoofProbability: null,
          });
        }
      }
      merged.sort((a, b) => b.timeMs - a.timeMs);
      setRows(merged);
      setLoading(false);
    };
    void load();
    return () => {
      cancelled = true;
    };
  }, [open, deviceId, accessToken]);

  return (
    <Sheet
      open={open}
      onOpenChange={onOpenChange}
      snapPoints={[0.55, 0.9]}
      fadeFromIndex={0}
      title="تاریخچه تلاش‌های قفل"
      closeButton
      style={{ '--lg-glass': 'var(--sedalock-sheet-glass)' } as CSSProperties}
    >
      <div className="flex flex-col gap-3 p-4">
        {loading ? (
          <Spinner aria-label="در حال بارگذاری رویدادها" />
        ) : loadError ? (
          <p>{loadError}</p>
        ) : rows.length === 0 ? (
          <p>هنوز رویدادی ثبت نشده است</p>
        ) : (
          rows.map((row) => (
            <div key={row.key} className="flex flex-col gap-1">
              <p>{new Date(row.timeMs).toLocaleString('fa-IR')}</p>
              <p>
                {row.sourceLabel} — {row.outcomeLabel}
              </p>
              {row.cosineScore !== null ? <p>امتیاز تطبیق: {row.cosineScore.toFixed(2)}</p> : null}
              {row.spoofProbability !== null ? (
                <p>احتمال واقعی بودن صدا: {row.spoofProbability.toFixed(2)}</p>
              ) : null}
            </div>
          ))
        )}
      </div>
    </Sheet>
  );
}
