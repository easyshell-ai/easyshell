import { useEffect, useState } from 'react';
import type { ApiResponse } from '../../types';
import { readRuleResponse, ruleErrorCode } from './rulePresentation';

type Result<T> = { data: T; error?: never } | { data?: never; error: string | null };

export function useRuleQuery<T>(load: (signal: AbortSignal) => Promise<ApiResponse<T>>, revision?: string) {
  const [attempt, setAttempt] = useState(0);
  const [result, setResult] = useState<{ load: typeof load; attempt: number; revision?: string; result: Result<T> }>();
  useEffect(() => {
    const controller = new AbortController();
    void load(controller.signal)
      .then(response => {
        if (controller.signal.aborted) return;
        setResult({ load, attempt, revision, result: { data: readRuleResponse(response) } });
      })
      .catch(error => {
        if (!controller.signal.aborted) setResult({ load, attempt, revision, result: { error: ruleErrorCode(error) } });
      });
    return () => controller.abort();
  }, [attempt, load, revision]);
  return {
    result: result?.load === load && result.attempt === attempt && result.revision === revision ? result.result : undefined,
    retry: () => setAttempt(n => n + 1),
  };
}
