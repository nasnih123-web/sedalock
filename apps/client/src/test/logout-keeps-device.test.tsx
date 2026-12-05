/**
 * Logout keeps device-level state (Issue 4).
 *
 * خروج فقط نشست را پایان می‌دهد: توکن‌ها پاک می‌شوند، ولی ثبت دستگاه
 * (deviceId/deviceName)، اثر صدا و دسترسی‌ها — که سطح دستگاه‌اند —
 * می‌مانند. پس از خروج، کاربرِ برگشتی (راه‌اندازی تکمیل‌شده، بدون
 * توکن) صفحهٔ ورود را می‌بیند، نه داشبوردِ بی‌نشست؛ و ورود دوباره او
 * را به ثبت دوبارهٔ صدا یا دسترسی‌ها وادار نمی‌کند.
 */
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/react';

vi.mock('../lib/deviceRegistration', () => ({
  ensureDeviceRegistered: vi.fn(),
}));

vi.mock('../bridge/voiceLockPlugin', () => ({
  isNative: false,
  voiceLock: {
    getGuardStatus: vi.fn().mockResolvedValue(null),
  },
}));

import { ensureDeviceRegistered } from '../lib/deviceRegistration';
import { App } from '../App';
import { useAppStore } from '../store/useAppStore';
import { useAuthStore } from '../store/useAuthStore';

const mockEnsure = vi.mocked(ensureDeviceRegistered);

function logInWithDevice(): void {
  useAuthStore.getState().setAuth({
    accessToken: 'access-1',
    refreshToken: 'refresh-1',
    displayName: 'حسین',
    phoneOrEmail: 'user@example.test',
    deviceId: 'device-1',
    deviceName: 'POCO X5 5G',
  });
  useAuthStore.getState().setApiBaseUrl('https://api.example.test');
}

beforeEach(() => {
  vi.clearAllMocks();
  mockEnsure.mockResolvedValue({
    registered: false,
    alreadyRegistered: true,
    errorFa: null,
    deviceId: 'device-1',
  });
  useAuthStore.getState().clearAuth();
  useAppStore.setState({
    tab: 'guard',
    onboardingDone: false,
    enrollmentSheetOpen: false,
  });
});

describe('useAuthStore.logout', () => {
  it('ends the session only: tokens go, device registration stays', () => {
    logInWithDevice();
    useAuthStore.getState().logout();
    const state = useAuthStore.getState();
    expect(state.accessToken).toBeNull();
    expect(state.refreshToken).toBeNull();
    expect(state.displayName).toBeNull();
    expect(state.phoneOrEmail).toBeNull();
    expect(state.deviceId).toBe('device-1');
    expect(state.deviceName).toBe('POCO X5 5G');
    expect(state.apiBaseUrl).toBe('https://api.example.test');
  });

  it('clearAuth still fully resets (tests / unrecoverable auth failure)', () => {
    logInWithDevice();
    useAuthStore.getState().clearAuth();
    const state = useAuthStore.getState();
    expect(state.accessToken).toBeNull();
    expect(state.deviceId).toBeNull();
    expect(state.deviceName).toBeNull();
  });
});

describe('App after logout', () => {
  it('shows the login screen for a returning user with no session', async () => {
    // راه‌اندازی تکمیل‌شده، ثبت دستگاه سر جایش، ولی نشست نیست
    // (وضعیت دقیقاً پس از خروج).
    useAuthStore.getState().setAuth({
      deviceId: 'device-1',
      deviceName: 'POCO X5 5G',
    });
    useAppStore.setState({ onboardingDone: true });
    render(<App />);
    expect(
      await screen.findByRole('heading', { name: 'ورود به سپر صوتی' }),
    ).not.toBeNull();
    await waitFor(() => expect(mockEnsure).not.toHaveBeenCalled());
  });

  it('shows the dashboard again once the session exists', async () => {
    logInWithDevice();
    useAppStore.setState({ onboardingDone: true });
    render(<App />);
    expect(
      await screen.findByText('نگهبان خاموش است'),
    ).not.toBeNull();
    expect(
      screen.queryByRole('heading', { name: 'ورود به سپر صوتی' }),
    ).toBeNull();
  });
});
