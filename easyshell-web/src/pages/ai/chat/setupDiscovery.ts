import { createContext } from 'react';

export const SetupDiscovery = createContext<((sessionId: string, epoch: number) => void) | null>(null);
