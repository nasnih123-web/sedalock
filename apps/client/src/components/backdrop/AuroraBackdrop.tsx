import { useGuardStore } from '../../store/useGuardStore';
import './AuroraBackdrop.css';

// R2 §1 — the aurora drift animation is part of the original Glisse look
// and is NOT frozen on native: the d44db534 `aurora-backdrop--static`
// class (and its CSS rule) were reverted. The animation runs on every
// platform; only `prefers-reduced-motion` (in the CSS) still stops it.
//
// R2 §2 — the speech glow subscribes to the guard store HERE, and only
// here. App.tsx used to read isSpeech and pass it down as a prop, which
// re-rendered the whole app tree on every VAD flip. Now only this
// backdrop re-renders on a speech change. isSpeech drives nothing but
// this glow — the lock decision lives in the native engine and never
// depends on React.
export function AuroraBackdrop() {
  const isSpeech = useGuardStore((state) => state.isSpeech);
  return (
    <div
      className={isSpeech ? 'aurora-backdrop aurora-backdrop--speech' : 'aurora-backdrop'}
      data-glisse-backdrop=""
      aria-hidden="true"
    />
  );
}
