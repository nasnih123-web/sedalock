/**
 * R2 §1 — the aurora drift animation is part of the original Glisse look
 * and must run on every platform, native included. The d44db534 build
 * froze it on Android (the `aurora-backdrop--static` class + CSS rule);
 * that class, its rule, and the native check were reverted. This test
 * pins the restored behaviour: no static class, ever, and the speech
 * glow still toggles from the guard store.
 *
 * (The component no longer consults the platform at all, so there is no
 * Capacitor mock here — nothing platform-specific left to mock.)
 */
import { beforeEach, describe, expect, it } from 'vitest';
import { render } from '@testing-library/react';
import { AuroraBackdrop } from '../components/backdrop/AuroraBackdrop';
import { useGuardStore } from '../store/useGuardStore';

beforeEach(() => {
  useGuardStore.getState().setSpeech(false);
});

describe('AuroraBackdrop animation (R2 §1 revert)', () => {
  it('never applies the frozen-animation class', () => {
    const { container } = render(<AuroraBackdrop />);
    const el = container.querySelector('.aurora-backdrop');
    expect(el).not.toBeNull();
    expect(el?.classList.contains('aurora-backdrop--static')).toBe(false);
    // The glass still needs the backdrop marker to bend it.
    expect(el?.getAttribute('data-glisse-backdrop')).toBe('');
  });

  it('still lights the speech glow while speech is detected', () => {
    useGuardStore.getState().setSpeech(true);
    const { container } = render(<AuroraBackdrop />);
    const el = container.querySelector('.aurora-backdrop');
    expect(el?.classList.contains('aurora-backdrop--speech')).toBe(true);
    expect(el?.classList.contains('aurora-backdrop--static')).toBe(false);
  });
});
