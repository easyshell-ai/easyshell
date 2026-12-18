import type { Dispatch, SetStateAction } from 'react';
import { getChatSessions } from '../api/ai';
import { readFailure } from '../api/readFailure';
import { getSessionEpoch } from '../api/request';
import { readStatus } from '../pages/ai/chat/chatLifecycle';
import type { AiChatSession } from '../types';

// After the immediate read, cover a delayed projection at 20s plus one late retry.
const retryDelays = [1000, 3000, 6000, 10000, 10000];

/** One ordering boundary for normal refreshes, mutations and receipt-driven reads. */
export function createChatSessionList(
  deleted: ReadonlySet<string>,
  publish: Dispatch<SetStateAction<AiChatSession[]>>,
  loaded: () => void,
) {
  let generation = 0;
  let listed: Set<string> | undefined;
  const seen = new Set<string>();
  const pending = new Map<string, { attempts: number; due: number }>();
  let timer: number | undefined;
  let discovering = false;

  function invalidate() {
    generation++;
    discovering = false;
    schedule(getSessionEpoch());
  }

  function reset() {
    listed = undefined;
    seen.clear();
    pending.clear();
    invalidate();
  }

  function schedule(epoch: number) {
    window.clearTimeout(timer);
    timer = undefined;
    let next = Infinity;
    for (const [id, { attempts, due }] of pending) {
      if (deleted.has(id) || listed?.has(id) || attempts > retryDelays.length) pending.delete(id);
      else next = Math.min(next, due);
    }
    if (pending.size) timer = window.setTimeout(() => {
      timer = undefined;
      if (epoch !== getSessionEpoch()) return;
      if (Date.now() < next) schedule(epoch);
      else void read(true);
    }, Math.max(0, next - Date.now()));
  }

  async function read(discovery: boolean) {
    const epoch = getSessionEpoch();
    const request = ++generation;
    const current = () => epoch === getSessionEpoch() && request === generation;
    discovering = discovery;
    window.clearTimeout(timer);
    timer = undefined;
    if (discovery) {
      // One list can satisfy several receipts, but only spend budgets that are due.
      const now = Date.now();
      for (const entry of pending.values()) {
        if (entry.due <= now) {
          entry.due = now + (retryDelays[entry.attempts] ?? 0);
          entry.attempts++;
        }
      }
    }
    try {
      const response = await getChatSessions();
      if (!current()) return;
      if (response.code !== 200 || !Array.isArray(response.data)) throw response;
      const ids = new Set<string>();
      const rows = response.data.filter(row => {
        if (!row?.id || deleted.has(row.id) || ids.has(row.id)) return false;
        ids.add(row.id);
        return true;
      });
      if (!discovery || !listed) {
        listed = ids;
        publish(rows);
      } else {
        // A setup probe cannot remove, reorder or regroup unrelated conversations.
        const found = rows.filter(row => pending.has(row.id));
        for (const row of found) listed.add(row.id);
        if (found.length) publish(previous => {
          const existing = new Set(previous.map(row => row.id));
          return [...found.filter(row => !existing.has(row.id)), ...previous];
        });
      }
    } catch (error) {
      if (!current()) return;
      const reason = readFailure(error);
      // List visibility can lag with a 404; a 410 is final.
      if (reason !== 'temporary' && !(reason === 'missing' && readStatus(error) === 404)) pending.clear();
    } finally {
      if (current()) {
        discovering = false;
        loaded();
        schedule(epoch);
      }
    }
  }

  function discoverSetup(id: string, epoch: number) {
    if (epoch !== getSessionEpoch() || typeof id !== 'string' || !/^[\w-]{1,64}$/.test(id)
      || deleted.has(id) || listed?.has(id) || seen.has(id)) return;
    seen.add(id);
    pending.set(id, { attempts: 0, due: Date.now() });
    if (!discovering) void read(true);
  }

  return { discoverSetup, loadSessions: () => read(false), invalidate, reset };
}
