import { useState } from 'react';

/** A new navigation target overrides the local selection without remounting an edited form. */
export function useHighlightedSetting<T>(highlight: string | undefined, target: T, initial: T) {
  const [view, setView] = useState({ highlight, value: highlight ? target : initial });
  if (highlight !== view.highlight) setView({ highlight, value: highlight ? target : view.value });
  return [view.value, (value: T) => setView({ highlight, value })] as const;
}
