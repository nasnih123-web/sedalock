import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { Capacitor } from '@capacitor/core';
import 'glisse/styles.css';
import './index.css';
import { App } from './App';

// Native (Android WebView): mark the root before the first paint so the
// app's CSS can use cheaper rendering there (smaller glass blur — see
// theme/glisse-tokens.css). The aurora freeze is handled by
// AuroraBackdrop itself; this attribute is for the blur overrides.
if (Capacitor.isNativePlatform()) {
  document.documentElement.dataset.native = 'true';
}

const rootElement = document.getElementById('root');

if (rootElement === null) {
  throw new Error('ریشهٔ برنامه یافت نشد');
}

createRoot(rootElement).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
