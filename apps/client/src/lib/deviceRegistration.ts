import { registerDevice } from '../api/client';
import { voiceLock } from '../bridge/voiceLockPlugin';
import { useAuthStore } from '../store/useAuthStore';

/**
 * Post-login device registration (Phase 4 trust wiring).
 *
 * Why the TS layer owns the bootstrap: the native side cannot register
 * itself on a fresh install. ServerApi.registerDevice needs a stored
 * ServerTrust (JWT + deviceId + server key) and TrustStore.getServerTrust
 * returns null until one is saved, while the native saveServerTrustConfig
 * itself rejects without a deviceId and a valid server key. The native
 * registerDevice / retryPendingRegistration paths are re-registration
 * only (FCM token rotation after trust exists). So the order is:
 *
 *   login → getDeviceIdentity() → registerDevice() → saveServerTrustConfig()
 *
 * The device Ed25519 public key and the FCM token come from the native
 * plugin (getDeviceIdentity); nothing here invents, hardcodes or fakes
 * either value. On the web the plugin rejects honestly, registration
 * fails with a Persian message, no trust is saved, and the local
 * (offline) guard keeps working — remote lock is simply unavailable.
 *
 * Exactly-once per login session: the guard is keyed by the current
 * access token, and concurrent calls share one in-flight promise, so
 * React StrictMode double effects / double clicks cannot double-
 * register. A failed attempt sets no marker, so a later login retry
 * can try again. A new login (new access token) registers again; the
 * server treats re-registration with the same FCM token as an update.
 */

export interface DeviceRegistrationResult {
  /** True only when registerDevice AND saveServerTrustConfig both succeeded. */
  registered: boolean;
  /** True when this login session already registered (no second call made). */
  alreadyRegistered: boolean;
  /** Persian message on failure, null on success / already-registered. */
  errorFa: string | null;
  /** Server device id when registration succeeded (or already existed). */
  deviceId: string | null;
}

let registeredForAccessToken: string | null = null;
let inFlight: Promise<DeviceRegistrationResult> | null = null;

/** Test-only reset for the once-per-session guard. */
export function resetDeviceRegistrationGuard(): void {
  registeredForAccessToken = null;
  inFlight = null;
}

function errorMessageFa(error: unknown): string {
  if (typeof error === 'object' && error !== null && 'message_fa' in error) {
    const messageFa = (error as { message_fa?: unknown }).message_fa;
    if (typeof messageFa === 'string' && messageFa.length > 0) {
      return messageFa;
    }
  }
  if (error instanceof Error && error.message.length > 0) {
    return error.message;
  }
  return 'خطایی رخ داد؛ دوباره تلاش کنید.';
}

export function ensureDeviceRegistered(): Promise<DeviceRegistrationResult> {
  if (inFlight !== null) {
    return inFlight;
  }
  const run = (async (): Promise<DeviceRegistrationResult> => {
    try {
      const { accessToken, apiBaseUrl } = useAuthStore.getState();
      if (accessToken === null || accessToken === '') {
        return {
          registered: false,
          alreadyRegistered: false,
          errorFa: 'توکن ورود یافت نشد؛ دوباره وارد شوید',
          deviceId: null,
        };
      }
      if (registeredForAccessToken === accessToken) {
        return {
          registered: false,
          alreadyRegistered: true,
          errorFa: null,
          deviceId: useAuthStore.getState().deviceId,
        };
      }
      const identity = await voiceLock.getDeviceIdentity();
      const result = await registerDevice({
        device_name: identity.deviceName,
        android_model: identity.androidModel,
        fcm_token: identity.fcmToken,
        device_public_key_ed25519: identity.devicePublicKeyEd25519,
      });
      // Trust is saved ONLY after the server registration succeeded.
      // A failure here (or above) leaves the device untrusted: the FCM
      // service keeps dropping commands with REJECTED_NO_TRUST.
      await voiceLock.saveServerTrustConfig({
        deviceId: result.device_id,
        serverPublicKeyEd25519: result.server_public_key_ed25519,
        authToken: accessToken,
        apiBaseUrl,
      });
      registeredForAccessToken = accessToken;
      return {
        registered: true,
        alreadyRegistered: false,
        errorFa: null,
        deviceId: result.device_id,
      };
    } catch (error) {
      return {
        registered: false,
        alreadyRegistered: false,
        errorFa: errorMessageFa(error),
        deviceId: null,
      };
    } finally {
      inFlight = null;
    }
  })();
  inFlight = run;
  return run;
}
