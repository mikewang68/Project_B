import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import '../../src/styles/tokens.css';
import '../../src/styles/global.css';
import ProcessDemo from '../../src/process/ProcessDemo';

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <ProcessDemo />
  </StrictMode>,
);
