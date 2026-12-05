import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import 'glisse/styles.css';
import './index.css';
import { App } from './App';

const rootElement = document.getElementById('root');

if (rootElement === null) {
  throw new Error('ریشهٔ برنامه یافت نشد');
}

createRoot(rootElement).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
