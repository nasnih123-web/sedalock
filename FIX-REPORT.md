# SedaLock Phase 2 — Visual Fix Pass Report

Date: 2026-12-04 (Tehran). Scope: `apps/client` only. No backend changes,
no Phase 3 work, no commit, no push.

## Verification (final run, after all fixes)

- `npm run typecheck` (`tsc --noEmit`): **0 errors**
- `npm run build`: **✓ built in 1.89s**
- `npm test`: **4 files, 12 passed, 0 failed** (was 10/10 before this pass;
  +2 new tests in `src/test/single-tabbar.test.tsx`)

Dev server used for screenshots: Vite on `http://localhost:5173/`
(the Phase 2 report's port 5199 was wrong), phone viewport 393×852 @2x,
chrome-devtools browser. All screenshots below were read back and verified
by measurement (element rects) and by eye.

## Defect 1 — TabBar RTL broken, rendered twice

Root cause (verified live): Glisse positions its selection pill/lens with
physical left offsets (`translateX(active * slot)`), so in an RTL page the
pill lands on the mirrored tab. Separately, `<AppTabBar />` was rendered in
`App.tsx` AND in each of the three screens (8 tabs, 2 tab lists in the DOM).

Fix:
- `src/components/AppTabBar.tsx` — items reversed, `style={{ direction:
  'ltr' }}` on the TabBar. Visual order is unchanged (right-to-left still
  reads guard, remote, voice, settings); the library's LTR math now lands
  the pill on the selected tab. Selection still matches by `item.value`.
- `src/screens/GuardDashboard.tsx`, `RemoteLockPortal.tsx`,
  `SecuritySettings.tsx` — removed the `<AppTabBar />` import and usage;
  the single instance in `App.tsx` remains.

Verified: exactly one real TabBar in the DOM (source: one usage in
`App.tsx`); lens/tint rect equals the selected tab's rect on all three
screens (guard x=269, remote x=197, settings x=53).

Note: a second `.lg-tab-bar` sometimes appears transiently in the DOM.
It is Glisse's own "understudy" (`understudy()` in `glisse/dist/index.js`):
a `cloneNode(true)` copy appended INSIDE the real bar, `opacity: 0.01`,
`inert`, `aria-hidden="true"`, added to pre-render the lift effect ahead
of the first press and removed later. It is invisible, ignores pointer
input, and is hidden from assistive tech — not a second TabBar. The new
test filters it out by `aria-hidden` (see Tests).

## Defect 2 — Dashboard lens is a rounded square, not a circle

Root cause: the app-wide `--lg-corner-shape: squircle` makes the Glisse
glass shader draw its rim as a squircle, so `border-radius: 50%` alone
still renders a rounded square.

Fix: `src/theme/glisse-tokens.css` — `.sedalock-lens-orb` now sets
`--lg-corner-shape: round` and `corner-shape: round` (the documented
per-element corner-shape override; no `clip-path`, no `overflow: hidden`).

Verified: `03-dashboard.png` — the lens is a true circle.

## Defect 3 — Dashboard toolbar title invisible

Root cause (verified live): the fixed opaque `AuroraBackdrop`
(`position: fixed; inset: 0`) paints above all non-positioned page
content. Glisse components are positioned, so they paint above it; bare
text (Toolbar title, RemoteLockPortal h1 + intro) paints below it and is
invisible. `elementFromPoint` returned the backdrop before the fix.

Fix: `src/screens/GuardDashboard.tsx`, `RemoteLockPortal.tsx`,
`SecuritySettings.tsx` — added `relative` to each screen's root div, so
the screen's content is positioned and paints above the backdrop.

Verified: `03-dashboard.png` ("سپر صوتی" / "نگهبان خاموش است" visible),
`04-remote-lock.png` (h1 "قفل از راه دور" + intro visible;
`elementFromPoint` returns the H1 itself).

## Defect 4 — SegmentedControl pill mirrored in RTL (all controls)

Root cause: same left-offset pill math as defect 1. Three controls were
listed in the brief; a FOURTH with the identical defect was found during
verification in `SafeTestModal` ("نوع تست") and fixed the same way.

Fix (all four): items reversed + `style={{ direction: 'ltr' }}` +
`className="sedalock-segmented-fill"`:
- `src/screens/OnboardingWizard.tsx` (login/signup)
- `src/screens/SecuritySettings.tsx` (lock method, theme)
- `src/screens/SafeTestModal.tsx` (test mode — found during verification)

Verified (measured rects, thumb centred on its tab with 2px inset):
onboarding — thumb x=199 on "ورود" (tab 197–354); lock method — thumb
x=199 on "قفل سخت" (tab 197–362); theme — thumb x=253 on "تیره" (tab
251–361); safe test — thumb x=199 on "تست بدون قفل" (tab 197–358).

## Defect 5 — Lock-method labels overlap

Root cause: the segmented bar is stretched full-width by its card, but
Glisse sizes every segment to a fixed `--lg-tab-width` (84px). The long
labels wrapped and spilled out of the 32px control. A plain percentage
override (`--lg-tab-width: calc(100% / var(--lg-tabs))`) fixed the thumb
but NOT the tabs: the labels row is a flex item sized to its content, so
the percentage is cyclic for the tabs (they fell back to content width,
133px, and one label still wrapped). The row also reserves "room"
(negative margin + padding) for the lens bulge, which shrank the tabs
~16px below the JS slot width, so the thumb sat ~24px off its tab.

Fix: `src/theme/glisse-tokens.css` — `.sedalock-segmented-fill`:
`--lg-tab-width: calc(100% / var(--lg-tabs))` (thumb width, resolved
against the bar — correct); `.lg-tab-labels { width: 100%; margin: 0;
padding: 0; }` (row forced to the bar's full width; the cards give the
control 16px of empty padding, so the press bulge has somewhere to go);
`.lg-tab { flex: 1 1 0; width: auto; }` (tabs share the row evenly).
Exact wording of both labels kept.

Verified: lock-method tabs are 165px each (slot 164.5), `scrollHeight ==
clientHeight == 32` for both labels — single line, no wrap, no overlap
(`05-settings.png`). Theme tabs 110px, onboarding 157px, safe-test 161px.

## Defect 6 — Red/pink bar bleeds through both Sheets

Root cause: the Sheet panel glass is translucent (`--lg-glass` 0.34 alpha
in dark) and the scrim is only 0.2 black; the saturated red "قفل فوری
آزمایشی" button behind shows through as a blurred red band.

Fix:
- `src/theme/glisse-tokens.css` — new `--sedalock-sheet-glass` token:
  dark `rgb(13 20 38 / 0.96)`, light `rgb(255 255 255 / 0.97)`.
- `src/screens/VoiceEnrollment.tsx`, `AuditLogSheet.tsx` — Sheet
  `style={{ '--lg-glass': 'var(--sedalock-sheet-glass)' }}` (Sheet spreads
  `style` onto the `<dialog>`; the panel inherits it).
- `AuditLogSheet.tsx` — also `fadeFromIndex={0}` so the scrim dims at
  its lower (0.55) snap point, not only at the tallest one.

Verified: `02-enrollment.png`, `06-audit-log.png`,
`08-voice-tab.png` — panels opaque dark navy, scrim dimming correctly,
no red bar visible. Pixel check: at the button's position the panel
reads R≈19 vs a baseline of R≈13 (was R≈26 at 0.92 opacity) — a
~6/255 deviation, invisible to the eye.

## Voice tab — tapping "اثر صدا" did not open the enrollment Sheet

Fix: `src/App.tsx` — effect: when `tab === 'voice'`,
`setEnrollmentSheetOpen(true)`. Closing the sheet still resets the tab
to guard (existing `onOpenChange` handler).

Verified: `08-voice-tab.png` — tapping the tab opened "ثبت اثر صدای
مالک" (phrase input, progress, record button). Covered by the new test.

## Tests

- New `src/test/single-tabbar.test.tsx` (2 tests): exactly one real
  TabBar with four tabs (understudy clone filtered by `aria-hidden`);
  tapping the voice tab sets `enrollmentSheetOpen` to true.
- `src/test/setup.ts` — added a `HTMLDialogElement.showModal`/`close`
  shim (jsdom does not implement them; Glisse opens Sheets through
  them). Same test-only-scaffolding pattern as the existing
  matchMedia/ResizeObserver mocks.

## Screenshots (all fresh, `~/workspace/sedalock/phase2-screenshots/`)

- `01-onboarding.png` — login/signup pill on "ورود" (defect 4)
- `02-enrollment.png` — enrollment Sheet via menu, opaque, no bleed
  (defect 6)
- `03-dashboard.png` — circular lens, visible title, single TabBar,
  pill on guard (defects 1, 2, 3)
- `04-remote-lock.png` — visible h1 + intro, pill on remote (defects 1, 3)
- `05-settings.png` — lock-method labels on one line, pills on "قفل
  سخت" and "تیره", pill on settings (defects 1, 4, 5)
- `06-audit-log.png` — audit Sheet at 0.55 snap, opaque, no bleed
  (defect 6)
- `07-safe-test.png` — safe-test modal, pill on "تست بدون قفل"
  (defect 4, 4th control)
- `08-voice-tab.png` — voice tab opens the enrollment Sheet (voice-tab
  fix + defect 6)

## Not verified

- Onboarding steps 2–4: step 1 needs a real backend login; the backend
  cannot run in this VM (no docker, no local Postgres for the real API;
  Phase 1 tests used SQLite + FakeRedis). Steps 2–4 remain unverified.
- Real Android device, Gradle build, live backend calls: not verified
  here (same as Phase 2).
- The `--lg-tab-width` override uses an internal (undocumented) Glisse
  variable; pinned to glisse 1.0.2. If Glisse is upgraded, re-check the
  segmented controls' geometry.
- The reversed-DOM-order workaround for the RTL pill (defects 1, 4)
  changes DOM order vs visual order; screen-reader announcement order
  follows the DOM. Documented trade-off, not a defect.
