import { useEffect, useState } from 'react';
import type { JSX } from 'react';
import { Button, Glass, Modal, SegmentedControl } from 'glisse';
import { voiceLock } from '../bridge/voiceLockPlugin';

type TestMode = 'dry' | 'real';

const WEB_MESSAGE =
  'در مرورگر وب قفل واقعی و تطبیق اثر صدا ممکن نیست — این تست روی گوشی اندروید انجام می‌شود';

type LockResult = {
  locked: boolean;
  methodUsed: string;
};

function describeDryResult(result: LockResult): string {
  if (result.methodUsed === 'unavailable-web') {
    return WEB_MESSAGE;
  }
  if (result.locked) {
    return 'تست انجام شد';
  }
  return 'تست بدون قفل انجام شد — صفحه قفل نشد';
}

function describeRealResult(result: LockResult): string {
  if (result.methodUsed === 'unavailable-web') {
    return WEB_MESSAGE;
  }
  if (result.locked) {
    return 'قفل شد';
  }
  return 'قفل انجام نشد';
}

export function SafeTestModal({
  open,
  onOpenChange,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
}): JSX.Element {
  const [mode, setMode] = useState<TestMode>('dry');
  const [countdownSec, setCountdownSec] = useState<number | null>(null);
  const [running, setRunning] = useState(false);
  const [resultMessage, setResultMessage] = useState<string | null>(null);

  // شمارش معکوس ۳ ثانیه‌ای قفل واقعی؛ لغو یا بستن مودال، تایمر را پاک می‌کند.
  useEffect(() => {
    if (countdownSec === null) {
      return undefined;
    }
    if (countdownSec <= 0) {
      setCountdownSec(null);
      const run = async (): Promise<void> => {
        setRunning(true);
        try {
          const result = await voiceLock.lockDeviceNow({ dryRun: false });
          setResultMessage(describeRealResult(result));
        } catch {
          setResultMessage('قفل انجام نشد');
        } finally {
          setRunning(false);
        }
      };
      void run();
      return undefined;
    }
    const id = window.setInterval(() => {
      setCountdownSec((seconds) => (seconds === null ? null : seconds - 1));
    }, 1000);
    return () => window.clearInterval(id);
  }, [countdownSec]);

  // باز شدن دوبارهٔ مودال، وضعیت تست قبلی را پاک می‌کند.
  useEffect(() => {
    if (open) {
      setCountdownSec(null);
      setRunning(false);
      setResultMessage(null);
    }
  }, [open ]);

  const handleDryTest = async (): Promise<void> => {
    setRunning(true);
    setResultMessage(null);
    try {
      const result = await voiceLock.lockDeviceNow({ dryRun: true });
      setResultMessage(describeDryResult(result));
    } catch {
      setResultMessage(WEB_MESSAGE);
    } finally {
      setRunning(false);
    }
  };

  return (
    <Modal size="md" open={open} onOpenChange={onOpenChange} title="تست ایمن قفل گوشی">
      <div className="flex flex-col gap-4">
        <SegmentedControl
          aria-label="نوع تست"
          className="sedalock-segmented-fill"
          style={{ direction: 'ltr' }}
          items={[
            { value: 'real', label: 'قفل واقعی' },
            { value: 'dry', label: 'تست بدون قفل' },
          ]}
          value={mode}
          onValueChange={(value) => {
            if (value === 'dry' || value === 'real') {
              setMode(value);
              setCountdownSec(null);
              setResultMessage(null);
            }
          }}
        />

        {mode === 'dry' ? (
          <>
            <p>دقت صدای مالک و دیگران را بدون خاموش شدن صفحه می‌آزماید</p>
            <Button
              variant="filled"
              loading={running}
              onClick={() => {
                void handleDryTest();
              }}
            >
              اجرای تست
            </Button>
          </>
        ) : (
          <>
            <p>پس از شمارش معکوس، صفحهٔ گوشی واقعاً قفل می‌شود.</p>
            {countdownSec === null ? (
              <Button
                variant="filled"
                destructive
                loading={running}
                onClick={() => {
                  setResultMessage(null);
                  setCountdownSec(3);
                }}
              >
                قفل گوشی
              </Button>
            ) : (
              <div className="flex flex-col items-center gap-3">
                <p>{countdownSec.toLocaleString('fa-IR')}</p>
                <Button
                  onClick={() => {
                    setCountdownSec(null);
                  }}
                >
                  لغو
                </Button>
              </div>
            )}
          </>
        )}

        {resultMessage ? (
          <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
            <p>{resultMessage}</p>
          </Glass>
        ) : null}
      </div>
    </Modal>
  );
}
