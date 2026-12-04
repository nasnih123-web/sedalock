/**
 * Backdrop tests (acceptance §7.2-b).
 *
 * The live aurora backdrop must carry `data-glisse-backdrop=""` so the
 * glass bends it in every browser, and it must be present in the App DOM.
 */
import { describe, expect, it } from 'vitest';
import { render } from '@testing-library/react';
import { AuroraBackdrop } from '../components/backdrop/AuroraBackdrop';
import { App } from '../App';

describe('AuroraBackdrop', () => {
  it('marks the backdrop with data-glisse-backdrop', () => {
    const { container } = render(<AuroraBackdrop isSpeech={false} />);
    expect(container.querySelector('[data-glisse-backdrop]')).not.toBeNull();
  });

  it('keeps the backdrop attribute while speech is detected', () => {
    const { container } = render(<AuroraBackdrop isSpeech />);
    expect(container.querySelector('[data-glisse-backdrop]')).not.toBeNull();
  });

  it('is present in the App DOM', () => {
    render(<App />);
    expect(document.querySelector('[data-glisse-backdrop]')).not.toBeNull();
  });
});
