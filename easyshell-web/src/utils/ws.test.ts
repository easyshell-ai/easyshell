import { describe, it, expect } from 'vitest';
import { buildTaskLogWsUrl, buildTerminalWsUrl, buildWorkflowRunWsUrl } from './ws';

describe('buildTaskLogWsUrl', () => {
  const https = { protocol: 'https:', host: 'easyshell.example.com' };
  const http = { protocol: 'http:', host: 'localhost:5173' };

  it('upgrades to wss on https and keeps ws on http', () => {
    expect(buildTaskLogWsUrl('task-1', 'ticket-1', https)).toBe('wss://easyshell.example.com/ws/task/log/task-1?ticket=ticket-1');
    expect(buildTaskLogWsUrl('task-1', 'ticket-1', http)).toBe('ws://localhost:5173/ws/task/log/task-1?ticket=ticket-1');
  });

  it('appends the one-time ticket as an encoded query parameter (browsers cannot set WS headers)', () => {
    const ticket = 'a b+c/d=e';
    expect(buildTaskLogWsUrl('task-2', ticket, https)).toBe(
      `wss://easyshell.example.com/ws/task/log/task-2?ticket=${encodeURIComponent(ticket)}`
    );
  });

  it('never carries the access token and omits the query when no ticket was issued', () => {
    expect(buildTaskLogWsUrl('task-3', null, https)).toBe('wss://easyshell.example.com/ws/task/log/task-3');
    expect(buildTaskLogWsUrl('task-3', '', https)).toBe('wss://easyshell.example.com/ws/task/log/task-3');
    expect(buildTaskLogWsUrl('task-3', 'ticket-3', https)).not.toContain('token=');
  });
});

describe('buildWorkflowRunWsUrl', () => {
  const https = { protocol: 'https:', host: 'easyshell.example.com' };

  it('targets the workflow run channel and carries the ticket', () => {
    expect(buildWorkflowRunWsUrl('run-1', 'ticket-1', https)).toBe('wss://easyshell.example.com/ws/workflow/run/run-1?ticket=ticket-1');
  });

  it('omits the query string when there is no ticket', () => {
    expect(buildWorkflowRunWsUrl('run-1', null, https)).toBe('wss://easyshell.example.com/ws/workflow/run/run-1');
  });
});

describe('buildTerminalWsUrl', () => {
  const https = { protocol: 'https:', host: 'easyshell.example.com' };

  it('targets the terminal channel with an encoded agent id and ticket', () => {
    expect(buildTerminalWsUrl('agent/1', 'ticket-1', https)).toBe(
      'wss://easyshell.example.com/ws/terminal/agent%2F1?ticket=ticket-1'
    );
  });

  it('omits the query string when there is no ticket', () => {
    expect(buildTerminalWsUrl('agent-1', null, https)).toBe('wss://easyshell.example.com/ws/terminal/agent-1');
  });
});
