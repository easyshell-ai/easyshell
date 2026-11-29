import { afterAll } from 'vitest';
import { cleanupSystemTest } from './pages/system/cleanupSystemTest';

// Static AntD APIs own roots outside RTL. Await their disposal before each
// file's jsdom environment disappears, including consumers with local cleanup.
afterAll(cleanupSystemTest);
