import { createContext } from 'react';

/** A read-only chat can display sources but cannot confer edit rights on any reply. */
export const ReadOnlyEvidence = createContext<boolean | 'checking'>(false);
