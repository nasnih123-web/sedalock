import { Capacitor, registerPlugin } from '@capacitor/core';
import { MODEL_CATALOG, TOTAL_MODEL_DOWNLOAD_BYTES } from '../lib/modelCatalog';

export type LockEngineMode = 'device_admin' | 'accessibility';

export interface GuardStatus {
  isListening: boolean;
  isDeviceAdminActive: boolean;
  isAccessibilityActive: boolean;
  hasMicPermission: boolean;
  hasNotificationPermission: boolean;
  isBatteryUnrestricted: boolean;
  hasLocalVoiceprint: boolean;
  lockMode: LockEngineMode;
  similarityThreshold: number;
  customPhraseFa: string;
}

export interface EnrollSampleResult {
  sampleIndex: number;
  durationMs: number;
  rmsEnergy: number;
  accepted: boolean;
  rejectionReasonFa?: string;
}

export interface FinalizeVoiceprintResult {
  centroidEmbedding: number[];
  intraSpeakerStd: number;
  sampleCount: number;
  modelVersion: string;
}

export type ModelFileState = 'ready' | 'partial' | 'missing';

export interface ModelFileStatus {
  key: string;
  sizeBytes: number;
  downloadedBytes: number;
  state: ModelFileState;
  sourceUrl: string;
}

export interface ModelStatusResult {
  ready: boolean;
  totalBytes: number;
  downloadedBytes: number;
  legacyBytes: number;
  models: ModelFileStatus[];
}

export interface ModelDownloadProgress {
  key: string;
  fileDownloadedBytes: number;
  fileTotalBytes: number;
  overallFraction: number;
}

export interface ModelDownloadResult {
  ready: boolean;
  errorFa?: string;
}

export type GuardEventType = 'MATCH_LOCKED' | 'REJECTED_SPEAKER' | 'REJECTED_PHRASE' | 'REJECTED_SPOOF' | 'SERVICE_STOPPED';

export interface DeviceIdentity {
  devicePublicKeyEd25519: string;
  fcmToken: string;
  androidModel: string;
  deviceName: string;
}

export interface VoiceLockPluginContract {
  getGuardStatus(): Promise<GuardStatus>;
  requestRequiredPermissions(): Promise<{ mic: boolean; notifications: boolean }>;
  requestDeviceAdmin(): Promise<{ active: boolean }>;
  openAccessibilitySettings(): Promise<void>;
  openBatteryOptimizationSettings(): Promise<void>;
  recordEnrollmentSample(options: { sampleIndex: number; maxDurationMs: number }): Promise<EnrollSampleResult>;
  finalizeVoiceprint(options: { customPhraseFa: string }): Promise<FinalizeVoiceprintResult>;
  deleteLocalVoiceprint(): Promise<void>;
  updateGuardConfig(options: { lockMode: LockEngineMode; similarityThreshold: number; customPhraseFa: string }): Promise<void>;
  /**
   * Native device identity for the post-login registration bootstrap:
   * the Ed25519 public key derived from the device seed (never the seed
   * itself) plus the current FCM token, Android model and display name.
   * The native side CANNOT register itself on a fresh install — its
   * ServerApi.registerDevice needs a stored JWT + deviceId + server key
   * first — so the TS layer fetches this identity, calls the HTTP
   * registerDevice endpoint, and then saves the returned server trust.
   * The web fallback rejects: a browser has neither a device key nor
   * an FCM token, and must never fake one.
   */
  getDeviceIdentity(): Promise<DeviceIdentity>;
  saveServerTrustConfig(options: {
    deviceId: string;
    serverPublicKeyEd25519: string;
    authToken: string;
    apiBaseUrl: string;
  }): Promise<void>;
  startGuardService(): Promise<{ started: boolean }>;
  stopGuardService(): Promise<{ stopped: boolean }>;
  lockDeviceNow(options: { dryRun: boolean; modeOverride?: LockEngineMode }): Promise<{ locked: boolean; methodUsed: string }>;
  getLocalAuditLogs(options: { limit: number }): Promise<{
    events: Array<{
      id: string;
      timestampMs: number;
      source: string;
      cosineScore: number | null;
      phraseMatched: boolean;
      outcome: string;
    }>;
  }>;
  /**
   * Per-model download state from ModelManager (issue 2): one entry per
   * file with its size, downloaded bytes, state and source URL, plus
   * the overall totals and the bytes of the superseded Whisper dir.
   * The web fallback reports the catalog as missing (never ready).
   */
  getModelStatus(): Promise<ModelStatusResult>;
  /**
   * Downloads (resuming) every missing model with SHA-256 verification.
   * Progress rides on the 'onModelDownloadProgress' listener; the call
   * resolves with {ready} (and errorFa when not ready) instead of
   * rejecting, so the screen can offer resume/retry.
   */
  downloadModels(): Promise<ModelDownloadResult>;
  addListener(
    eventName: 'onAudioLevel',
    cb: (data: { rms: number; isSpeech: boolean }) => void,
  ): Promise<{ remove: () => Promise<void> }>;
  addListener(
    eventName: 'onGuardEvent',
    cb: (data: { type: GuardEventType; score?: number; transcript?: string }) => void,
  ): Promise<{ remove: () => Promise<void> }>;
  addListener(
    eventName: 'onModelDownloadProgress',
    cb: (data: ModelDownloadProgress) => void,
  ): Promise<{ remove: () => Promise<void> }>;
}

const THRESHOLD_KEY = 'sedalock-similarity-threshold';
const PHRASE_KEY = 'sedalock-custom-phrase-fa';
const LOCK_MODE_KEY = 'sedalock-lock-mode';
const LOCAL_VOICEPRINT_KEY = 'sedalock-local-voiceprint';
const SERVER_TRUST_KEY = 'sedalock-server-trust';

const DEFAULT_THRESHOLD = 0.65;
const DEFAULT_PHRASE = 'گوشی قفل شو';
const SPEECH_RMS_THRESHOLD = 0.02;
const AUDIO_LEVEL_INTERVAL_MS = 80;

function readStoredThreshold(): number {
  const raw = window.localStorage.getItem(THRESHOLD_KEY);
  if (raw === null) {
    return DEFAULT_THRESHOLD;
  }
  const parsed = Number.parseFloat(raw);
  return Number.isFinite(parsed) ? parsed : DEFAULT_THRESHOLD;
}

function readStoredPhrase(): string {
  return window.localStorage.getItem(PHRASE_KEY) ?? DEFAULT_PHRASE;
}

function readStoredLockMode(): LockEngineMode {
  return window.localStorage.getItem(LOCK_MODE_KEY) === 'accessibility' ? 'accessibility' : 'device_admin';
}

function computeRms(samples: Float32Array): number {
  let sum = 0;
  for (let i = 0; i < samples.length; i++) {
    sum += samples[i] * samples[i];
  }
  return Math.sqrt(sum / samples.length);
}

interface GuardLoop {
  stream: MediaStream;
  audioContext: AudioContext;
  intervalId: number;
}

let guardLoop: GuardLoop | null = null;

type AudioLevelData = { rms: number; isSpeech: boolean };
type GuardEventData = { type: GuardEventType; score?: number; transcript?: string };
type ListenerCallback = (data: AudioLevelData | GuardEventData | ModelDownloadProgress) => void;

/**
 * Web fallback for the VoiceLock native plugin. It never fakes success:
 * anything the browser cannot really do reports itself as unavailable
 * (device-admin off, lock unavailable, voiceprint computation rejected).
 */
class VoiceLockWeb implements VoiceLockPluginContract {
  private readonly listeners = new Map<string, Set<ListenerCallback>>();

  private emit(eventName: 'onAudioLevel', data: AudioLevelData): void;
  private emit(eventName: 'onGuardEvent', data: GuardEventData): void;
  private emit(eventName: 'onModelDownloadProgress', data: ModelDownloadProgress): void;
  private emit(eventName: string, data: AudioLevelData | GuardEventData | ModelDownloadProgress): void {
    const set = this.listeners.get(eventName);
    if (set) {
      set.forEach((cb) => cb(data));
    }
  }

  async getGuardStatus(): Promise<GuardStatus> {
    let hasMicPermission = false;
    try {
      if (navigator.permissions) {
        const status = await navigator.permissions.query({ name: 'microphone' } as PermissionDescriptor);
        hasMicPermission = status.state === 'granted';
      }
    } catch {
      hasMicPermission = false;
    }
    const hasNotificationPermission =
      typeof Notification !== 'undefined' && Notification.permission === 'granted';
    return {
      isListening: guardLoop !== null,
      isDeviceAdminActive: false,
      isAccessibilityActive: false,
      hasMicPermission,
      hasNotificationPermission,
      isBatteryUnrestricted: false,
      hasLocalVoiceprint: window.localStorage.getItem(LOCAL_VOICEPRINT_KEY) !== null,
      lockMode: readStoredLockMode(),
      similarityThreshold: readStoredThreshold(),
      customPhraseFa: readStoredPhrase(),
    };
  }

  async requestRequiredPermissions(): Promise<{ mic: boolean; notifications: boolean }> {
    let mic = false;
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      stream.getTracks().forEach((track) => track.stop());
      mic = true;
    } catch {
      mic = false;
    }
    let notifications = false;
    try {
      if (typeof Notification !== 'undefined') {
        notifications = (await Notification.requestPermission()) === 'granted';
      }
    } catch {
      notifications = false;
    }
    return { mic, notifications };
  }

  async requestDeviceAdmin(): Promise<{ active: boolean }> {
    return { active: false };
  }

  async openAccessibilitySettings(): Promise<void> {
    return undefined;
  }

  async openBatteryOptimizationSettings(): Promise<void> {
    return undefined;
  }

  async recordEnrollmentSample(options: { sampleIndex: number; maxDurationMs: number }): Promise<EnrollSampleResult> {
    if (!navigator.mediaDevices || typeof MediaRecorder === 'undefined') {
      throw new Error('ضبط صدا در این مرورگر در دسترس نیست');
    }
    const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
    const audioContext = new AudioContext();
    try {
      const source = audioContext.createMediaStreamSource(stream);
      const analyser = audioContext.createAnalyser();
      analyser.fftSize = 2048;
      source.connect(analyser);
      const samples = new Float32Array(analyser.fftSize);
      const rmsValues: number[] = [];
      const recorder = new MediaRecorder(stream);
      const stopped = new Promise<void>((resolve) => {
        recorder.onstop = () => resolve();
      });
      recorder.start();
      const startedAt = Date.now();
      const intervalId = window.setInterval(() => {
        analyser.getFloatTimeDomainData(samples);
        rmsValues.push(computeRms(samples));
      }, 100);
      await new Promise<void>((resolve) => {
        window.setTimeout(resolve, options.maxDurationMs);
      });
      window.clearInterval(intervalId);
      if (recorder.state !== 'inactive') {
        recorder.stop();
      }
      await stopped;
      const durationMs = Date.now() - startedAt;
      const rmsEnergy =
        rmsValues.length > 0 ? rmsValues.reduce((sum, value) => sum + value, 0) / rmsValues.length : 0;
      if (durationMs < 1200) {
        return {
          sampleIndex: options.sampleIndex,
          durationMs,
          rmsEnergy,
          accepted: false,
          rejectionReasonFa: 'مدت گفتار کمتر از ۱٫۲ ثانیه است',
        };
      }
      if (rmsEnergy < 0.01) {
        return {
          sampleIndex: options.sampleIndex,
          durationMs,
          rmsEnergy,
          accepted: false,
          rejectionReasonFa: 'انرژی صدا خیلی کم است',
        };
      }
      return { sampleIndex: options.sampleIndex, durationMs, rmsEnergy, accepted: true };
    } finally {
      stream.getTracks().forEach((track) => track.stop());
      await audioContext.close();
    }
  }

  async finalizeVoiceprint(options: { customPhraseFa: string }): Promise<FinalizeVoiceprintResult> {
    void options;
    throw new Error('محاسبهٔ اثر صدا روی دستگاه در مرورگر وب در دسترس نیست');
  }

  async deleteLocalVoiceprint(): Promise<void> {
    window.localStorage.removeItem(LOCAL_VOICEPRINT_KEY);
    return undefined;
  }

  async updateGuardConfig(options: {
    lockMode: LockEngineMode;
    similarityThreshold: number;
    customPhraseFa: string;
  }): Promise<void> {
    window.localStorage.setItem(LOCK_MODE_KEY, options.lockMode);
    window.localStorage.setItem(THRESHOLD_KEY, String(options.similarityThreshold));
    window.localStorage.setItem(PHRASE_KEY, options.customPhraseFa);
    return undefined;
  }

  async getDeviceIdentity(): Promise<DeviceIdentity> {
    // A browser has no device Ed25519 key and no FCM token. Report the
    // absence honestly; the caller surfaces it and keeps the local guard
    // working. Never invent or hardcode an identity here.
    throw new Error('شناسهٔ دستگاه (کلید عمومی و توکن اعلان) در مرورگر وب در دسترس نیست');
  }

  async saveServerTrustConfig(options: {
    deviceId: string;
    serverPublicKeyEd25519: string;
    authToken: string;
    apiBaseUrl: string;
  }): Promise<void> {
    window.localStorage.setItem(
      SERVER_TRUST_KEY,
      JSON.stringify({
        deviceId: options.deviceId,
        serverPublicKeyEd25519: options.serverPublicKeyEd25519,
        authToken: options.authToken,
        apiBaseUrl: options.apiBaseUrl,
      }),
    );
    return undefined;
  }

  async startGuardService(): Promise<{ started: boolean }> {
    if (guardLoop !== null) {
      return { started: true };
    }
    let stream: MediaStream;
    try {
      stream = await navigator.mediaDevices.getUserMedia({ audio: true });
    } catch {
      return { started: false };
    }
    const audioContext = new AudioContext();
    try {
      const source = audioContext.createMediaStreamSource(stream);
      const analyser = audioContext.createAnalyser();
      analyser.fftSize = 2048;
      source.connect(analyser);
      const samples = new Float32Array(analyser.fftSize);
      const intervalId = window.setInterval(() => {
        analyser.getFloatTimeDomainData(samples);
        const rms = computeRms(samples);
        this.emit('onAudioLevel', { rms, isSpeech: rms >= SPEECH_RMS_THRESHOLD });
      }, AUDIO_LEVEL_INTERVAL_MS);
      guardLoop = { stream, audioContext, intervalId };
      return { started: true };
    } catch {
      stream.getTracks().forEach((track) => track.stop());
      await audioContext.close();
      return { started: false };
    }
  }

  async stopGuardService(): Promise<{ stopped: boolean }> {
    if (guardLoop === null) {
      return { stopped: false };
    }
    const loop = guardLoop;
    guardLoop = null;
    window.clearInterval(loop.intervalId);
    loop.stream.getTracks().forEach((track) => track.stop());
    await loop.audioContext.close();
    return { stopped: true };
  }

  async lockDeviceNow(options: { dryRun: boolean; modeOverride?: LockEngineMode }): Promise<{
    locked: boolean;
    methodUsed: string;
  }> {
    void options;
    return { locked: false, methodUsed: 'unavailable-web' };
  }

  async getLocalAuditLogs(options: { limit: number }): Promise<{
    events: Array<{
      id: string;
      timestampMs: number;
      source: string;
      cosineScore: number | null;
      phraseMatched: boolean;
      outcome: string;
    }>;
  }> {
    void options;
    return { events: [] };
  }

  async getModelStatus(): Promise<ModelStatusResult> {
    // The browser has no native model directory: report the catalog as
    // missing so the download screen can still render, and never claim
    // the models are ready.
    return {
      ready: false,
      totalBytes: TOTAL_MODEL_DOWNLOAD_BYTES,
      downloadedBytes: 0,
      legacyBytes: 0,
      models: Object.values(MODEL_CATALOG).map((entry) => ({
        key: entry.key,
        sizeBytes: entry.sizeBytes,
        downloadedBytes: 0,
        state: 'missing' as const,
        sourceUrl: `https://${entry.sourceHost}/`,
      })),
    };
  }

  async downloadModels(): Promise<ModelDownloadResult> {
    throw new Error('دانلود مدل‌ها در مرورگر وب در دسترس نیست');
  }

  addListener(
    eventName: 'onAudioLevel' | 'onGuardEvent' | 'onModelDownloadProgress',
    cb:
      | ((data: AudioLevelData) => void)
      | ((data: GuardEventData) => void)
      | ((data: ModelDownloadProgress) => void),
  ): Promise<{ remove: () => Promise<void> }> {
    const set = this.listeners.get(eventName) ?? new Set<ListenerCallback>();
    const stored = cb as ListenerCallback;
    set.add(stored);
    this.listeners.set(eventName, set);
    return Promise.resolve({
      remove: async () => {
        set.delete(stored);
      },
    });
  }
}

export const isNative: boolean = Capacitor.isNativePlatform();

export const voiceLock: VoiceLockPluginContract = registerPlugin<VoiceLockPluginContract>('VoiceLock', {
  web: () => new VoiceLockWeb(),
});
