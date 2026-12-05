import { useAuthStore } from '../store/useAuthStore';

/**
 * Typed client for the SedaLock API (see apps/backend/app/api/*.py and
 * app/core/errors.py). All routes live under /api/v1.
 */

export class ApiError extends Error {
  readonly status: number;
  readonly error_code: string;
  readonly message_fa: string;
  readonly details?: unknown;

  constructor(status: number, error_code: string, message_fa: string, details?: unknown) {
    super(message_fa);
    this.name = 'ApiError';
    this.status = status;
    this.error_code = error_code;
    this.message_fa = message_fa;
    this.details = details;
  }
}

interface ErrorEnvelope {
  error_code?: string;
  message_fa?: string;
  details?: unknown;
}

function parseErrorEnvelope(body: unknown): ErrorEnvelope {
  if (typeof body === 'object' && body !== null) {
    return body as ErrorEnvelope;
  }
  return {};
}

async function readError(response: Response): Promise<ApiError> {
  let envelope: ErrorEnvelope = {};
  try {
    envelope = parseErrorEnvelope(await response.json());
  } catch {
    envelope = {};
  }
  return new ApiError(
    response.status,
    envelope.error_code ?? 'UNKNOWN_ERROR',
    envelope.message_fa ?? 'خطای سرور',
    envelope.details,
  );
}

function apiBase(): string {
  return useAuthStore.getState().apiBaseUrl.replace(/\/$/, '');
}

async function requestRaw(
  path: string,
  init: RequestInit,
  withAuth: boolean,
): Promise<unknown> {
  const headers = new Headers(init.headers);
  if (withAuth) {
    const accessToken = useAuthStore.getState().accessToken;
    if (accessToken !== null) {
      headers.set('Authorization', `Bearer ${accessToken}`);
    }
  }
  const response = await fetch(`${apiBase()}/api/v1${path}`, { ...init, headers });
  if (!response.ok) {
    throw await readError(response);
  }
  if (response.status === 204) {
    return null;
  }
  return (await response.json()) as unknown;
}

async function apiFetch(path: string, init: RequestInit, withAuth = true): Promise<unknown> {
  try {
    return await requestRaw(path, init, withAuth);
  } catch (error) {
    if (!(error instanceof ApiError) || error.status !== 401 || !withAuth) {
      throw error;
    }
    const refreshed = await refreshTokens();
    if (!refreshed) {
      // 401 پس از رفرش ناموفق: فقط نشست را پایان می‌دهیم (logout)، نه
      // reset کامل — deviceId باید بماند تا ورود بعدی همان دستگاه را
      // دوباره ثبت کند، نه یک دستگاه تازه.
      useAuthStore.getState().logout();
      throw error;
    }
    return requestRaw(path, init, withAuth);
  }
}

function jsonInit(method: string, body: unknown): RequestInit {
  return {
    method,
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  };
}

/* ------------------------------------------------------------------ */
/* Auth                                                                */
/* ------------------------------------------------------------------ */

export interface TokenOut {
  access_token: string;
  refresh_token: string;
  token_type: string;
}

export interface RegisterInput {
  phone_or_email: string;
  password: string;
  display_name: string;
  emergency_pin: string;
}

export interface LoginInput {
  phone_or_email: string;
  password: string;
}

export async function register(input: RegisterInput): Promise<TokenOut> {
  const tokens = (await apiFetch('/auth/register', jsonInit('POST', input), false)) as TokenOut;
  useAuthStore.getState().setAuth({
    accessToken: tokens.access_token,
    refreshToken: tokens.refresh_token,
    displayName: input.display_name,
    phoneOrEmail: input.phone_or_email,
  });
  return tokens;
}

export async function login(input: LoginInput): Promise<TokenOut> {
  const tokens = (await apiFetch('/auth/login', jsonInit('POST', input), false)) as TokenOut;
  useAuthStore.getState().setAuth({
    accessToken: tokens.access_token,
    refreshToken: tokens.refresh_token,
    phoneOrEmail: input.phone_or_email,
  });
  return tokens;
}

export async function refreshTokens(): Promise<TokenOut | null> {
  const refreshToken = useAuthStore.getState().refreshToken;
  if (refreshToken === null) {
    return null;
  }
  try {
    const tokens = (await requestRaw(
      '/auth/refresh',
      jsonInit('POST', { refresh_token: refreshToken }),
      false,
    )) as TokenOut;
    useAuthStore.getState().setAuth({
      accessToken: tokens.access_token,
      refreshToken: tokens.refresh_token,
    });
    return tokens;
  } catch {
    return null;
  }
}

/* ------------------------------------------------------------------ */
/* Password reset (no auth needed)                                     */
/* ------------------------------------------------------------------ */

export interface RequestPasswordResetInput {
  phone_or_email: string;
}

export interface RequestPasswordResetOut {
  message: string;
}

/** Always returns the same generic message, whether or not the account
 *  exists -- the server never leaks account existence. */
export async function requestPasswordReset(
  input: RequestPasswordResetInput,
): Promise<RequestPasswordResetOut> {
  return (await apiFetch('/auth/request-reset', jsonInit('POST', input), false)) as RequestPasswordResetOut;
}

export interface ConfirmPasswordResetInput {
  token: string;
  new_password: string;
}

export interface ConfirmPasswordResetOut {
  password_reset: boolean;
}

export async function confirmPasswordReset(
  input: ConfirmPasswordResetInput,
): Promise<ConfirmPasswordResetOut> {
  return (await apiFetch('/auth/confirm-reset', jsonInit('POST', input), false)) as ConfirmPasswordResetOut;
}

/* ------------------------------------------------------------------ */
/* Devices                                                             */
/* ------------------------------------------------------------------ */

export interface RegisterDeviceInput {
  device_name: string;
  android_model: string;
  fcm_token: string;
  device_public_key_ed25519: string;
}

export interface RegisterDeviceOut {
  device_id: string;
  server_public_key_ed25519: string;
  server_signing_kid: string;
}

export interface DeviceSettingsPatch {
  fcm_token?: string | null;
  lock_mode?: 'device_admin' | 'accessibility';
  similarity_threshold?: number;
  is_armed?: boolean;
}

export interface DeviceSummary {
  device_id: string;
  device_name: string;
  android_model: string;
  fcm_token: string;
  lock_mode: string;
  similarity_threshold: number;
  is_armed: boolean;
  last_seen_at: string;
  created_at: string;
}

export async function registerDevice(input: RegisterDeviceInput): Promise<RegisterDeviceOut> {
  const result = (await apiFetch('/devices/register', jsonInit('POST', input))) as RegisterDeviceOut;
  useAuthStore.getState().setAuth({ deviceId: result.device_id, deviceName: input.device_name });
  return result;
}

export async function patchDeviceSettings(
  deviceId: string,
  patch: DeviceSettingsPatch,
): Promise<DeviceSummary> {
  return (await apiFetch(
    `/devices/${encodeURIComponent(deviceId)}/settings`,
    jsonInit('PATCH', patch),
  )) as DeviceSummary;
}

/* ------------------------------------------------------------------ */
/* Voiceprint                                                          */
/* ------------------------------------------------------------------ */

export interface SyncVoiceprintInput {
  model_version: string;
  centroid_embedding: number[];
  intra_speaker_std: number;
  sample_count: number;
  custom_local_phrase_fa: string;
}

export interface SyncVoiceprintOut {
  user_id: string;
  model_version: string;
  sample_count: number;
  updated_at: string;
}

export async function syncVoiceprint(input: SyncVoiceprintInput): Promise<SyncVoiceprintOut> {
  return (await apiFetch('/voiceprint/sync', jsonInit('POST', input))) as SyncVoiceprintOut;
}

export interface EnrollAudioOut {
  model_version: string;
  sample_count: number;
  intra_speaker_std: number;
  centroid_norm: number;
}

export async function enrollAudio(formData: FormData): Promise<EnrollAudioOut> {
  return (await apiFetch('/voiceprint/enroll-audio', { method: 'POST', body: formData })) as EnrollAudioOut;
}

/* ------------------------------------------------------------------ */
/* Remote lock                                                         */
/* ------------------------------------------------------------------ */

export interface ChallengeOut {
  challenge_id: string;
  challenge_text_fa: string;
  nonce: string;
  expires_in_seconds: number;
}

export async function getChallenge(deviceId: string): Promise<ChallengeOut> {
  return (await apiFetch(
    '/remote-lock/challenge',
    jsonInit('POST', { device_id: deviceId }),
  )) as ChallengeOut;
}

export interface VerifyAndLockOut {
  outcome: string;
  command_id: string;
  device_id: string;
  event_id: string;
  issued_at_ms: number;
}

export async function verifyAndLock(formData: FormData): Promise<VerifyAndLockOut> {
  return (await apiFetch('/remote-lock/verify-and-lock', { method: 'POST', body: formData })) as VerifyAndLockOut;
}

export interface EmergencyPinInput {
  device_id: string;
  password: string;
  emergency_pin: string;
}

export async function emergencyPin(input: EmergencyPinInput): Promise<VerifyAndLockOut> {
  return (await apiFetch('/remote-lock/emergency-pin', jsonInit('POST', input))) as VerifyAndLockOut;
}

/* ------------------------------------------------------------------ */
/* Events                                                              */
/* ------------------------------------------------------------------ */

export interface LockEventOut {
  id: string;
  trigger_source: string;
  cosine_score: number | null;
  spoof_bonafide_prob: number | null;
  asr_transcript_fa: string | null;
  challenge_matched: boolean | null;
  outcome: string;
  created_at: string;
}

export interface ListEventsOut {
  device_id: string;
  events: LockEventOut[];
}

export async function listEvents(deviceId: string, limit = 30): Promise<ListEventsOut> {
  const query = new URLSearchParams({ device_id: deviceId, limit: String(limit) });
  return (await apiFetch(`/events/?${query.toString()}`, { method: 'GET' })) as ListEventsOut;
}
