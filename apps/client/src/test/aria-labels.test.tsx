/**
 * Persian aria-label tests (acceptance §7.2-c).
 *
 * Every textless control WE render must carry a Persian aria-label.
 * Glisse's own internal chrome (the Input clear button, Modal/Sheet
 * close buttons, the Spinner default) uses fixed English labels
 * ("Clear", "Close", "Resize", "Show options", "Toggle Sidebar",
 * "Loading") that the public API does not let us rename — those are
 * allow-listed here explicitly and documented, not silently ignored.
 * Any other English or empty label fails the suite.
 *
 * Dialog-based screens (VoiceEnrollment Sheet, SafeTestModal, AuditLogSheet)
 * are covered by a static source scan, because jsdom cannot open a native
 * <dialog> the way a browser does; the rendered screens are checked live.
 */
import { describe, expect, it } from 'vitest';
import { render } from '@testing-library/react';
import * as fs from 'node:fs';
import * as path from 'node:path';
import { OnboardingWizard } from '../screens/OnboardingWizard';
import { GuardDashboard } from '../screens/GuardDashboard';
import { SecuritySettings } from '../screens/SecuritySettings';
import { RemoteLockPortal } from '../screens/RemoteLockPortal';
import { useAuthStore } from '../store/useAuthStore';

const PERSIAN = /[\u0600-\u06FF]/;

// Fixed English labels Glisse renders for its own internal chrome.
// See the note at the top of this file.
const GLISSE_INTERNAL_LABELS = new Set([
  'Clear',
  'Close',
  'Resize',
  'Show options',
  'Toggle Sidebar',
  'Loading',
]);

function isOurLabel(label: string): boolean {
  return !GLISSE_INTERNAL_LABELS.has(label);
}

function assertPersianLabels(container: HTMLElement): void {
  const failures: string[] = [];

  // Inputs/selects/textareas never have visible text of their own.
  container
    .querySelectorAll('input, select, textarea')
    .forEach((el) => {
      const label = el.getAttribute('aria-label') ?? '';
      const labelledBy = el.getAttribute('aria-labelledby');
      if (!labelledBy && (!label || !PERSIAN.test(label))) {
        failures.push(
          `${el.tagName.toLowerCase()} aria-label=${JSON.stringify(label)}`,
        );
      }
    });

  // Buttons and sliders/switches/progress bars: required when textless.
  container
    .querySelectorAll(
      'button, [role="slider"], [role="switch"], [role="progressbar"]',
    )
    .forEach((el) => {
      const text = (el.textContent ?? '').trim();
      const label = el.getAttribute('aria-label') ?? '';
      const labelledBy = el.getAttribute('aria-labelledby');
      if (text === '' && !labelledBy) {
        if (!label || !PERSIAN.test(label)) {
          if (!isOurLabel(label)) {
            return; // Glisse internal chrome (e.g. Modal close button).
          }
          failures.push(
            `${el.tagName.toLowerCase()} aria-label=${JSON.stringify(label)}`,
          );
        }
      }
    });

  // Any other aria-label we place must be Persian too.
  container.querySelectorAll('[aria-label]').forEach((el) => {
    const label = el.getAttribute('aria-label') ?? '';
    if (isOurLabel(label) && (!label || !PERSIAN.test(label))) {
      failures.push(
        `${el.tagName.toLowerCase()} aria-label=${JSON.stringify(label)}`,
      );
    }
  });

  expect(failures).toEqual([]);
}

describe('Persian aria-labels (rendered screens)', () => {
  it('OnboardingWizard labels every textless control in Persian', () => {
    const { container } = render(<OnboardingWizard />);
    assertPersianLabels(container);
  });

  it('GuardDashboard labels every textless control in Persian', () => {
    const { container } = render(<GuardDashboard />);
    assertPersianLabels(container);
  });

  it('SecuritySettings labels every textless control in Persian', () => {
    const { container } = render(<SecuritySettings />);
    assertPersianLabels(container);
  });

  it('RemoteLockPortal labels every textless control in Persian', () => {
    useAuthStore.getState().setAuth({
      deviceId: '00000000-0000-0000-0000-000000000001',
      deviceName: 'دستگاه آزمایشی',
      accessToken: 'test-token',
    });
    const { container } = render(<RemoteLockPortal />);
    assertPersianLabels(container);
  });
});

describe('Persian aria-labels (dialog-based screens, static)', () => {
  it('every aria-label literal in the dialog screens is Persian', () => {
    const files = [
      'src/screens/VoiceEnrollment.tsx',
      'src/screens/SafeTestModal.tsx',
      'src/screens/AuditLogSheet.tsx',
    ];
    for (const rel of files) {
      const src = fs.readFileSync(path.resolve(process.cwd(), rel), 'utf8');
      const labels = [
        ...src.matchAll(/aria-label=(?:"([^"]*)"|'([^']*)')/g),
      ].map((m) => m[1] ?? m[2]);
      expect(labels.length, `${rel} should label its textless controls`).toBeGreaterThan(0);
      for (const label of labels) {
        expect(
          label,
          `${rel}: aria-label ${JSON.stringify(label)} must be Persian`,
        ).toMatch(PERSIAN);
      }
    }
  });
});
