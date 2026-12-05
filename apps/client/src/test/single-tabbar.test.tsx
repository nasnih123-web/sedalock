/**
 * Single-TabBar + voice-tab tests (visual fix pass, defects 1 + voice tab).
 *
 * Exactly one TabBar instance may exist in the App DOM (it used to render
 * once in App.tsx and once per screen), and tapping the "اثر صدا" tab must
 * open the enrollment Sheet (it used to only highlight the tab).
 */
import { beforeEach, describe, expect, it } from 'vitest';
import { fireEvent, render } from '@testing-library/react';
import { App } from '../App';
import { useAppStore } from '../store/useAppStore';
import { useAuthStore } from '../store/useAuthStore';

beforeEach(() => {
  // داشبورد فقط با نشست نشان داده می‌شود: بدون توکن، App صفحهٔ ورود
  // را نشان می‌دهد (خروج، نشست را پاک می‌کند ولی راه‌اندازی را نه).
  useAuthStore.getState().setAuth({
    accessToken: 'access-1',
    refreshToken: 'refresh-1',
    phoneOrEmail: 'user@example.test',
  });
  useAppStore.setState({
    tab: 'guard',
    onboardingDone: true,
    enrollmentSheetOpen: false,
  });
});

describe('single TabBar', () => {
  it('renders exactly one TabBar with four tabs', () => {
    render(<App />);
    // Glisse appends an invisible "understudy" clone of the bar inside
    // the real one (opacity 0.01, inert, aria-hidden) to pre-render the
    // lift effect ahead of the first press — it is not a second TabBar,
    // so it is filtered out here; the real bar carries no aria-hidden.
    const bars = [...document.querySelectorAll('.lg-tab-bar')].filter(
      (bar) => bar.getAttribute('aria-hidden') !== 'true',
    );
    expect(bars).toHaveLength(1);
    expect(bars[0].querySelectorAll('.lg-tab')).toHaveLength(4);
  });
});

describe('voice tab opens the enrollment Sheet', () => {
  it('sets enrollmentSheetOpen when the voice tab is tapped', () => {
    render(<App />);
    const bar = document.querySelector('.lg-tab-bar');
    expect(bar).not.toBeNull();
    const voiceTab = [...bar!.querySelectorAll('.lg-tab')].find((tab) =>
      tab.textContent?.includes('اثر صدا'),
    );
    expect(voiceTab).toBeDefined();
    fireEvent.click(voiceTab!);
    expect(useAppStore.getState().enrollmentSheetOpen).toBe(true);
  });
});
