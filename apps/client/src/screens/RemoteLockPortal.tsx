import { useEffect, useRef, useState } from 'react';
import type { JSX } from 'react';
import { Button, Glass, Input, Modal, Progress, Select } from 'glisse';
import { useAuthStore } from '../store/useAuthStore';
import {
  emergencyPin,
  getChallenge,
  listEvents,
  verifyAndLock,
} from '../api/client';
import { audioBufferToWav16k } from '../lib/wav';

type GateStatus = 'pending' | 'active' | 'pass' | 'fail';

type Gate = {
  label: string;
  status: GateStatus;
};

type Challenge = {
  challenge_id: string;
  challenge_text_fa: string;
  nonce: string;
  expires_in_seconds: number;
};

const GATE_LABELS = [
  '۱. اعتبار چالش و کیفیت صدا',
  '۲. ضدجعل صوتی',
  '۳. تطبیق عبارت چالشی',
  '۴. احراز هویت گوینده',
];

const CHALLENGE_SECONDS = 45;
const ACK_POLL_INTERVAL_MS = 3000;
const ACK_POLL_TIMEOUT_MS = 60000;

const GATE_STATUS_LABELS: Record<GateStatus, string> = {
  pending: 'در انتظار',
  active: 'در حال انجام',
  pass: 'گذشت',
  fail: 'رد شد',
};

function initialGates(): Gate[] {
  return GATE_LABELS.map((label) => ({ label, status: 'pending' as GateStatus }));
}

function isErrorShape(value: unknown): value is { error_code?: unknown; message_fa?: unknown } {
  return typeof value === 'object' && value !== null && ('error_code' in value || 'message_fa' in value);
}

function apiMessageFa(error: unknown): string {
  if (isErrorShape(error) && typeof error.message_fa === 'string' && error.message_fa.length > 0) {
    return error.message_fa;
  }
  return 'خطایی رخ داد — دوباره تلاش کنید';
}

function apiErrorCode(error: unknown): string | null {
  if (isErrorShape(error) && typeof error.error_code === 'string') {
    return error.error_code;
  }
  return null;
}

function pickMimeType(): string {
  const candidates = ['audio/webm;codecs=opus', 'audio/webm', 'audio/ogg'];
  for (const candidate of candidates) {
    if (MediaRecorder.isTypeSupported(candidate)) {
      return candidate;
    }
  }
  return '';
}

export function RemoteLockPortal(): JSX.Element {
  const deviceId = useAuthStore((state) => state.deviceId);
  const deviceName = useAuthStore((state) => state.deviceName);

  const [challenge, setChallenge] = useState<Challenge | null>(null);
  const [remainingSec, setRemainingSec] = useState(CHALLENGE_SECONDS);
  const [challengeExpired, setChallengeExpired] = useState(false);
  const [loadingChallenge, setLoadingChallenge] = useState(false);
  const [challengeError, setChallengeError] = useState<string | null>(null);

  const [gates, setGates] = useState<Gate[]>(initialGates);
  const [isRecording, setIsRecording] = useState(false);
  const [isUploading, setIsUploading] = useState(false);
  const [recordError, setRecordError] = useState<string | null>(null);
  const [recordMessage, setRecordMessage] = useState<string | null>(null);

  const [ackState, setAckState] = useState<'idle' | 'waiting' | 'acked' | 'timeout'>('idle');
  const [issuedAtMs, setIssuedAtMs] = useState<number | null>(null);

  const [pinDialogOpen, setPinDialogOpen] = useState(false);
  const [password, setPassword] = useState('');
  const [emergencyPinValue, setEmergencyPinValue] = useState('');
  const [sendingPin, setSendingPin] = useState(false);
  const [pinMessage, setPinMessage] = useState<string | null>(null);
  const [pinError, setPinError] = useState<string | null>(null);

  const mediaRecorderRef = useRef<MediaRecorder | null>(null);
  const mediaStreamRef = useRef<MediaStream | null>(null);
  const chunksRef = useRef<Blob[]>([]);

  // شمارش معکوس ۴۵ ثانیه‌ای چالش؛ در صفر، چالش منقضی می‌شود.
  useEffect(() => {
    if (!challenge || challengeExpired) {
      return undefined;
    }
    if (remainingSec <= 0) {
      setChallengeExpired(true);
      return undefined;
    }
    const id = window.setInterval(() => {
      setRemainingSec((seconds) => seconds - 1);
    }, 1000);
    return () => window.clearInterval(id);
  }, [challenge, challengeExpired, remainingSec]);

  // توقف ضبط و بستن میکروفون هنگام خروج از صفحه.
  useEffect(() => {
    return () => {
      if (mediaRecorderRef.current && mediaRecorderRef.current.state !== 'inactive') {
        mediaRecorderRef.current.stop();
      }
      if (mediaStreamRef.current) {
        for (const track of mediaStreamRef.current.getTracks()) {
          track.stop();
        }
      }
    };
  }, []);

  // نظرسنجی تأیید قفل (LOCK_ACKED) پس از ارسال فرمان.
  useEffect(() => {
    if (ackState !== 'waiting' || !deviceId || issuedAtMs === null) {
      return undefined;
    }
    let stopped = false;
    let timer = 0;
    const startedAt = Date.now();
    const tick = async (): Promise<void> => {
      if (stopped) {
        return;
      }
      if (Date.now() - startedAt > ACK_POLL_TIMEOUT_MS) {
        setAckState('timeout');
        return;
      }
      try {
        const result = await listEvents(deviceId, 5);
        const acked = result.events.some(
          (event) => event.outcome === 'LOCK_ACKED' && Date.parse(event.created_at) >= issuedAtMs,
        );
        if (acked) {
          setAckState('acked');
          return;
        }
      } catch {
        // خطای یک دور نظرسنجی، نظرسنجی را متوقف نمی‌کند.
      }
      if (!stopped) {
        timer = window.setTimeout(() => {
          void tick();
        }, ACK_POLL_INTERVAL_MS);
      }
    };
    void tick();
    return () => {
      stopped = true;
      window.clearTimeout(timer);
    };
  }, [ackState, deviceId, issuedAtMs]);

  const handleGetChallenge = async (): Promise<void> => {
    if (!deviceId) {
      return;
    }
    setLoadingChallenge(true);
    setChallengeError(null);
    setRecordError(null);
    setRecordMessage(null);
    setAckState('idle');
    setIssuedAtMs(null);
    setGates(initialGates());
    try {
      const result = await getChallenge(deviceId);
      setChallenge(result);
      setRemainingSec(CHALLENGE_SECONDS);
      setChallengeExpired(false);
    } catch (error) {
      setChallengeError(apiMessageFa(error));
    } finally {
      setLoadingChallenge(false);
    }
  };

  const failGate = (failedIndex: number): void => {
    setGates(
      GATE_LABELS.map((label, index) => ({
        label,
        status: index < failedIndex ? 'pass' : index === failedIndex ? 'fail' : 'pending',
      })),
    );
  };

  const processRecording = async (recorded: Blob): Promise<void> => {
    if (!challenge || !deviceId) {
      return;
    }
    setIsUploading(true);
    setRecordError(null);
    setRecordMessage(null);
    setGates(
      GATE_LABELS.map((label, index) => ({
        label,
        status: index === 0 ? 'active' : 'pending',
      })),
    );
    try {
      const audioContext = new AudioContext();
      let audioBuffer: AudioBuffer;
      try {
        audioBuffer = await audioContext.decodeAudioData(await recorded.arrayBuffer());
      } finally {
        await audioContext.close();
      }
      const wav = await audioBufferToWav16k(audioBuffer);
      const formData = new FormData();
      formData.append('challenge_id', challenge.challenge_id);
      formData.append('device_id', deviceId);
      formData.append('audio', wav, 'challenge.wav');
      const result = await verifyAndLock(formData);
      setGates(GATE_LABELS.map((label) => ({ label, status: 'pass' as GateStatus })));
      if (result.outcome === 'LOCK_DISPATCHED') {
        setRecordMessage('فرمان قفل ارسال شد — در انتظار تأیید گوشی');
        setIssuedAtMs(result.issued_at_ms);
        setAckState('waiting');
      } else {
        setRecordMessage('پاسخ سرور دریافت شد');
      }
    } catch (error) {
      const code = apiErrorCode(error);
      if (code === 'REJECTED_SPOOF') {
        failGate(1);
      } else if (code === 'REJECTED_PHRASE') {
        failGate(2);
      } else if (code === 'REJECTED_SPEAKER') {
        failGate(3);
      } else {
        failGate(0);
      }
      setRecordError(apiMessageFa(error));
    } finally {
      setIsUploading(false);
    }
  };

  const handleStopRecording = (): void => {
    const recorder = mediaRecorderRef.current;
    if (!recorder) {
      return;
    }
    recorder.onstop = () => {
      setIsRecording(false);
      if (mediaStreamRef.current) {
        for (const track of mediaStreamRef.current.getTracks()) {
          track.stop();
        }
        mediaStreamRef.current = null;
      }
      const mimeType = pickMimeType();
      const recorded = new Blob(chunksRef.current, mimeType ? { type: mimeType } : undefined);
      chunksRef.current = [];
      void processRecording(recorded);
    };
    if (recorder.state !== 'inactive') {
      recorder.stop();
    }
  };

  const handleStartRecording = async (): Promise<void> => {
    if (!challenge || challengeExpired || isRecording || isUploading) {
      return;
    }
    setRecordError(null);
    setRecordMessage(null);
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      mediaStreamRef.current = stream;
      chunksRef.current = [];
      const mimeType = pickMimeType();
      const recorder = new MediaRecorder(stream, mimeType ? { mimeType } : undefined);
      mediaRecorderRef.current = recorder;
      recorder.ondataavailable = (event: BlobEvent) => {
        if (event.data.size > 0) {
          chunksRef.current.push(event.data);
        }
      };
      recorder.start();
      setIsRecording(true);
    } catch {
      setRecordError('دسترسی به میکروفون ممکن نشد — اجازهٔ میکروفون را در مرورگر بررسی کنید');
    }
  };

  const handleSendEmergencyPin = async (): Promise<void> => {
    if (!deviceId) {
      return;
    }
    setSendingPin(true);
    setPinError(null);
    setPinMessage(null);
    try {
      // emergencyPin هم VerifyAndLockOut برمی‌گرداند (با issued_at_ms)،
      // پس مثل مسیر صوتی، تا LOCK_ACKED واقعی نرسیده «قفل شد» نشان
      // نمی‌دهیم: فرمان «ارسال شد — در انتظار تأیید گوشی» می‌ماند و همان
      // نظرسنجیِ ackState='waiting' تأیید یا مهلت را مشخص می‌کند.
      const result = await emergencyPin({ device_id: deviceId, password, emergency_pin: emergencyPinValue });
      setPinMessage('فرمان قفل اضطراری ارسال شد — در انتظار تأیید گوشی');
      setIssuedAtMs(result.issued_at_ms);
      setAckState('waiting');
      setPassword('');
      setEmergencyPinValue('');
      setPinDialogOpen(false);
    } catch (error) {
      setPinError(apiMessageFa(error));
    } finally {
      setSendingPin(false);
    }
  };

  const challengeLive = challenge !== null && !challengeExpired;

  return (
    <div className="relative flex min-h-full flex-col gap-4 p-4 pb-24">
      <h1>قفل از راه دور</h1>
      <p>با عبارت چالشی یک‌بارمصرف، گوشی را از راه دور قفل کنید.</p>

      {deviceId ? (
        <Select
          aria-label="انتخاب گوشی هدف"
          items={[{ value: deviceId, label: deviceName ?? 'دستگاه من' }]}
          defaultValue={deviceId}
        />
      ) : (
        <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
          <p>هنوز دستگاهی ثبت نشده است — ثبت دستگاه روی گوشی اندروید انجام می‌شود</p>
        </Glass>
      )}

      <Button
        variant="filled"
        size="lg"
        loading={loadingChallenge}
        disabled={!deviceId}
        onClick={() => {
          void handleGetChallenge();
        }}
      >
        دریافت عبارت چالشی یک‌بارمصرف
      </Button>
      {challengeError ? (
        <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
          <p>{challengeError}</p>
        </Glass>
      ) : null}

      {challenge ? (
        <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
          <p>عبارت چالشی را با صدای خود بخوانید:</p>
          <p>
            <strong>{challenge.challenge_text_fa}</strong>
          </p>
          {challengeExpired ? (
            <p>چالش منقضی شد — دوباره دریافت کنید</p>
          ) : (
            <>
              <Progress value={remainingSec} max={45} aria-label="زمان باقی‌مانده چالش" />
              <p>{remainingSec.toLocaleString('fa-IR')} ثانیه باقی مانده است</p>
            </>
          )}
        </Glass>
      ) : null}

      <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
        {gates.map((gate) => (
          <p key={gate.label}>
            {gate.label} — {GATE_STATUS_LABELS[gate.status]}
          </p>
        ))}
      </Glass>

      <Button
        variant="filled"
        size="lg"
        disabled={!challengeLive || isRecording || isUploading}
        onClick={() => {
          if (isRecording) {
            handleStopRecording();
          } else {
            void handleStartRecording();
          }
        }}
      >
        {isRecording ? 'توقف ضبط و ارسال' : isUploading ? 'در حال ارسال…' : 'ضبط صدا و ارسال'}
      </Button>
      {isRecording ? <p>در حال ضبط… عبارت چالشی را بخوانید.</p> : null}
      {recordError ? (
        <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
          <p>{recordError}</p>
        </Glass>
      ) : null}
      {recordMessage ? (
        <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
          <p>{recordMessage}</p>
        </Glass>
      ) : null}
      {ackState === 'waiting' ? <p>در انتظار تأیید قفل از گوشی…</p> : null}
      {ackState === 'acked' ? (
        <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
          <p>قفل تأیید شد — LOCK_ACKED</p>
        </Glass>
      ) : null}
      {ackState === 'timeout' ? (
        <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
          <p>تأیید قفل در ۶۰ ثانیه دریافت نشد — فرمان ارسال شده است، وضعیت گوشی را بررسی کنید</p>
        </Glass>
      ) : null}

      <Button
        disabled={!deviceId}
        onClick={() => {
          setPinError(null);
          setPinDialogOpen(true);
        }}
      >
        قفل اضطراری با پین ۶ رقمی
      </Button>
      {pinMessage ? (
        <Glass variant="regular" style={{ borderRadius: 16, padding: 16 }}>
          <p>{pinMessage}</p>
        </Glass>
      ) : null}

      <Modal
        size="md"
        open={pinDialogOpen}
        onOpenChange={setPinDialogOpen}
        title="قفل اضطراری با پین"
        footer={
          <>
            <Button
              onClick={() => {
                setPinDialogOpen(false);
              }}
            >
              لغو
            </Button>
            <Button
              variant="filled"
              loading={sendingPin}
              disabled={password.length === 0 || emergencyPinValue.length !== 6}
              onClick={() => {
                void handleSendEmergencyPin();
              }}
            >
              ارسال فرمان قفل
            </Button>
          </>
        }
      >
        <p>با رمز عبور حساب و پین اضطراری ۶ رقمی، گوشی بدون صدا قفل می‌شود.</p>
        <div className="flex flex-col gap-3">
          <Input
            aria-label="رمز عبور"
            type="password"
            value={password}
            onValueChange={setPassword}
          />
          <Input
            aria-label="پین اضطراری ۶ رقمی"
            inputMode="numeric"
            maxLength={6}
            value={emergencyPinValue}
            onValueChange={setEmergencyPinValue}
          />
          {pinError ? <p>{pinError}</p> : null}
        </div>
      </Modal>
    </div>
  );
}
