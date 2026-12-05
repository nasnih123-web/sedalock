/**
 * Backdrop tests (acceptance §7.2-b).
 *
 * The live aurora backdrop must carry `data-glisse-backdrop=""` so the
 * glass bends it in every browser, and it must be present in the App DOM.
 *
 * R2 §2: AuroraBackdrop takes no props any more — it subscribes to the
 * guard store itself (isSpeech), so a VAD flip re-renders only the
 * backdrop, not the whole app tree. These tests drive the store instead
 * of passing a prop.
 */
import { beforeEach, describe, expect, it } from 'vitest';
import { render } from '@testing-library/react';
import { AuroraBackdrop } from '../components/backdrop/AuroraBackdrop';
import { App } from '../App';
import { useGuardStore } from '../store/useGuardStore';

beforeEach(() => {
  useGuardStore.getState().setSpeech(false);
});

describe('AuroraBackdrop', () => {
  it('marks the backdrop with data-glisse-backdrop', () => {
    const { container } = render(<AuroraBackdrop />);
    expect(container.querySelector('[data-glisse-backdrop]')).not.toBeNull();
  });

  it('keeps the backdrop attribute while speech is detected', () => {
    useGuardStore.getState().setSpeech(true);
    const { container } = render(<AuroraBackdrop />);
    expect(container.querySelector('[data-glisse-backdrop]')).not.toBeNull();
    expect(container.querySelector('.aurora-backdrop--speech')).not.toBeNull();
  });

  it('is present in the App DOM', () => {
    render(<App />);
    expect(document.querySelector('[data-glisse-backdrop]')).not.toBeNull();
  });
});
