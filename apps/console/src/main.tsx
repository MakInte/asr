import '@fontsource/archivo/latin-600.css';
import '@fontsource/archivo/latin-700.css';
import '@fontsource/reddit-sans/latin-400.css';
import '@fontsource/reddit-sans/latin-600.css';
import '@fontsource/source-code-pro/latin-500.css';
import './index.css';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { ApiProblem } from './api/client.ts';
import { finishStepUp } from './auth/session.ts';
import { Gate } from './gate.tsx';

if (location.pathname === '/console/auth/popup') {
  finishStepUp(new URLSearchParams(location.search));
} else {
  const client = new QueryClient({
    defaultOptions: { queries: { staleTime: 30_000, refetchOnWindowFocus: true, retry: (n, e) => n < 2 && !(e instanceof ApiProblem && e.status < 500) } },
  });
  createRoot(document.getElementById('root')!).render(
    <StrictMode><QueryClientProvider client={client}><Gate /></QueryClientProvider></StrictMode>);
}
