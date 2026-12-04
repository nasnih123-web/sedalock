/**
 * Guard stop must follow the real native state (R1 real states).
 *
 * stopGuardService returns stopped=false both when the service was not
 * running and when the stop failed — so the dashboard used to show
 * "off" unconditionally after a stop attempt, even while the guard was
 * still listening. It now re-reads getGuardStatus() after stopping and
 * shows listening/off from that real status.
 */
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';

vi.mock('../bridge/voiceLockPlugin', () => ({
  isNative: true,
  voiceLock: {
    getGuardStatus: vi.fn(),
    startGuardService: vi.fn(),
    stopGuardService: vi.fn(),
    addListener: vi.fn(),
  },
}));

import { voiceLock } from '../bridge/voiceLockPlugin';
import { GuardDashboard } from '../screens/GuardDashboard';
import { useAuthStore } from '../store/useAuthStore';
import { useGuardStore } from '../store/useGuardStore';

const mockGetGuardStatus = vi.mocked(voiceLock.getGuardStatus);
const mockStopGuardService = vi.mocked(voiceLock.stopGuardService);

const LISTENING_STATUS = {
  isListening: true,
  isDeviceAdminActive: true,
  isAccessibilityActive: false,
  hasMicPermission: true,
  hasNotificationPermission: true,
  isBatteryUnrestricted: true,
  hasLocalVoiceprint: true,
  lockMode: 'device_admin' as const,
  similarityThreshold: 0.65,
  customPhraseFa: 'گوشی قفل شو',
};

const STOPPED_STATUS = { ...LISTENING_STATUS, isListening: false };

beforeEach(() => {
  vi.clearAllMocks();
  useAuthStore.getState().setAuth({
    accessToken: 'access-1',
    refreshToken: 'refresh-1',
    phoneOrEmail: 'user@example.test',
    deviceId: 'device-1',
    deviceName: 'دستگاه من',
  });
  useGuardStore.setState({
    guard: LISTENING_STATUS,
    isListening: true,
    isSpeech: false,
    audioLevel: 0,
    lastEvent: null,
  });
});

async function clickLens(): Promise<void> {
  fireEvent.click(screen.getByRole('button', { name: 'روشن یا خاموش کردن نگهبان صوتی' }));
  await waitFor(() => expect(mockStopGuardService).toHaveBeenCalledTimes(1));
}

describe('guard stop follows the real status', () => {
  it('keeps showing "listening" when the stop fails and the guard still runs', async () => {
    mockGetGuardStatus.mockResolvedValue(LISTENING_STATUS);
    mockStopGuardService.mockResolvedValue({ stopped: false });
    render(<GuardDashboard />);
    await clickLens();
    await waitFor(() =>
      expect(screen.getByText('توقف نگهبان با خطا روبه‌رو شد.')).not.toBeNull(),
    );
    expect(screen.getByText('در حال گوش دادن')).not.toBeNull();
    expect(useGuardStore.getState().isListening).toBe(true);
  });

  it('shows "off" when the stop succeeds and the guard reports stopped', async () => {
    mockGetGuardStatus
      .mockResolvedValueOnce(LISTENING_STATUS)
      .mockResolvedValueOnce(STOPPED_STATUS);
    mockStopGuardService.mockResolvedValue({ stopped: true });
    render(<GuardDashboard />);
    await clickLens();
    await waitFor(() => expect(screen.getByText('خاموش')).not.toBeNull());
    expect(useGuardStore.getState().isListening).toBe(false);
  });
});
