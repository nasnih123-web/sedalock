import { Capacitor } from '@capacitor/core';
import './AuroraBackdrop.css';

export function AuroraBackdrop({ isSpeech }: { isSpeech: boolean }) {
  // Native (Android WebView): freeze the drift animation. The 24 s
  // infinite transform keeps the compositor re-rendering the backdrop
  // every frame, and every Glass surface above it (backdrop-filter blur)
  // must then re-sample that moving backdrop every frame too — on a
  // mid-range phone GPU that constant re-compositing is what makes the
  // whole app feel slow, even on the login screen where nothing else
  // runs. A static gradient looks the same and is rasterised once.
  // On the web the animation stays.
  const isNative = Capacitor.isNativePlatform();
  const className = [
    'aurora-backdrop',
    isSpeech ? 'aurora-backdrop--speech' : '',
    isNative ? 'aurora-backdrop--static' : '',
  ]
    .filter(Boolean)
    .join(' ');
  return <div className={className} data-glisse-backdrop="" aria-hidden="true" />;
}
