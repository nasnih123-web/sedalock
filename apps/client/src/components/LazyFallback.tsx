import { Spinner } from 'glisse';

/**
 * R2 §3 — Suspense fallback for the lazy-loaded screens. A centred
 * Glisse spinner on the aurora background: the app's own loading look,
 * so a chunk loading on first navigation never flashes a blank or
 * foreign screen. Transient only — the chunk is local on the device.
 */
export function LazyFallback() {
  return (
    <div
      className="flex min-h-[50vh] items-center justify-center"
      role="status"
      aria-label="در حال بارگذاری…"
    >
      <Spinner />
    </div>
  );
}
