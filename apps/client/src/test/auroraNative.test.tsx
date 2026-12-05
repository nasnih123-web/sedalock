import { describe, expect, it, vi } from 'vitest';

// Simulate the Android WebView: the drift animation must be frozen there,
// or every Glass blur above the moving backdrop is re-run every frame.
vi.mock('@capacitor/core', () => ({
  Capacitor: { isNativePlatform: () => true },
}));

import { render } from '@testing-library/react';
import { AuroraBackdrop } from '../components/backdrop/AuroraBackdrop';

describe('AuroraBackdrop on native', () => {
  it('freezes the drift animation (static class) on a native platform', () => {
    const { container } = render(<AuroraBackdrop isSpeech={false} />);
    const el = container.querySelector('.aurora-backdrop');
    expect(el).not.toBeNull();
    expect(el?.classList.contains('aurora-backdrop--static')).toBe(true);
    // The glass still needs the backdrop marker to bend it.
    expect(el?.getAttribute('data-glisse-backdrop')).toBe('');
  });

  it('keeps the static class while speech is detected', () => {
    const { container } = render(<AuroraBackdrop isSpeech />);
    const el = container.querySelector('.aurora-backdrop');
    expect(el?.classList.contains('aurora-backdrop--static')).toBe(true);
    expect(el?.classList.contains('aurora-backdrop--speech')).toBe(true);
  });
});
