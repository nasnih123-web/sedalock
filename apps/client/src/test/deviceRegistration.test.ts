/**
 * Device registration wiring (Phase 4 trust wiring).
 *
 * Covers src/lib/deviceRegistration.ts: after login the app fetches the
 * native device identity, registers over HTTP, and only then saves the
 * server trust config — exactly once per login session, sharing one
 * in-flight call. Failures surface a Persian message and save no trust.
 * The bridge and the API client are mocked; the real zustand auth store
 * supplies the access token / apiBaseUrl, as in production.
 */
import { beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('../bridge/voiceLockPlugin', () => ({
  isNative: false,
  voiceLock: {
    getDeviceIdentity: vi.fn(),
    saveServerTrustConfig: vi.fn(),
  },
}));

vi.mock('../api/client', () => ({
  registerDevice: vi.fn(),
}));

import { registerDevice } from '../api/client';
import { voiceLock } from '../bridge/voiceLockPlugin';
import {
  ensureDeviceRegistered,
  resetDeviceRegistrationGuard,
} from '../lib/deviceRegistration';
import { useAuthStore } from '../store/useAuthStore';

const mockGetDeviceIdentity = vi.mocked(voiceLock.getDeviceIdentity);
const mockSaveServerTrustConfig = vi.mocked(voiceLock.saveServerTrustConfig);
const mockRegisterDevice = vi.mocked(registerDevice);

const IDENTITY = {
  devicePublicKeyEd25519: 'AAAACCCCAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=',
  fcmToken: 'fcm-token-1',
  androidModel: 'Pixel 8',
  deviceName: 'SedaLock Google Pixel 8',
};

const REGISTER_OUT = {
  device_id: 'device-1',
  server_public_key_ed25519: 'BBBBDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD=',
  server_signing_kid: 'kid-1',
};

function logIn(accessToken = 'access-1'): void {
  useAuthStore.getState().setAuth({
    accessToken,
    refreshToken: 'refresh-1',
    phoneOrEmail: 'user@example.test',
  });
  useAuthStore.getState().setApiBaseUrl('https://api.example.test');
}

beforeEach(() => {
  resetDeviceRegistrationGuard();
  useAuthStore.getState().clearAuth();
  vi.clearAllMocks();
  mockGetDeviceIdentity.mockResolvedValue(IDENTITY);
  mockRegisterDevice.mockResolvedValue(REGISTER_OUT);
  mockSaveServerTrustConfig.mockResolvedValue(undefined);
  logIn();
});

describe('ensureDeviceRegistered', () => {
  it('registers with the plugin identity and saves server trust', async () => {
    const result = await ensureDeviceRegistered();

    expect(result).toEqual({
      registered: true,
      alreadyRegistered: false,
      errorFa: null,
      deviceId: 'device-1',
    });
    expect(mockGetDeviceIdentity).toHaveBeenCalledTimes(1);
    expect(mockRegisterDevice).toHaveBeenCalledTimes(1);
    expect(mockRegisterDevice).toHaveBeenCalledWith({
      device_name: 'SedaLock Google Pixel 8',
      android_model: 'Pixel 8',
      fcm_token: 'fcm-token-1',
      device_public_key_ed25519: IDENTITY.devicePublicKeyEd25519,
    });
    expect(mockSaveServerTrustConfig).toHaveBeenCalledTimes(1);
    expect(mockSaveServerTrustConfig).toHaveBeenCalledWith({
      deviceId: 'device-1',
      serverPublicKeyEd25519: REGISTER_OUT.server_public_key_ed25519,
      authToken: 'access-1',
      apiBaseUrl: 'https://api.example.test',
    });
  });

  it('registers exactly once per login session, sharing concurrent calls', async () => {
    const [first, second] = await Promise.all([
      ensureDeviceRegistered(),
      ensureDeviceRegistered(),
    ]);
    const third = await ensureDeviceRegistered();

    expect(first.registered).toBe(true);
    expect(second.registered).toBe(true);
    expect(third.alreadyRegistered).toBe(true);
    expect(third.errorFa).toBeNull();
    expect(mockRegisterDevice).toHaveBeenCalledTimes(1);
    expect(mockSaveServerTrustConfig).toHaveBeenCalledTimes(1);
  });

  it('registers again after a new login (new access token)', async () => {
    await ensureDeviceRegistered();
    logIn('access-2');

    const result = await ensureDeviceRegistered();

    expect(result.registered).toBe(true);
    expect(mockRegisterDevice).toHaveBeenCalledTimes(2);
    expect(mockSaveServerTrustConfig).toHaveBeenCalledTimes(2);
    expect(mockSaveServerTrustConfig).toHaveBeenLastCalledWith(
      expect.objectContaining({ authToken: 'access-2' }),
    );
  });

  it('a failed identity lookup surfaces a Persian error and saves no trust', async () => {
    mockGetDeviceIdentity.mockRejectedValueOnce(
      new Error('شناسهٔ دستگاه (کلید عمومی و توکن اعلان) در مرورگر وب در دسترس نیست'),
    );

    const result = await ensureDeviceRegistered();

    expect(result.registered).toBe(false);
    expect(result.alreadyRegistered).toBe(false);
    expect(result.errorFa).toBe(
      'شناسهٔ دستگاه (کلید عمومی و توکن اعلان) در مرورگر وب در دسترس نیست',
    );
    expect(result.deviceId).toBeNull();
    expect(mockRegisterDevice).not.toHaveBeenCalled();
    expect(mockSaveServerTrustConfig).not.toHaveBeenCalled();

    // The failure sets no marker: a later attempt may succeed.
    const retry = await ensureDeviceRegistered();
    expect(retry.registered).toBe(true);
    expect(mockSaveServerTrustConfig).toHaveBeenCalledTimes(1);
  });

  it('a failed server registration saves no trust', async () => {
    mockRegisterDevice.mockRejectedValueOnce({
      message_fa: 'خطا در ارتباط با سرور',
    } as never);

    const result = await ensureDeviceRegistered();

    expect(result.registered).toBe(false);
    expect(result.errorFa).toBe('خطا در ارتباط با سرور');
    expect(mockSaveServerTrustConfig).not.toHaveBeenCalled();
  });

  it('a failed trust save reports the error and does not mark the session registered', async () => {
    mockSaveServerTrustConfig.mockRejectedValueOnce(
      new Error('ذخیرهٔ اطلاعات سرور انجام نشد'),
    );

    const first = await ensureDeviceRegistered();
    expect(first.registered).toBe(false);
    expect(first.errorFa).toBe('ذخیرهٔ اطلاعات سرور انجام نشد');

    // Not marked: the next attempt re-registers (server-side idempotent).
    const second = await ensureDeviceRegistered();
    expect(second.registered).toBe(true);
    expect(mockRegisterDevice).toHaveBeenCalledTimes(2);
  });

  it('does nothing useful without a login', async () => {
    useAuthStore.getState().clearAuth();

    const result = await ensureDeviceRegistered();

    expect(result.registered).toBe(false);
    expect(result.errorFa).not.toBeNull();
    expect(mockGetDeviceIdentity).not.toHaveBeenCalled();
    expect(mockRegisterDevice).not.toHaveBeenCalled();
    expect(mockSaveServerTrustConfig).not.toHaveBeenCalled();
  });
});
