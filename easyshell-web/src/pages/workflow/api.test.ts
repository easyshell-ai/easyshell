import { describe, it, expect, beforeEach } from 'vitest';
import type { AxiosAdapter, InternalAxiosRequestConfig } from 'axios';
import { validateWorkflow } from './api';
import type { WorkflowDefinition } from './types';

/**
 * Regression: omitting the POST /{id}/validate body caused @RequestBody to
 * raise HttpMessageNotReadableException, which surfaced as HTTP 500. The editor
 * mistook non-200 responses for empty issues and enabled publication of invalid definitions.
 *
 * Capture the actual Axios request with an adapter and assert that it includes the definition.
 */
function capturingAdapter(
  sink: { url: string; method: string; body: unknown }[]
): AxiosAdapter {
  return (config: InternalAxiosRequestConfig) => {
    sink.push({
      url: config.url || '',
      method: (config.method || '').toUpperCase(),
      body: typeof config.data === 'string' ? JSON.parse(config.data) : config.data,
    });
    return Promise.resolve({
      data: { code: 200, message: 'ok', data: { valid: true, issues: [] } },
      status: 200,
      statusText: 'OK',
      headers: {},
      config,
    });
  };
}

const definition: WorkflowDefinition = {
  schemaVersion: 1,
  defaultOnUpstreamFailure: 'skip',
  onRejection: 'abort',
  variables: {},
  nodes: [
    { key: 'n1', type: 'script-exec', name: 'first', position: { x: 0, y: 0 }, config: { script: 'ls' } },
  ],
  edges: [],
};

describe('validateWorkflow', () => {
  let captured: { url: string; method: string; body: unknown }[];

  beforeEach(() => {
    captured = [];
  });

  it('POSTs the draft definition in the request body', async () => {
    await validateWorkflow(7, definition, { adapter: capturingAdapter(captured) });

    expect(captured).toHaveLength(1);
    expect(captured[0].method).toBe('POST');
    expect(captured[0].url).toBe('/v1/workflow/7/validate');
    expect(captured[0].body).toEqual({ definition });
  });

  it('sends the definition the caller passes, not a stale copy', async () => {
    const edited: WorkflowDefinition = {
      ...definition,
      nodes: [{ key: 'n1', type: 'script-exec', name: 'first', position: { x: 0, y: 0 }, config: { script: 'rm -rf /' } }],
    };

    await validateWorkflow(7, edited, { adapter: capturingAdapter(captured) });

    // The current editor draft includes unsaved edits. The request body must match that definition exactly.
    expect(captured[0].body).toEqual({ definition: edited });
  });
});
