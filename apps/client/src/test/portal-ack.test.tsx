/**
 * Remote-lock portal: "awaiting execution confirmation" (R1 real states).
 *
 * After verify-and-lock or the emergency PIN, the portal must show
 * "awaiting confirmation" until a real LOCK_ACKED event arrives — it
 * must never show "locked" on dispatch alone. The emergency-PIN path
 * used to show only "command sent" with no ACK wait at all; it now
 * arms the same ACK poll as the voice path.
 */
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';

vi.mock('../api/client', () => ({
  emergencyPin: vi.fn(),
  getChallenge: vi.fn(),
  listEvents: vi.fn(),
  verifyAndLock: vi.fn(),
}));

import { emergencyPin, listEvents } from '../api/client';
import { RemoteLockPortal } from '../screens/RemoteLockPortal';
import { useAuthStore } from '../store/useAuthStore';

const mockEmergencyPin = vi.mocked(emergencyPin);
const mockListEvents = vi.mocked(listEvents);

const PIN_OUT = {
  outcome: 'LOCK_DISPATCHED',
  command_id: 'cmd-1',
  device_id: 'device-1',
  event_id: 'event-1',
  issued_at_ms: Date.now() - 1000,
};

function openPinModal(): void {
  fireEvent.click(screen.getByRole('button', { name: 'قفل اضطراری با پین ۶ رقمی' }));
}

function fillPinForm(): void {
  fireEvent.change(screen.getByLabelText('رمز عبور'), { target: { value: 's3cret-pass' } });
  fireEvent.change(screen.getByLabelText('پین اضطراری ۶ رقمی'), { target: { value: '123456' } });
}

beforeEach(() => {
  vi.clearAllMocks();
  useAuthStore.getState().setAuth({
    accessToken: 'access-1',
    refreshToken: 'refresh-1',
    phoneOrEmail: 'user@example.test',
    deviceId: 'device-1',
    deviceName: 'دستگاه من',
  });
  mockEmergencyPin.mockResolvedValue(PIN_OUT);
  mockListEvents.mockResolvedValue({ device_id: 'device-1', events: [] });
});

describe('emergency PIN acknowledgement', () => {
  it('shows "awaiting confirmation" after dispatch, not "locked"', async () => {
    render(<RemoteLockPortal />);
    openPinModal();
    fillPinForm();
    fireEvent.click(screen.getByRole('button', { name: 'ارسال فرمان قفل' }));
    await waitFor(() =>
      expect(screen.getByText('فرمان قفل اضطراری ارسال شد — در انتظار تأیید گوشی')).not.toBeNull(),
    );
    expect(screen.getByText('در انتظار تأیید قفل از گوشی…')).not.toBeNull();
    expect(screen.queryByText('قفل تأیید شد — LOCK_ACKED')).toBeNull();
    // The ACK poll effect fires after the render that sets waiting;
    // wait for it instead of asserting synchronously.
    await waitFor(() => expect(mockListEvents).toHaveBeenCalled());
  });

  it('shows LOCK_ACKED only when a real ack event arrives', async () => {
    mockListEvents.mockResolvedValue({
      device_id: 'device-1',
      events: [
        {
          id: 'event-1',
          trigger_source: 'remote_pin_fallback',
          cosine_score: null,
          spoof_bonafide_prob: null,
          asr_transcript_fa: null,
          challenge_matched: null,
          outcome: 'LOCK_ACKED',
          created_at: new Date().toISOString(),
        },
      ],
    });
    render(<RemoteLockPortal />);
    openPinModal();
    fillPinForm();
    fireEvent.click(screen.getByRole('button', { name: 'ارسال فرمان قفل' }));
    await waitFor(() =>
      expect(screen.getByText('قفل تأیید شد — LOCK_ACKED')).not.toBeNull(),
    );
  });
});
