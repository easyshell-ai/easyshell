import { useEffect, useId, useRef, useState } from 'react';
import { useLocation, useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { TeamConversationView } from '../../../components/team-chat';
import { TeamBudgetNotice } from '../../../components/team-chat/TeamConversationHeader';
import { subscribeSessionEpoch } from '../../../api/request';
import { getResourceAgent } from '../../../api/resourceAgent';
import type { ResourceAgentVO } from '../../../types/resourceAgent';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { useTeamPage } from './useTeamPage';
import { teamPageChinese } from './translations';
import './team-page.css';

/** Standalone global GROUP workspace. Router ownership stays with the integrating lane. */
export default function TeamPage() {
  const topicSelectId = useId();
  const topicLabelId = useId();
  const location = useLocation();
  const navigate = useNavigate();
  const sessionId = new URLSearchParams(location.search).get('session');
  const params = new URLSearchParams(location.search);
  const resourceParams = params.getAll('resourceAgentId');
  const rawResource = resourceParams[0] ?? null;
  const invalidResource = !sessionId && (resourceParams.length > 1 || (rawResource !== null && (rawResource.length === 0 || rawResource.length > 64 || rawResource.trim() !== rawResource)));
  const binding = !sessionId && !invalidResource ? rawResource : null;
  const [resource, setResource] = useState<{ id: string; epoch: number; value: ResourceAgentVO | null; failed: boolean } | null>(null);
  const [topicId, setTopicId] = useState<string | null>(null);
  const [topicSession, setTopicSession] = useState(sessionId);
  if (topicSession !== sessionId) { setTopicSession(sessionId); setTopicId(null); }
  const [title, setTitle] = useState('');
  const [text, setText] = useState('');
  const [addresses, setAddresses] = useState<string[]>([]);
  const [reply, setReply] = useState<string | null>(null);
  const [picker, setPicker] = useState(false);
  const { t } = useTranslation();
  const tr = (key: keyof typeof teamPageChinese) => t(`teamPage.${key}`, { defaultValue: teamPageChinese[key] });
  const go = (id: string | null) => {
    const search = new URLSearchParams(location.search);
    if (id) search.set('session', id); else search.delete('session');
    navigate({ pathname: location.pathname, search: search.toString(), hash: location.hash });
  };
  const team = useTeamPage(sessionId, topicId, id => go(id), binding);
  const context = JSON.stringify([team.epoch, sessionId, topicId, binding, invalidResource]);
  useEffect(() => {
    let live = true;
    setResource(null);
    if (binding) void getResourceAgent(binding).then(response => {
      if (!live) return;
      if ((response.code !== 200 && response.code !== 0) || !response.data || response.data.id !== binding || !response.data.qualification) throw new Error();
      setResource({ id: binding, epoch: team.epoch, value: response.data, failed: false });
    }).catch(() => { if (live) setResource({ id: binding, epoch: team.epoch, value: null, failed: true }); });
    return () => { live = false; };
  }, [binding, team.epoch]);
  const currentResource = resource?.epoch === team.epoch && resource.id === binding ? resource : null;
  const [draftContext, setDraftContext] = useState(context);
  const draftCurrent = context === draftContext;
  const applied = useRef<string | null>(null);
  if (!draftCurrent) {
    setDraftContext(context); setText(''); setAddresses([]); setReply(null); setPicker(false); setTitle('');
  }
  useEffect(() => subscribeSessionEpoch(() => {
    const search = new URLSearchParams(location.search);
    search.delete('session');
    navigate({ pathname: location.pathname, search: search.toString(), hash: location.hash }, { replace: true });
  }), [location, navigate]);
  useEffect(() => {
    if (team.reception?.status === 'APPLIED' && team.reception.operationType === 'SEND_MESSAGE' && applied.current !== team.reception.receptionOperationId) {
      applied.current = team.reception.receptionOperationId;
      setText(''); setAddresses([]); setReply(null);
    }
  }, [team.reception]);
  const topic = team.topics.find(item => item.id === topicId) ?? (topicId ? undefined : team.topics[0]);
  const active = team.participants.filter(p => p.sessionId === sessionId && p.state === 'ACTIVE' && p.role !== 'RESOURCE_REPRESENTATIVE');
  const selected = addresses.filter(id => active.some(p => p.id === id));
  const canCompose = !!topic && topic.state === 'OPEN' && !!team.session?.qualification.conversationAvailable
    && team.session.qualification.messageStoreAvailable && !team.session.archivedAt;
  const address = (id: string) => {
    if (active.some(p => p.id === id)) setAddresses(ids => ids.includes(id) ? ids : [...ids, id]);
  };
  return <main className="team-page">
    <header className="team-page-top">
      <h1>{tr('title')}</h1>
      <div className="team-page-actions">
        {sessionId && <button type="button" onClick={() => go(null)}>{tr('newSession')}</button>}
        <button type="button" disabled={team.loading} onClick={() => void team.refresh()}>{tr('refresh')}</button>
      </div>
    </header>
    {team.error && <p role="alert" className="team-page-error">{tr('requestFailed')}：{team.error.includes('MESSAGE_STORE_UNAVAILABLE') ? t('teamPage.boundDisabled', { defaultValue: '资源绑定群组尚未启用。' }) : team.error.includes('TEAM_DISABLED') ? t('teamPage.teamDisabled', { defaultValue: '团队会话尚未启用。' }) : maskChatSecrets(team.error)}</p>}
    {team.loading && <p role="status">{tr('loading')}</p>}
    {team.paused && <p role="status">{tr('pollPaused')}</p>}
    {team.reception && <p role="status">{tr('reception')}：{team.reception.status}{team.reception.error && ` · ${maskChatSecrets(team.reception.error.reason)}`}</p>}
    {team.busy && <p role="status">{tr('unresolved')}</p>}
    {!sessionId && <form className="team-page-create" onSubmit={event => { event.preventDefault(); if (!invalidResource && (!binding || currentResource?.value)) void team.create(title); }}>
      <label>{tr('sessionTitle')}<input value={draftCurrent ? title : ''} maxLength={255} required onChange={event => setTitle(event.target.value)} /></label>
      <p>{tr('groupMode')}</p>
      <TeamBudgetNotice budgetMode={currentResource?.value && 'budgetMode' in currentResource.value.qualification ? currentResource.value.qualification.budgetMode : undefined} />
      {invalidResource && <p role="alert">{t('teamPage.invalidResource', { defaultValue: '资源标识无效。' })}</p>}
      {binding && !currentResource && <p role="status">{t('teamPage.resourceLoading', { defaultValue: '正在读取资源信息。' })}</p>}
      {binding && currentResource?.failed && <p role="alert">{t('teamPage.resourceUnavailable', { defaultValue: '无法验证资源，请返回办公室重试。' })}</p>}
      {binding && currentResource?.value && <><p>{t('teamPage.boundResource', { defaultValue: '绑定资源' })}: {maskChatSecrets(currentResource.value.displayName)}</p>
        <p>{t('teamPage.resourceState', { defaultValue: '资源状态' })}: {currentResource.value.qualification.resourceState} · {maskChatSecrets(currentResource.value.qualification.reason)}</p>
        <p>{t('teamPage.groupQualification', { defaultValue: '群组资格由服务端在创建时核验。' })}</p></>}
      <button type="submit" disabled={team.busy || !title.trim() || invalidResource || (!!binding && !currentResource?.value)}>{tr('create')}</button>
    </form>}
    {sessionId && team.session && <>
      <div className="team-page-topic">
        <label id={topicLabelId} htmlFor={topicSelectId}>{tr('topic')}</label>
        <select id={topicSelectId} aria-labelledby={topicLabelId} value={topic?.id ?? ''} onChange={event => setTopicId(event.target.value)}>
          {!topic && <option value="">{tr('selectTopic')}</option>}
          {team.topics.map(item => <option key={item.id} value={item.id}>{maskChatSecrets(item.title)} · {item.state}</option>)}
        </select>
      </div>
      <TeamConversationView session={team.session} participants={team.participants} messages={team.messages} works={team.works}
        onAddress={canCompose && !team.busy ? target => address(target.participantId) : undefined}
        onReply={canCompose && !team.busy ? target => {
          if (team.messages.some(m => m.id === target.replyToMessageId && m.sessionId === sessionId)) setReply(target.replyToMessageId);
        } : undefined}
        cancellationAvailable={team.session.id === sessionId} onInspectWork={id => void team.inspect(id)} onRequestCancel={id => void team.cancel(id)} />
      {canCompose ? <form className="team-page-compose" onSubmit={event => {
        event.preventDefault();
        if (!topic || !draftCurrent) return;
        void team.send({ topicId: topic.id, expectedTopicRevision: topic.revision, content: text,
          mentions: selected.map(participantId => ({ participantId, purpose: 'ADDRESS' as const })), replyToMessageId: reply });
      }}>
        <fieldset disabled={team.busy}>
          <legend>{tr('compose')}</legend>
          {reply && <div className="team-page-chip">{tr('reply')}：{maskChatSecrets(reply)} <button type="button" onClick={() => setReply(null)}>{tr('remove')}</button></div>}
          <div className="team-page-chips">{selected.map(id => <span className="team-page-chip" key={id}>
            @{maskChatSecrets(active.find(p => p.id === id)?.displayNameSnapshot || id)}
            <button type="button" onClick={() => setAddresses(ids => ids.filter(value => value !== id))}>{tr('remove')}</button>
          </span>)}</div>
          <button type="button" aria-expanded={picker} onClick={() => setPicker(value => !value)}>{tr('address')}</button>
          {picker && <div className="team-page-picker" aria-label={tr('participants')}>
            {active.map(p => <button type="button" key={p.id} disabled={selected.includes(p.id)} onClick={() => address(p.id)}>
              @{maskChatSecrets(p.displayNameSnapshot || p.id)}
            </button>)}
            {!active.length && <p>{tr('noParticipants')}</p>}
          </div>}
          <label>{tr('message')}<textarea rows={3} value={draftCurrent ? text : ''} onChange={event => setText(event.target.value)}
            onKeyDown={event => {
              if ((event.ctrlKey || event.metaKey) && event.key === 'Enter' && !event.nativeEvent.isComposing) event.currentTarget.form?.requestSubmit();
            }} /></label>
          <button type="submit" disabled={!text.trim() || team.busy || !draftCurrent}>{tr('send')}</button>
        </fieldset>
      </form> : <p>{tr('composeUnavailable')}</p>}
    </>}
  </main>;
}
