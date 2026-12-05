/**
 * SedaLock — model catalog for the download screen (issue 2).
 *
 * Persian names, roles and sources for the six on-device model files.
 * The sizes MUST match ModelManager.kt (ALL_SPECS) — the native side is
 * the source of truth on a device; this catalog is only used for labels
 * and for the web fallback, which has no native model directory and
 * reports every file as missing.
 */

export type ModelFileKey =
  | 'campplus'
  | 'silero_vad'
  | 'aasist_l'
  | 'whisper_encoder'
  | 'whisper_decoder'
  | 'whisper_tokens';

export interface ModelCatalogEntry {
  key: ModelFileKey;
  /** Persian display name shown on the download screen. */
  nameFa: string;
  /** Short Persian description of what the model does. */
  roleFa: string;
  /** Download host shown as the source (hostname only). */
  sourceHost: string;
  /** Expected size in bytes — must match ModelManager.kt ALL_SPECS. */
  sizeBytes: number;
}

export const MODEL_CATALOG: Record<ModelFileKey, ModelCatalogEntry> = {
  campplus: {
    key: 'campplus',
    nameFa: 'تشخیص گوینده (CAM++)',
    roleFa: 'ساختن اثر صدای مالک',
    sourceHost: 'huggingface.co',
    sizeBytes: 28_281_164,
  },
  silero_vad: {
    key: 'silero_vad',
    nameFa: 'تشخیص گفتار (Silero VAD)',
    roleFa: 'تشخیص اینکه صدا گفتار است یا سکوت',
    sourceHost: 'github.com',
    sizeBytes: 2_313_101,
  },
  aasist_l: {
    key: 'aasist_l',
    nameFa: 'ضدجعل صدا (AASIST-L)',
    roleFa: 'تشخیص صدای ضبط‌شده از صدای زنده',
    sourceHost: 'huggingface.co',
    sizeBytes: 766_114,
  },
  whisper_encoder: {
    key: 'whisper_encoder',
    nameFa: 'بازشناسی گفتار Whisper small — رمزگذار',
    roleFa: 'فهمیدن عبارت قفل به فارسی',
    sourceHost: 'huggingface.co',
    sizeBytes: 112_442_483,
  },
  whisper_decoder: {
    key: 'whisper_decoder',
    nameFa: 'بازشناسی گفتار Whisper small — رمزگشا',
    roleFa: 'فهمیدن عبارت قفل به فارسی',
    sourceHost: 'huggingface.co',
    sizeBytes: 262_226_114,
  },
  whisper_tokens: {
    key: 'whisper_tokens',
    nameFa: 'واژگان Whisper',
    roleFa: 'فهرست واژه‌های بازشناسی گفتار',
    sourceHost: 'huggingface.co',
    sizeBytes: 816_730,
  },
};

/** Total on-device download in bytes — must match ModelManager.TOTAL_DOWNLOAD_BYTES. */
export const TOTAL_MODEL_DOWNLOAD_BYTES = 406_845_706;

export function formatMegabytes(bytes: number): string {
  return `${(bytes / 1_000_000).toLocaleString('fa-IR', {
    maximumFractionDigits: 1,
  })} مگابایت`;
}
