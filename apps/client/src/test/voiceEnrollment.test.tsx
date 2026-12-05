/**
 * VoiceEnrollment (issue 2):
 *  - the sample counter must never show a numerator above 5: after 5
 *    accepted samples a further tap retries finalization instead of
 *    recording a 6th sample ("6 از 5" bug);
 *  - the download section renders one row per model (name, source,
 *    size, progress) and the download button resumes from the partial
 *    position instead of restarting.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';

vi.mock('../bridge/voiceLockPlugin', () => ({
  isNative: true,
  voiceLock: {
    addListener: vi.fn(),
    getGuardStatus: vi.fn(),
    getModelStatus: vi.fn(),
    downloadModels: vi.fn(),
    recordEnrollmentSample: vi.fn(),
    finalizeVoiceprint: vi.fn(),
  },
}));

vi.mock('../api/client', () => ({
  syncVoiceprint: vi.fn(),
}));

import { voiceLock } from '../bridge/voiceLockPlugin';
import { VoiceEnrollment } from '../screens/VoiceEnrollment';

const mockAddListener = vi.mocked(voiceLock.addListener);
const mockGetModelStatus = vi.mocked(voiceLock.getModelStatus);
const mockDownloadModels = vi.mocked(voiceLock.downloadModels);
const mockRecordSample = vi.mocked(voiceLock.recordEnrollmentSample);
const mockFinalize = vi.mocked(voiceLock.finalizeVoiceprint);

const READY_STATUS = {
  ready: true,
  totalBytes: 406_845_706,
  downloadedBytes: 406_845_706,
  legacyBytes: 0,
  models: [
    {
      key: 'campplus',
      sizeBytes: 28_281_164,
      downloadedBytes: 28_281_164,
      state: 'ready' as const,
      sourceUrl: 'https://huggingface.co/kouhxp/x',
    },
    {
      key: 'silero_vad',
      sizeBytes: 2_313_101,
      downloadedBytes: 2_313_101,
      state: 'ready' as const,
      sourceUrl: 'https://github.com/k2-fsa/x',
    },
    {
      key: 'aasist_l',
      sizeBytes: 766_114,
      downloadedBytes: 766_114,
      state: 'ready' as const,
      sourceUrl: 'https://huggingface.co/SpeechAntiSpoofingBenchmarks/x',
    },
    {
      key: 'whisper_encoder',
      sizeBytes: 112_442_483,
      downloadedBytes: 112_442_483,
      state: 'ready' as const,
      sourceUrl: 'https://huggingface.co/csukuangfj/x',
    },
    {
      key: 'whisper_decoder',
      sizeBytes: 262_226_114,
      downloadedBytes: 262_226_114,
      state: 'ready' as const,
      sourceUrl: 'https://huggingface.co/csukuangfj/x',
    },
    {
      key: 'whisper_tokens',
      sizeBytes: 816_730,
      downloadedBytes: 816_730,
      state: 'ready' as const,
      sourceUrl: 'https://huggingface.co/csukuangfj/x',
    },
  ],
};

const PARTIAL_STATUS = {
  ...READY_STATUS,
  ready: false,
  downloadedBytes: 29_281_164,
  legacyBytes: 1_038_687_114,
  models: READY_STATUS.models.map((model) => {
    if (model.key === 'campplus') {
      return model;
    }
    if (model.key === 'silero_vad') {
      return { ...model, downloadedBytes: 1_000_000, state: 'partial' as const };
    }
    return { ...model, downloadedBytes: 0, state: 'missing' as const };
  }),
};

function renderSheet() {
  return render(<VoiceEnrollment open onOpenChange={() => undefined} />);
}

beforeEach(() => {
  vi.clearAllMocks();
  mockAddListener.mockResolvedValue({ remove: async () => undefined });
  mockGetModelStatus.mockResolvedValue(READY_STATUS);
  mockRecordSample.mockImplementation(async (options: { sampleIndex: number }) => ({
    sampleIndex: options.sampleIndex,
    durationMs: 3000,
    rmsEnergy: 0.5,
    accepted: true,
  }));
  mockFinalize.mockRejectedValue(new Error('دانلود مدل‌های صدا کامل نشد'));
});

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('sample counter', () => {
  it('never records a 6th sample: after 5 accepts the button retries finalization', async () => {
    renderSheet();
    await waitFor(() => expect(screen.getByText('مدل‌های صدا آماده‌اند.')).not.toBeNull());

    for (let expected = 1; expected <= 5; expected += 1) {
      const button = screen.getByRole('button', { name: 'نگه دارید و عبارت را بگویید' });
      fireEvent.click(button);
      await waitFor(() =>
        expect(screen.getByText(`${expected} از 5 نمونه ثبت شد`)).not.toBeNull(),
      );
    }

    // Finalization failed (models), so the sheet offers a retry with a
    // different label — and the retry must NOT record another sample.
    await waitFor(() =>
      expect(
        screen.getByRole('button', { name: 'تکمیل ثبت اثر صدا' }),
      ).not.toBeNull(),
    );
    expect(mockFinalize).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByRole('button', { name: 'تکمیل ثبت اثر صدا' }));
    await waitFor(() => expect(mockFinalize).toHaveBeenCalledTimes(2));

    expect(mockRecordSample).toHaveBeenCalledTimes(5);
    expect(screen.getByText('5 از 5 نمونه ثبت شد')).not.toBeNull();
    expect(screen.queryByText('6 از 5 نمونه ثبت شد')).toBeNull();
  });
});

describe('model download section', () => {
  it('renders one row per model with source, size and state, and resumes', async () => {
    mockGetModelStatus.mockResolvedValueOnce(PARTIAL_STATUS);
    renderSheet();

    await waitFor(() => expect(screen.getByText('دانلود مدل‌های صدا')).not.toBeNull());
    expect(screen.getByText('تشخیص گوینده (CAM++)')).not.toBeNull();
    expect(screen.getByText('تشخیص گفتار (Silero VAD)')).not.toBeNull();
    expect(screen.getByText('بازشناسی گفتار Whisper small — رمزگذار')).not.toBeNull();
    expect(screen.getByText('آماده')).not.toBeNull();
    expect(screen.getByText('نیمه‌کاره')).not.toBeNull();
    expect(screen.getAllByText('دانلود نشده')).toHaveLength(4);
    expect(screen.getAllByText(/منبع: huggingface\.co/)).toHaveLength(5);
    expect(screen.getAllByText(/منبع: github\.com/)).toHaveLength(1);
    // The old ~1 GB Whisper dir is still on disk and will be freed.
    expect(screen.getByText(/مدل قدیمی ویسپر/)).not.toBeNull();
    // Recording stays blocked until the models are ready.
    expect(
      (
        screen.getByRole('button', {
          name: 'نگه دارید و عبارت را بگویید',
        }) as HTMLButtonElement
      ).disabled,
    ).toBe(true);

    // Partial download: the button offers to resume, not restart.
    const resumeButton = screen.getByRole('button', { name: 'ادامهٔ دانلود' });
    mockDownloadModels.mockResolvedValue({ ready: true });
    mockGetModelStatus.mockResolvedValueOnce(READY_STATUS);
    fireEvent.click(resumeButton);
    await waitFor(() => expect(mockDownloadModels).toHaveBeenCalledTimes(1));
    await waitFor(() =>
      expect(screen.getByText('مدل‌های صدا آماده‌اند.')).not.toBeNull(),
    );
    expect(screen.queryByText('دانلود مدل‌های صدا')).toBeNull();
  });

  it('shows the download error and keeps the resume position on failure', async () => {
    mockGetModelStatus.mockResolvedValueOnce(PARTIAL_STATUS);
    renderSheet();
    await waitFor(() => expect(screen.getByText('دانلود مدل‌های صدا')).not.toBeNull());

    mockDownloadModels.mockResolvedValue({
      ready: false,
      errorFa: 'دانلود مدل‌ها کامل نشد؛ اتصال اینترنت را بررسی کنید و دوباره تلاش کنید.',
    });
    mockGetModelStatus.mockResolvedValueOnce(PARTIAL_STATUS);
    fireEvent.click(screen.getByRole('button', { name: 'ادامهٔ دانلود' }));
    await waitFor(() =>
      expect(
        screen.getByText('دانلود مدل‌ها کامل نشد؛ اتصال اینترنت را بررسی کنید و دوباره تلاش کنید.'),
      ).not.toBeNull(),
    );
    // Still partial: the button still offers resume, not restart.
    expect(screen.getByRole('button', { name: 'ادامهٔ دانلود' })).not.toBeNull();
  });

  it('shows the network diagnostics advice after checking the connection', async () => {
    mockGetModelStatus.mockResolvedValueOnce(PARTIAL_STATUS);
    vi.stubGlobal(
      'fetch',
      vi.fn(async (url: string) => {
        if (url.startsWith('https://ip-api.com/json')) {
          return {
            json: async () => ({
              status: 'success',
              country: 'Iran',
              countryCode: 'IR',
              query: '1.2.3.4',
            }),
          } as Response;
        }
        return {} as Response;
      }),
    );
    renderSheet();
    await waitFor(() => expect(screen.getByText('دانلود مدل‌های صدا')).not.toBeNull());

    fireEvent.click(screen.getByRole('button', { name: 'بررسی اتصال' }));
    await waitFor(() => expect(screen.getByText(/موقعیت آی‌پی: Iran/)).not.toBeNull());
    expect(screen.getByText('huggingface.co: در دسترس')).not.toBeNull();
    expect(screen.getByText('github.com: در دسترس')).not.toBeNull();
    expect(screen.getByText(/فیلترشکن لازم نیست/)).not.toBeNull();
  });
});
