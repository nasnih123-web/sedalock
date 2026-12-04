/**
 * تبدیل بافر صوتی به فایل WAV با نرخ نمونه‌برداری ۱۶ کیلوهرتز، تک‌کاناله،
 * PCM شانزده‌بیتی — همان قالبی که بک‌اند سپر صوتی برای چالش صوتی می‌پذیرد.
 */

export function floatTo16BitPCM(samples: Float32Array): Int16Array {
  const output = new Int16Array(samples.length);
  for (let i = 0; i < samples.length; i++) {
    const clamped = Math.max(-1, Math.min(1, samples[i]));
    output[i] = clamped < 0 ? clamped * 0x8000 : clamped * 0x7fff;
  }
  return output;
}

function writeString(view: DataView, offset: number, text: string): void {
  for (let i = 0; i < text.length; i++) {
    view.setUint8(offset + i, text.charCodeAt(i));
  }
}

export async function audioBufferToWav16k(buffer: AudioBuffer): Promise<Blob> {
  const sampleCount = Math.max(1, Math.ceil(buffer.duration * 16000));
  const offline = new OfflineAudioContext(1, sampleCount, 16000);
  const source = offline.createBufferSource();
  source.buffer = buffer;
  source.connect(offline.destination);
  source.start(0);
  const rendered = await offline.startRendering();
  const samples = rendered.getChannelData(0);
  const pcm = floatTo16BitPCM(samples);

  const dataSize = pcm.length * 2;
  const wavBuffer = new ArrayBuffer(44 + dataSize);
  const view = new DataView(wavBuffer);
  writeString(view, 0, 'RIFF');
  view.setUint32(4, 36 + dataSize, true);
  writeString(view, 8, 'WAVE');
  writeString(view, 12, 'fmt ');
  view.setUint32(16, 16, true);
  view.setUint16(20, 1, true);
  view.setUint16(22, 1, true);
  view.setUint32(24, 16000, true);
  view.setUint32(28, 16000 * 2, true);
  view.setUint16(32, 2, true);
  view.setUint16(34, 16, true);
  writeString(view, 36, 'data');
  view.setUint32(40, dataSize, true);
  const pcmBytes = new Uint8Array(wavBuffer, 44, dataSize);
  pcmBytes.set(new Uint8Array(pcm.buffer, pcm.byteOffset, pcm.byteLength));

  return new Blob([wavBuffer], { type: 'audio/wav' });
}
