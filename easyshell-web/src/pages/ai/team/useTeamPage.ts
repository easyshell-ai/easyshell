import { useEffect, useRef, useState, useSyncExternalStore } from 'react';
import * as api from '../../../api/aiTeam';
import { getSessionEpoch, sanitizeErrorMessage, subscribeSessionEpoch } from '../../../api/request';
import { newIdempotencyKey } from '../../../utils/idempotencyKey';
import type { ApiResponse } from '../../../types';
import type { SendTeamMessageRequest, TeamMessage, TeamParticipant, TeamReception, TeamSession, TeamTopic, TeamWork } from '../../../types/aiTeam';

interface Operation { key: string; type: 'SEND_MESSAGE' | 'CREATE_SESSION'; reception?: TeamReception }
// Only the current authentication epoch survives a component remount. Never persisted.
const operations = new Map<string, Operation>();
let operationEpoch = -1;
function operationSlot(epoch: number, id: string | null, binding: string | null) {
  if (operationEpoch !== epoch) { operations.clear(); operationEpoch = epoch; }
  return JSON.stringify([epoch, id ? 'session' : 'new', id ?? binding]);
}
function unwrap<T>(response: ApiResponse<T>): T {
  if (response.code !== 200 && response.code !== 0) throw new Error(sanitizeErrorMessage(response.message) || String(response.code));
  return response.data;
}
function errorText(error: unknown): string {
  const value = error as { response?: { status?: number; data?: { message?: string } }; message?: string };
  return [value.response?.status, sanitizeErrorMessage(value.response?.data?.message || value.message)].filter(Boolean).join(' · ');
}
interface Snapshot {
  session: TeamSession | null; participants: TeamParticipant[]; topics: TeamTopic[];
  messages: TeamMessage[]; works: TeamWork[]; reception: TeamReception | null;
  error: string; busy: boolean; loading: boolean; paused: boolean;
}
const empty: Snapshot = { session: null, participants: [], topics: [], messages: [], works: [], reception: null, error: '', busy: false, loading: false, paused: false };
interface Controls {
  refresh: () => Promise<void>;
  send: (data: SendTeamMessageRequest) => Promise<boolean>;
  create: (title: string) => Promise<void>;
  inspect: (id: string, cancel?: boolean) => Promise<void>;
}

export function useTeamPage(sessionId: string | null, topicId: string | null, onCreated: (id: string) => void, resourceAgentId: string | null = null) {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
  const [stored, setStored] = useState<{ identity: string; value: Snapshot }>({ identity: '', value: empty });
  const binding = sessionId ? null : resourceAgentId;
  const identity = JSON.stringify([epoch, sessionId, topicId, binding]);
  const state = stored.identity === identity ? stored.value : empty;
  const controls = useRef<Controls | null>(null);
  const created = useRef(onCreated);
  useEffect(() => { created.current = onCreated; }, [onCreated]);

  useEffect(() => {
    let live = true;
    let reading = false;
    let writing = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let remaining = 150;
    let latest = empty;
    const inspected = new Set<string>();
    const slot = operationSlot(epoch, sessionId, binding);
    const valid = () => live && epoch === getSessionEpoch();
    const update = (patch: Partial<Snapshot>) => {
      if (!valid()) return;
      latest = { ...latest, ...patch };
      setStored({ identity, value: latest });
    };
    const retained = operations.get(slot);
    update({ busy: !!retained && retained.reception?.status !== 'APPLIED' && retained.reception?.status !== 'REJECTED', reception: retained?.reception ?? null });
    const mergeWorks = (incoming: TeamWork[], windowTopic?: string) => {
      const refs = new Set(operations.get(slot)?.reception?.result?.workItemIds ?? []);
      const merged = new Map(latest.works.filter(work => windowTopic === undefined || (
        work.topicId === windowTopic && (work.state !== 'FINISHED' || work.outcome === 'UNKNOWN' || inspected.has(work.id) || refs.has(work.id))
      )).map(work => [work.id, work]));
      for (const work of incoming) {
        if (work.sessionId !== sessionId || (windowTopic !== undefined && work.topicId !== windowTopic)) continue;
        const previous = latest.works.find(item => item.id === work.id);
        // Revisions are decimal strings and may exceed Number.MAX_SAFE_INTEGER.
        const chosen = previous && BigInt(previous.revision) >= BigInt(work.revision) ? previous : work;
        merged.set(work.id, (work.usageOverReservation === true || previous?.usageOverReservation === true) && chosen.usageOverReservation !== true
          ? { ...chosen, usageOverReservation: true } : chosen);
      }
      return [...merged.values()];
    };
    const apply = async (operation: Operation, reception: TeamReception) => {
      if (!valid() || operations.get(slot) !== operation) return;
      operation.reception = reception;
      update({ reception, busy: reception.status === 'ACCEPTED' });
      if (reception.status === 'APPLIED' && reception.result) {
        if (operation.type === 'CREATE_SESSION') {
          operations.delete(slot);
          created.current(reception.result.sessionId);
        } else if (sessionId && reception.result.sessionId === sessionId) {
          const refs = await Promise.all(reception.result.workItemIds.map(id => api.getTeamWorkItem(sessionId, id).then(unwrap)));
          const scoped = refs.filter(work => work.sessionId === sessionId && (!topicId || work.topicId === topicId));
          if (valid()) update({ works: mergeWorks(scoped) });
        }
      }
    };
    const reconcile = async () => {
      if (!valid()) return;
      const operation = operations.get(slot);
      if (!operation || operation.reception?.status === 'REJECTED') return;
      const response = operation.type === 'CREATE_SESSION'
        ? await api.lookupTeamSessionCreation(operation.key)
        : sessionId ? await api.lookupTeamReception(sessionId, { operationType: 'SEND_MESSAGE', idempotencyKey: operation.key }) : null;
      if (response) await apply(operation, unwrap(response));
    };
    const refresh = async (automatic = false) => {
      if (!valid() || reading || writing) return;
      if (automatic) {
        if (document.hidden || remaining <= 0) return;
        remaining -= 1;
        if (remaining === 0) update({ paused: true });
      }
      reading = true;
      update({ loading: !latest.session, error: '' });
      try {
        await reconcile();
        if (!valid() || !sessionId) return;
        const [session, participants, topics] = await Promise.all([
          api.getTeamSession(sessionId).then(unwrap), api.getTeamParticipants(sessionId).then(unwrap), api.getTeamTopics(sessionId).then(unwrap),
        ]);
        if (!valid()) return;
        const selected = topicId ? topics.find(topic => topic.id === topicId) : topics[0];
        const [history, works] = await Promise.all([
          session.qualification.historyReadable && selected ? api.getTeamMessages(sessionId, { topicId: selected.id, limit: 100 }).then(unwrap) : null,
          selected ? api.getTeamWorkItems(sessionId, { topicId: selected.id, limit: 100 }).then(unwrap) : { items: [], nextCursor: null, hasMore: false },
        ]);
        // Replace the same latest-history window. Never use its snapshotCursor as a history/event cursor.
        if (valid()) {
          update({ session, participants, topics, messages: [...new Map((history?.items ?? []).filter(m => m.sessionId === sessionId).map(m => [m.id, m])).values()], works: selected ? mergeWorks(works.items, selected.id) : [] });
        }
      } catch (error) { update({ error: errorText(error) }); }
      finally { reading = false; update({ loading: false }); }
    };
    const submit = async (type: Operation['type'], request: () => Promise<ApiResponse<TeamReception>>, operation: Operation) => {
      if (!valid() || writing) return false;
      writing = true;
      operations.set(slot, operation);
      update({ busy: true, error: '', reception: null });
      let applied = false;
      try {
        const reception = unwrap(await request());
        await apply(operation, reception);
        applied = reception.status === 'APPLIED';
      } catch (error) {
        update({ error: errorText(error) });
        // A transport failure is ambiguous. Query the original key; never POST it again.
        if (valid()) try { await reconcile(); } catch { /* keep the original error and unresolved operation */ }
      } finally {
        writing = false;
        const pending = operations.get(slot);
        update({ busy: !!pending && pending.reception?.status !== 'APPLIED' && pending.reception?.status !== 'REJECTED' });
        if (type === 'SEND_MESSAGE') await refresh();
      }
      return applied;
    };
    const unresolved = () => {
      const op = operations.get(slot);
      return op && op.reception?.status !== 'APPLIED' && op.reception?.status !== 'REJECTED';
    };
    controls.current = {
      refresh,
      send: async data => {
        const topic = latest.topics.find(t => t.id === data.topicId && t.sessionId === sessionId && t.state === 'OPEN');
        if (!valid() || !sessionId || writing || reading || unresolved() || !topic || !data.content.trim() || latest.session?.archivedAt
          || !latest.session?.qualification.conversationAvailable || !latest.session.qualification.messageStoreAvailable
          || data.expectedTopicRevision !== topic.revision
          || data.mentions?.some(m => !latest.participants.some(p => p.id === m.participantId && p.sessionId === sessionId && p.state === 'ACTIVE'))
          || (data.replyToMessageId && !latest.messages.some(m => m.id === data.replyToMessageId && m.sessionId === sessionId))) return false;
        const operation: Operation = { key: newIdempotencyKey(), type: 'SEND_MESSAGE' };
        return submit('SEND_MESSAGE', () => api.sendTeamMessage(sessionId, data, operation.key), operation);
      },
      create: async title => {
        if (!valid() || sessionId || writing || unresolved() || !title.trim()) return;
        const operation: Operation = { key: newIdempotencyKey(), type: 'CREATE_SESSION' };
        await submit('CREATE_SESSION', () => api.createTeamSession({ title: title.trim(), mode: 'GROUP', resourceAgentId: binding }, operation.key), operation);
      },
      inspect: async (id, cancel = false) => {
        if (!valid() || !sessionId || writing) return;
        const work = latest.works.find(w => w.id === id && w.sessionId === sessionId);
        if (!work || (cancel && work.root === false)) return;
        inspected.add(id);
        writing = true;
        try {
          const result = unwrap(await (cancel ? api.cancelTeamWorkItem(sessionId, id, { expectedRevision: work.revision }) : api.getTeamWorkItem(sessionId, id)));
          if (valid()) update({ works: mergeWorks([result]), error: '' });
        } catch (error) { update({ error: errorText(error) }); }
        finally { writing = false; }
      },
    };
    const tick = async () => {
      if (!valid()) return;
      await refresh(true);
      if (!valid()) return;
      if (remaining > 0) timer = setTimeout(tick, 2000);
      else update({ paused: true });
    };
    const visible = () => { if (!document.hidden) void refresh(true); };
    document.addEventListener('visibilitychange', visible);
    void tick();
    return () => { live = false; controls.current = null; clearTimeout(timer); document.removeEventListener('visibilitychange', visible); };
  }, [sessionId, topicId, epoch, identity, binding]);

  return { ...state, epoch, refresh: () => controls.current?.refresh(), send: (data: SendTeamMessageRequest) => controls.current?.send(data), create: (title: string) => controls.current?.create(title), inspect: (id: string) => controls.current?.inspect(id), cancel: (id: string) => controls.current?.inspect(id, true) };
}
