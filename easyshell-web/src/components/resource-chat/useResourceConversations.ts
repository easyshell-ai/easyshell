import { useCallback, useEffect, useRef, useState } from 'react';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import { createResourceChatSession, getResourceAgent, getResourceChatSessionDetail, getResourceChatSessions, resolveResourceAgent } from '../../api/resourceAgent';
import type { ResourceAgentVO, ResourceChatSessionDetailVO, ResourceChatSessionVO, ResourceType } from '../../types/resourceAgent';

export interface ResourceLocator { type: ResourceType; id: string }
export const RESOURCE_CHAT_TITLE_MAX_LENGTH = 128;
interface PickerState {
  resource: ResourceAgentVO | null;
  sessions: ResourceChatSessionVO[];
  busy: boolean;
  error: boolean;
  expired: boolean;
}
const initial: PickerState = { resource: null, sessions: [], busy: true, error: false, expired: false };

/** Mounted only while the user has explicitly opened the picker. No model/chat calls. */
export function useResourceConversations(locator: ResourceLocator, onSelect: (id: string, resource: ResourceAgentVO) => void) {
  const [state, setState] = useState<PickerState>(initial);
  const [titleTooLong, setTitleTooLong] = useState(false);
  const lifetime = useRef<AbortController | null>(null);
  const sequence = useRef(0);
  const actionPending = useRef(false);
  const epoch = useRef(getSessionEpoch());
  const selection = useRef(onSelect);
  useEffect(() => { selection.current = onSelect; }, [onSelect]);

  const begin = useCallback(() => {
    const operation = ++sequence.current;
    const controller = lifetime.current;
    return () => !!controller && !controller.signal.aborted
      && operation === sequence.current && epoch.current === getSessionEpoch();
  }, []);

  useEffect(() => {
    const controller = new AbortController();
    lifetime.current = controller;
    actionPending.current = false;
    epoch.current = getSessionEpoch();
    const current = begin();
    const unsubscribe = subscribeSessionEpoch(() => {
      controller.abort();
      ++sequence.current;
      setState({ ...initial, busy: false, expired: true });
    });
    void (async () => {
      try {
        const resolved = await resolveResourceAgent({ resourceType: locator.type, resourceId: locator.id });
        if (!current()) return;
        if (resolved.code !== 200 || !resolved.data || resolved.data.resourceType !== locator.type || resolved.data.resourceId !== locator.id) throw new Error();
        const resource = resolved.data;
        setState({ ...initial, resource });
        const history = resource.qualification.historyReadable ? await getResourceChatSessions(resource.id) : null;
        if (!current()) return;
        if (history && (history.code !== 200 || !Array.isArray(history.data))) throw new Error();
        setState({ resource, sessions: history?.data.filter(session => session.resourceAgentId === resource.id) ?? [], busy: false, error: false, expired: false });
      } catch {
        if (current()) setState(previous => ({ ...previous, busy: false, error: true }));
      }
    })();
    return () => { controller.abort(); unsubscribe(); };
  }, [locator.type, locator.id, begin]);

  const complete = (detail: ResourceChatSessionDetailVO, expected: ResourceAgentVO) => {
    if (!detail.resourceAgent || detail.resourceAgent.id !== expected.id
      || detail.resourceAgent.resourceType !== locator.type || detail.resourceAgent.resourceId !== locator.id
      || detail.session.resourceAgentId !== expected.id || !detail.session.id
      || !detail.resourceAgent.qualification.historyReadable) throw new Error();
    return detail.resourceAgent;
  };

  const select = async (id: string) => {
    if (actionPending.current || state.busy || state.expired || !state.resource?.qualification.historyReadable || !state.sessions.some(session => session.id === id)) return;
    actionPending.current = true;
    const resource = state.resource;
    const current = begin();
    setState(previous => ({ ...previous, busy: true, error: false }));
    try {
      const response = await getResourceChatSessionDetail(id);
      if (!current()) return;
      if (response.code !== 200 || !response.data || response.data.session.id !== id) throw new Error();
      const selectedResource = complete(response.data, resource);
      setState(previous => ({ ...previous, resource: selectedResource, busy: false }));
      selection.current(id, selectedResource);
    } catch { if (current()) setState(previous => ({ ...previous, busy: false, error: true })); }
    finally { if (current()) actionPending.current = false; }
  };

  const create = async (title: string) => {
    if (title.trim().length > RESOURCE_CHAT_TITLE_MAX_LENGTH) {
      setTitleTooLong(true);
      return;
    }
    setTitleTooLong(false);
    if (actionPending.current || state.busy || state.expired || !state.resource?.qualification.conversationAvailable || !title.trim()) return;
    actionPending.current = true;
    const resource = state.resource;
    const current = begin();
    setState(previous => ({ ...previous, busy: true, error: false }));
    try {
      const response = await createResourceChatSession(resource.id, { title: title.trim() });
      if (!current()) return;
      if (response.code !== 200 || !response.data) throw new Error();
      const selectedResource = complete(response.data, resource);
      setState(previous => ({ ...previous, resource: selectedResource, sessions: [response.data.session, ...previous.sessions], busy: false }));
      selection.current(response.data.session.id, selectedResource);
    } catch { if (current()) setState(previous => ({ ...previous, busy: false, error: true })); }
    finally { if (current()) actionPending.current = false; }
  };

  const refresh = async () => {
    if (actionPending.current || state.busy || state.expired || !state.resource) return;
    actionPending.current = true;
    const current = begin();
    const resourceId = state.resource.id;
    setState(previous => ({ ...previous, busy: true, error: false }));
    try {
      const response = await getResourceAgent(resourceId);
      if (!current()) return;
      if (response.code !== 200 || !response.data || response.data.id !== resourceId
        || response.data.resourceType !== locator.type || response.data.resourceId !== locator.id) throw new Error();
      const resource = response.data;
      setState(previous => ({ ...previous, resource, sessions: resource.qualification.historyReadable ? previous.sessions : [] }));
      const history = resource.qualification.historyReadable ? await getResourceChatSessions(resource.id) : null;
      if (!current()) return;
      if (history && (history.code !== 200 || !Array.isArray(history.data))) throw new Error();
      setState({ resource, sessions: history?.data.filter(session => session.resourceAgentId === resource.id) ?? [], busy: false, error: false, expired: false });
    } catch { if (current()) setState(previous => ({ ...previous, busy: false, error: true })); }
    finally { if (current()) actionPending.current = false; }
  };
  return { ...state, titleTooLong, clearTitleError: () => setTitleTooLong(false), select, create, refresh };
}
