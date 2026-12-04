/**
 * App-start device registration (R1 trust-wiring gap, INITIAL_STATE §10).
 *
 * OnboardingWizard calls ensureDeviceRegistered() only after login /
 * register. A returning user with a persisted session never passes the
 * login screen, so App must register on startup when a session exists —
 * and must NOT call it without a session. The lib's exactly-once guard
 * is mocked out here; what this file proves is the App wiring itself.
 */
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { render, waitFor } from '@testing-library/react';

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

describe('app-start device registration', () => {
  it('registers the device on startup for a persisted session', async () => {
    useAuthStore.getState().setAuth({
      accessToken: 'access-1',
      refreshToken: 'refresh-1',
      phoneOrEmail: 'user@example.test',
      deviceId: 'device-1',
    });
    useAppStore.setState({ onboardingDone: true });
    render(<App />);
    await waitFor(() => expect(mockEnsure).toHaveBeenCalledTimes(1));
  });

  it('does not register without a session (no access token)', async () => {
    useAppStore.setState({ onboardingDone: true });
    render(<App />);
    await waitFor(() => expect(mockEnsure).not.toHaveBeenCalled());
  });

  it('does not register before onboarding is done', async () => {
    useAuthStore.getState().setAuth({
      accessToken: 'access-1',
      refreshToken: 'refresh-1',
      phoneOrEmail: 'user@example.test',
    });
    useAppStore.setState({ onboardingDone: false });
    render(<App />);
    await waitFor(() => expect(mockEnsure).not.toHaveBeenCalled());
  });
});
