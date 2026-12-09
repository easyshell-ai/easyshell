import { useState, useCallback, useMemo, useEffect, useRef } from 'react';
import { useParams, useNavigate, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { Button, Input, Select, Space, Typography, message, theme, Spin, Tooltip, Alert, Modal, Segmented } from 'antd';
import {
  ArrowLeftOutlined, SaveOutlined,
  FullscreenOutlined, FullscreenExitOutlined,
  InfoCircleOutlined,
} from '@ant-design/icons';
import CodeMirror from '@uiw/react-codemirror';
import { StreamLanguage } from '@codemirror/language';
import { shell } from '@codemirror/legacy-modes/mode/shell';
import { getScript, createScript, updateScript } from '../../api/script';
import { getMarketScript } from '../../api/market';
import { normalizeScriptOS, scriptOSOptions } from '../../utils/scriptOS';
import ScriptAiPanel from './ScriptAiPanel';
import DraftNavigationGuard from './DraftNavigationGuard';
import { useTheme } from '../../contexts/themeContext';
import { useResponsive } from '../../hooks/useResponsive';

const MIN_PANEL_PCT = 20; // minimum panel width %
const DEFAULT_LEFT_PCT = 55;
const EMPTY_DRAFT = JSON.stringify({ name: '', description: '', content: '', scriptType: 'bash', supportedOS: [] });

export default function ScriptWorkbench() {
  const { id } = useParams();
  const navigate = useNavigate();
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const { isDark } = useTheme();
  const { isMobile } = useResponsive();
  const isEdit = !!id;
  const [searchParams] = useSearchParams();
  const templateId = searchParams.get('templateId');
  const marketSlug = searchParams.get('marketSlug');
  const [templateCopy, setTemplateCopy] = useState(false);
  const [marketSource, setMarketSource] = useState(false);
  const [loadError, setLoadError] = useState(false);
  const [baseline, setBaseline] = useState(EMPTY_DRAFT);
  const [saved, setSaved] = useState(false);
  const savedTarget = useRef('/script');
  useEffect(() => {
    if (!saved) return;
    const target = savedTarget.current;
    savedTarget.current = '/script';
    navigate(target, { replace: true });
  }, [navigate, saved]);
  const saveLock = useRef(false);
  const loadGeneration = useRef(0);
  const [loadAttempt, setLoadAttempt] = useState(0);

  const [loading, setLoading] = useState(isEdit || !!marketSlug);
  const [saving, setSaving] = useState(false);

  // Form State
  const [name, setName] = useState('');
  const [description, setDescription] = useState('');
  const [content, setContent] = useState('');
  const [scriptType, setScriptType] = useState('bash');
  const [supportedOS, setSupportedOS] = useState<string[]>([]);
  const draft = { name, description, content, scriptType, supportedOS };
  const dirty = templateCopy || JSON.stringify(draft) !== baseline;

  // Panel layout state
  const [leftPct, setLeftPct] = useState(DEFAULT_LEFT_PCT);
  const [expandedPanel, setExpandedPanel] = useState<'left' | 'right' | null>(null);
  const [mobilePane, setMobilePane] = useState<'editor' | 'ai'>('editor');
  const containerRef = useRef<HTMLDivElement>(null);
  const draggingRef = useRef(false);
  const editorContainerRef = useRef<HTMLDivElement>(null);

  const loadScript = async () => {
    const generation = ++loadGeneration.current;
    try {
      setLoading(true);
      setLoadError(false);
      const resource = id || templateId;
      if (!resource || !/^[1-9]\d*$/.test(resource)) throw new Error('id');
      const res = await getScript(Number(resource));
      if (generation !== loadGeneration.current) return;
      if (res.code === 200 && res.data?.id === Number(resource)) {
        const script = res.data;
        setTemplateCopy(script.isTemplate || !!templateId);
        setName(script.name);
        setDescription(script.description || '');
        setContent(script.content);
        setScriptType(script.scriptType);
        const platforms = normalizeScriptOS(script.supportedOS);
        setSupportedOS(platforms);
        setBaseline(JSON.stringify({
          name: script.name, description: script.description || '', content: script.content,
          scriptType: script.scriptType, supportedOS: platforms,
        }));
      } else {
        setLoadError(true);
        message.error(res.message || t('script.workbench.loadFailed'));
      }
    } catch {
      if (generation !== loadGeneration.current) return;
      setLoadError(true);
      message.error(t('script.workbench.loadFailed'));
    } finally {
      if (generation === loadGeneration.current) setLoading(false);
    }
  };

  useEffect(() => {
    setName(''); setDescription(''); setContent(''); setScriptType('bash');
    setSupportedOS([]);
    setTemplateCopy(false); setMarketSource(false); setLoadError(false); setSaved(false);
    setBaseline(EMPTY_DRAFT);
    if (marketSlug) {
      const generation = ++loadGeneration.current;
      setLoading(true);
      getMarketScript(marketSlug)
        .then((script) => {
          if (generation !== loadGeneration.current) return;
          setName(script.name);
          setDescription(script.description || '');
          setContent(script.content);
          setScriptType(script.scriptType);
          const platforms = normalizeScriptOS(script.supportedOS);
          setSupportedOS(platforms);
          setTemplateCopy(true);
          setMarketSource(true);
          setBaseline(JSON.stringify({
            name: script.name, description: script.description || '', content: script.content,
            scriptType: script.scriptType, supportedOS: platforms,
          }));
        })
        .catch(() => {
          if (generation === loadGeneration.current) setLoadError(true);
        })
        .finally(() => {
          if (generation === loadGeneration.current) setLoading(false);
        });
    } else if (isEdit || templateId) {
      loadScript();
    } else setLoading(false);
    return () => { ++loadGeneration.current; };
  }, [id, isEdit, templateId, marketSlug, loadAttempt]);

  const handleSave = async (run = false) => {
    if (saveLock.current || loadError) return;
    if (!name.trim()) {
      message.error(t('script.pleaseInputName'));
      return;
    }
    if (!content.trim()) {
      message.error(t('script.pleaseInputContent'));
      return;
    }

    try {
      saveLock.current = true;
      setSaving(true);
      let res;
      if (isEdit && !templateCopy) {
        res = await updateScript(Number(id), draft);
      } else {
        res = await createScript(draft);
      }

      if (res.code === 200 && Number.isSafeInteger(res.data?.id) && res.data.id > 0) {
        savedTarget.current = run ? `/task?compose=1&scriptId=${res.data.id}` : '/script';
        setSaved(true);
        message.success(isEdit ? t('common.updateSuccess') : t('common.createSuccess'));
      } else {
        message.error(res.message || t('common.operationFailed'));
      }
    } catch {
      message.error(t('common.operationFailed'));
    } finally {
      saveLock.current = false;
      setSaving(false);
    }
  };
  const leaveWorkbench = () => {
    if (saveLock.current) return;
    if (!saved && dirty) {
      Modal.confirm({ title: t('script.unsavedTitle'), content: t('script.unsavedBody'), okText: t('script.discard'), cancelText: t('common.cancel'), onOk: () => { savedTarget.current = '/script'; setSaved(true); } });
    } else navigate('/script');
  };

  const handleAiApply = useCallback((data: { name: string; description: string; content: string }) => {
    if (saveLock.current) return;
    setName(previous => data.name || previous);
    setDescription(previous => data.description || previous);
    setContent(data.content);
  }, []);

  const extensions = useMemo(() => {
    return [StreamLanguage.define(shell)];
  }, []);

  // --- Drag resize handler ---
  const handleMouseDown = useCallback((e: React.MouseEvent) => {
    e.preventDefault();
    draggingRef.current = true;
    const startX = e.clientX;
    const startPct = leftPct;

    const onMouseMove = (ev: MouseEvent) => {
      if (!draggingRef.current || !containerRef.current) return;
      const rect = containerRef.current.getBoundingClientRect();
      const dx = ev.clientX - startX;
      const newPct = startPct + (dx / rect.width) * 100;
      const clamped = Math.min(100 - MIN_PANEL_PCT, Math.max(MIN_PANEL_PCT, newPct));
      setLeftPct(clamped);
    };

    const onMouseUp = () => {
      draggingRef.current = false;
      document.removeEventListener('mousemove', onMouseMove);
      document.removeEventListener('mouseup', onMouseUp);
      document.body.style.cursor = '';
      document.body.style.userSelect = '';
    };

    document.body.style.cursor = 'col-resize';
    document.body.style.userSelect = 'none';
    document.addEventListener('mousemove', onMouseMove);
    document.addEventListener('mouseup', onMouseUp);
  }, [leftPct]);

  // --- Expand / Collapse ---
  const toggleExpand = useCallback((panel: 'left' | 'right') => {
    setExpandedPanel(prev => (prev === panel ? null : panel));
  }, []);

  // Compute actual widths
  const leftWidth = isMobile ? '100%' : expandedPanel === 'left' ? '100%' : expandedPanel === 'right' ? '0%' : `${leftPct}%`;
  const rightWidth = isMobile ? '100%' : expandedPanel === 'right' ? '100%' : expandedPanel === 'left' ? '0%' : `${100 - leftPct}%`;
  const showDivider = !isMobile && !expandedPanel;

  if (loading) {
    return (
      <div style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', height: '100%' }}>
        <Spin size="large" />
      </div>
    );
  }

  return (
    <div style={{
      display: 'flex',
      flexDirection: 'column',
      height: 'var(--es-content-inner-height, calc(100vh - 112px))',
      backgroundColor: token.colorBgContainer,
      borderRadius: token.borderRadiusLG,
      overflow: 'hidden'
    }}>
      <DraftNavigationGuard dirty={!saved && (saving || dirty)} />
      {loadError && <Alert type="error" title={t('script.workbench.loadFailed')} action={<Button onClick={() => setLoadAttempt(value => value + 1)}>{t('common.retry')}</Button>} />}
      {marketSource && <Alert type="info" showIcon title={t('script.workbench.marketHint')} style={{ margin: '12px 16px 0' }} />}
      {/* Header */}
      <div style={{
        padding: '12px 16px',
        borderBottom: `1px solid ${token.colorBorderSecondary}`,
        display: 'flex',
        alignItems: 'center',
        justifyContent: 'space-between',
        flexWrap: 'wrap',
        gap: 8,
        flexShrink: 0,
      }}>
        <Space align="center" size="middle" style={{ minWidth: 0, flex: '1 1 180px' }}>
          <Button
            type="text"
            icon={<ArrowLeftOutlined />}
            onClick={leaveWorkbench}
            title={t('script.workbench.backToList')}
          />
          <Typography.Title level={4} style={{ margin: 0, minWidth: 0, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }} title={isEdit && name ? `${t('script.workbench.editTitle')} : ${name}` : undefined}>
            {marketSource ? t('script.workbench.marketTitle') : (isEdit ? t('script.workbench.editTitle') : t('script.workbench.newTitle'))}
            {isEdit && name && !isMobile && ` : ${name}`}
          </Typography.Title>
        </Space>
        <Space wrap>
          <Button disabled={saving} onClick={leaveWorkbench}>
            {t('common.cancel')}
          </Button>
          <Button disabled={loadError || saving} onClick={() => void handleSave(true)}>{t('script.saveAndRun')}</Button>
          <Button
            type="primary"
            icon={<SaveOutlined />}
            onClick={() => void handleSave()} disabled={loadError || saving}
            loading={saving}
          >
            {saving ? t('script.workbench.saving') : t('common.save')}
          </Button>
        </Space>
      </div>

      {isMobile && <div style={{ padding: '8px 12px 0', flexShrink: 0 }}>
        <Segmented block value={mobilePane} onChange={value => setMobilePane(value as 'editor' | 'ai')}
          options={[{ value: 'editor', label: t('script.workbench.editorPanel') }, { value: 'ai', label: t('script.workbench.aiPanel') }]} />
      </div>}

      {/* Main Content: Two Columns with resize divider */}
      <div ref={containerRef} style={{ display: 'flex', flex: 1, minHeight: 0, position: 'relative' }}>

        {/* Left Column: Form & Editor */}
        <div style={{
          width: leftWidth,
          display: isMobile ? (mobilePane === 'editor' ? 'flex' : 'none') : expandedPanel === 'right' ? 'none' : 'flex',
          flexDirection: 'column',
          minHeight: 0,
          overflow: 'hidden',
          transition: expandedPanel !== null ? 'width 0.25s ease' : undefined,
        }}>
          {/* Expand button for left panel */}
          {!isMobile && <div style={{
            display: 'flex', alignItems: 'center', justifyContent: 'space-between',
            padding: '8px 16px 0 16px', flexShrink: 0,
          }}>
            <Typography.Text strong style={{ fontSize: 13, color: token.colorTextSecondary }}>
              {t('script.workbench.editorPanel')}
            </Typography.Text>
            <Tooltip title={expandedPanel === 'left' ? t('script.workbench.collapse') : t('script.workbench.expand')}>
              <Button
                type="text"
                size="small"
                icon={expandedPanel === 'left' ? <FullscreenExitOutlined /> : <FullscreenOutlined />}
                onClick={() => toggleExpand('left')}
              />
            </Tooltip>
          </div>}

          <div style={{ flex: 1, display: 'flex', flexDirection: 'column', padding: '8px 16px 16px 16px', minHeight: 0, overflow: 'auto' }}>
            <Space direction="vertical" size="small" style={{ width: '100%', marginBottom: 8, flexShrink: 0 }}>
              <div style={{ display: 'flex', gap: 12, alignItems: 'center', flexWrap: isMobile ? 'wrap' : 'nowrap' }}>
                <Input
                  placeholder={t('script.scriptName')}
                  value={name}
                  disabled={saving}
                  onChange={e => setName(e.target.value)}
                  style={{ flex: 1 }}
                  size="middle"
                />
                <Select
                  value={scriptType}
                  disabled={saving}
                  onChange={setScriptType}
                  style={{ width: isMobile ? 96 : 120 }}
                  options={[
                    { value: 'bash', label: 'Bash' },
                    { value: 'shell', label: 'Shell' }
                  ]}
                />
              </div>
              <Input
                placeholder={t('script.description')}
                value={description}
                disabled={saving}
                onChange={e => setDescription(e.target.value)}
                size="middle"
              />
              <Select
                mode="multiple"
                allowClear
                value={supportedOS}
                disabled={saving}
                onChange={setSupportedOS}
                placeholder={t('script.osOptional')}
                aria-label={t('script.operatingSystems')}
                style={{ width: '100%' }}
                maxTagCount={4}
                showSearch={{ optionFilterProp: 'label' }}
                options={scriptOSOptions}
              />
            </Space>

            <Alert
              message={t('script.workbench.parameterHint')}
              type="info"
              showIcon
              icon={<InfoCircleOutlined />}
              banner
              style={{ marginBottom: 8, flexShrink: 0 }}
            />

            <div ref={editorContainerRef} style={{
              flex: 1,
              minHeight: 200,
              border: `1px solid ${token.colorBorder}`,
              borderRadius: token.borderRadius,
              overflow: 'hidden',
              display: 'flex',
              flexDirection: 'column',
            }}>
              <CodeMirror
                value={content}
                editable={!saving}
                height="100%"
                extensions={extensions}
                onChange={setContent}
                theme={isDark ? 'dark' : 'light'}
                style={{ flex: 1, overflow: 'auto' }}
              />
            </div>

          </div>
        </div>

        {/* Drag Divider */}
        {showDivider && (
          <div
            onMouseDown={handleMouseDown}
            style={{
              width: 5,
              cursor: 'col-resize',
              backgroundColor: 'transparent',
              position: 'relative',
              flexShrink: 0,
              zIndex: 10,
            }}
          >
            {/* Visible line */}
            <div style={{
              position: 'absolute',
              top: 0,
              bottom: 0,
              left: 2,
              width: 1,
              backgroundColor: token.colorBorderSecondary,
            }} />
            {/* Hover indicator dots */}
            <div style={{
              position: 'absolute',
              top: '50%',
              left: '50%',
              transform: 'translate(-50%, -50%)',
              display: 'flex',
              flexDirection: 'column',
              gap: 3,
              opacity: 0.5,
            }}>
              {[0, 1, 2, 3, 4].map(i => (
                <div key={i} style={{
                  width: 3,
                  height: 3,
                  borderRadius: '50%',
                  backgroundColor: token.colorTextTertiary,
                }} />
              ))}
            </div>
          </div>
        )}

        {/* Right Column: AI Panel */}
        <div style={{
          width: rightWidth,
          display: isMobile ? (mobilePane === 'ai' ? 'flex' : 'none') : expandedPanel === 'left' ? 'none' : 'flex',
          flexDirection: 'column',
          minHeight: 0,
          overflow: 'hidden',
          transition: expandedPanel !== null ? 'width 0.25s ease' : undefined,
        }}>
          {/* Expand button for right panel */}
          {!isMobile && <div style={{
            display: 'flex', alignItems: 'center', justifyContent: 'space-between',
            padding: '8px 16px 0 16px', flexShrink: 0,
          }}>
            <Typography.Text strong style={{ fontSize: 13, color: token.colorTextSecondary }}>
              {t('script.workbench.aiPanel')}
            </Typography.Text>
            <Tooltip title={expandedPanel === 'right' ? t('script.workbench.collapse') : t('script.workbench.expand')}>
              <Button
                type="text"
                size="small"
                icon={expandedPanel === 'right' ? <FullscreenExitOutlined /> : <FullscreenOutlined />}
                onClick={() => toggleExpand('right')}
              />
            </Tooltip>
          </div>}

          <div style={{ flex: 1, display: 'flex', flexDirection: 'column', padding: '8px 16px 16px 16px', minHeight: 0, overflow: 'auto' }}>
            <ScriptAiPanel
              scriptType={scriptType}
              currentScript={content}
              onApply={handleAiApply}
            />
          </div>
        </div>

      </div>
    </div>
  );
}
