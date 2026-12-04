import '@testing-library/jest-dom';

// jsdom does not implement window.matchMedia, but Glisse listens to the
// prefers-color-scheme media query when it renders. The mock reports
// "light" (no match) and accepts listeners; it is test-only scaffolding
// for the jsdom environment, not app behaviour.
if (
  typeof window !== 'undefined' &&
  typeof window.matchMedia !== 'function'
) {
  window.matchMedia = (query: string) => ({
    matches: false,
    media: query,
    onchange: null,
    addListener: () => {},
    removeListener: () => {},
    addEventListener: () => {},
    removeEventListener: () => {},
    dispatchEvent: () => false,
  });
}

// jsdom does not implement HTMLDialogElement.showModal/close, but Glisse
// opens its Sheet/Modal/Dialog through them. The shim marks the dialog
// open/closed the way the native methods do (the `open` attribute reflects
// the `open` property); it is test-only scaffolding for the jsdom
// environment, not app behaviour.
if (typeof window !== 'undefined' && typeof HTMLDialogElement !== 'undefined') {
  if (typeof HTMLDialogElement.prototype.showModal !== 'function') {
    HTMLDialogElement.prototype.showModal = function (this: HTMLDialogElement) {
      this.setAttribute('open', '');
    };
  }
  if (typeof HTMLDialogElement.prototype.close !== 'function') {
    HTMLDialogElement.prototype.close = function (this: HTMLDialogElement) {
      this.removeAttribute('open');
    };
  }
}

// Glisse observes the backdrop (and the viewport) with them. No-op mocks:
// observing never fires a callback in tests, which is the correct
// behaviour for a layout-less DOM.
if (typeof window !== 'undefined') {
  if (typeof window.ResizeObserver === 'undefined') {
    class ResizeObserverMock {
      observe(): void {}
      unobserve(): void {}
      disconnect(): void {}
    }
    window.ResizeObserver = ResizeObserverMock as unknown as typeof ResizeObserver;
    (globalThis as unknown as { ResizeObserver: unknown }).ResizeObserver =
      ResizeObserverMock;
  }
  if (typeof window.IntersectionObserver === 'undefined') {
    class IntersectionObserverMock {
      observe(): void {}
      unobserve(): void {}
      disconnect(): void {}
      takeRecords(): IntersectionObserverEntry[] {
        return [];
      }
    }
    window.IntersectionObserver =
      IntersectionObserverMock as unknown as typeof IntersectionObserver;
    (globalThis as unknown as { IntersectionObserver: unknown }).IntersectionObserver =
      IntersectionObserverMock;
  }
}
