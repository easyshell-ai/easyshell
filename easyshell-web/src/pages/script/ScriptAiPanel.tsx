import { useState, useRef, useCallback, useLayoutEffect, useMemo, useSyncExternalStore } from 'react';
import { useTranslation } from 'react-i18next';
import { Alert, Button, Select, Input, Space, Typography, message, theme, Tabs, Tag, Tooltip } from 'antd';
import {
  RobotOutlined, ThunderboltOutlined, CheckOutlined, StopOutlined,
  CodeOutlined, DiffOutlined, FileTextOutlined, LoadingOutlined,
  EditOutlined,
} from '@ant-design/icons';
import CodeMirror from '@uiw/react-codemirror';
import CodeMirrorMerge from 'react-codemirror-merge';
import { StreamLanguage } from '@codemirror/language';
import { shell } from '@codemirror/legacy-modes/mode/shell';
import { EditorView } from '@codemirror/view';
import { generateScript, type ScriptGenerationResult } from '../../api/script';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';

const { TextArea } = Input;
const { Text, Paragraph } = Typography;

interface ScriptAiPanelProps {
  scriptType: string;
  currentScript?: string;
  revision: number;
  disabled?: boolean;
  onApply: (data: ScriptGenerationResult, expectedRevision: number) => number | null;
}

interface Preview {
  revision: number;
  original: string;
  result: ScriptGenerationResult;
  applied: boolean;
}

const OS_OPTIONS = [
  { value: 'ubuntu', labelKey: 'script.ai.osUbuntu' },
  { value: 'centos', labelKey: 'script.ai.osCentos' },
  { value: 'debian', labelKey: 'script.ai.osDebian' },
  { value: 'rhel', labelKey: 'script.ai.osRhel' },
  { value: 'alpine', labelKey: 'script.ai.osAlpine' },
  { value: 'generic', labelKey: 'script.ai.osGeneric' },
];

export default function ScriptAiPanel(props: ScriptAiPanelProps) {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  return <Assistant key={`${epoch}:${props.scriptType}`} {...props} epoch={epoch} />;
}

function Assistant({ scriptType, currentScript = '', revision, disabled, epoch, onApply }: ScriptAiPanelProps & { epoch: number }) {
  const { t, i18n } = useTranslation();
  const { token: themeToken } = theme.useToken();
  const [os, setOs] = useState('ubuntu');
  const [prompt, setPrompt] = useState('');
  const [pending, setPending] = useState<{ revision: number; original: string } | null>(null);
  const generating = pending !== null;
  const [stopped, setStopped] = useState(false);
  const [preview, setPreview] = useState<Preview | null>(null);
  const applied = preview?.applied;
  const sections = preview?.result;
  const [activeTab, setActiveTab] = useState('code');
  const abortRef = useRef<AbortController | null>(null);
  useLayoutEffect(() => () => {
    abortRef.current?.abort();
    abortRef.current = null;
  }, [revision, currentScript, disabled]);

  if (pending && (disabled || pending.revision !== revision || pending.original !== currentScript)) setPending(null);
  if (preview && (preview.revision !== revision || currentScript !== (preview.applied ? preview.result.content : preview.original))) {
    setPreview(null);
  }
  const [codeEditorHeight, setCodeEditorHeight] = useState<number | null>(null);
  const codeEditorContainerRef = useRef<HTMLDivElement>(null);
  const codeEditorDraggingRef = useRef(false);

  const isDark = themeToken.colorBgContainer !== '#ffffff' && themeToken.colorBgBase !== '#ffffff';

  const isModification = !!currentScript.trim();

  // CodeMirror extensions based on script type
  const editorExtensions = useMemo(() => {
    const langExt = [StreamLanguage.define(shell)];
    return [...langExt, EditorView.editable.of(false)];
  }, []);

  // Vertical resize handler for code editor
  const handleCodeEditorVResizeDown = useCallback((e: React.MouseEvent) => {
    e.preventDefault();
    codeEditorDraggingRef.current = true;
    const currentH = codeEditorContainerRef.current?.getBoundingClientRect().height || 300;
    const startY = e.clientY;
    const startH = currentH;

    const onMouseMove = (ev: MouseEvent) => {
      if (!codeEditorDraggingRef.current) return;
      const dy = ev.clientY - startY;
      const newH = Math.max(120, startH + dy);
      setCodeEditorHeight(newH);
    };

    const onMouseUp = () => {
      codeEditorDraggingRef.current = false;
      document.removeEventListener('mousemove', onMouseMove);
      document.removeEventListener('mouseup', onMouseUp);
      document.body.style.cursor = '';
      document.body.style.userSelect = '';
    };

    document.body.style.cursor = 'row-resize';
    document.body.style.userSelect = 'none';
    document.addEventListener('mousemove', onMouseMove);
    document.addEventListener('mouseup', onMouseUp);
  }, []);

  const handleGenerate = () => {
    if (!prompt.trim() || disabled || abortRef.current || getSessionEpoch() !== epoch) return;
    setStopped(false);
    setPending({ revision, original: currentScript });
    setPreview(null);
    setActiveTab('code');

    const controller = generateScript(
      {
        prompt: prompt.trim(),
        os,
        scriptType,
        language: i18n.language || 'zh-CN',
        existingScript: isModification ? currentScript : undefined,
      },
      (event) => {
        if (controller !== abortRef.current || controller.signal.aborted || epoch !== getSessionEpoch()) return;
        abortRef.current = null;
        setPending(null);
        if (event.type === 'DONE') {
          setPreview({ result: event.result, original: currentScript, revision, applied: false });
        } else {
          message.error(t(event.type === 'RATE_LIMITED' ? 'script.ai.rateLimited' : 'script.generationFailed'));
        }
      },
    );

    abortRef.current = controller;
  };

  const handleStop = useCallback(() => {
    abortRef.current?.abort();
    abortRef.current = null;
    setPending(null);
    setStopped(true);
  }, []);

  const handleApply = () => {
    if (disabled || applied || !preview || epoch !== getSessionEpoch() || abortRef.current) return;
    const next = onApply(preview.result, preview.revision);
    if (next === null) return;
    setPreview({ ...preview, applied: true, revision: next });
    message.success(t('script.ai.applySuccess'));
  };

  const renderCodeTab = () => {
    const scriptContent = sections?.content;

    return (
      <div style={{ display: 'flex', flexDirection: 'column', height: '100%', gap: 8 }}>
        {/* Metadata header: name + description */}
        {sections && (
          <div style={{
            padding: '8px 12px',
            background: themeToken.colorFillAlter,
            borderRadius: 6,
            border: `1px solid ${themeToken.colorBorderSecondary}`,
            flexShrink: 0,
          }}>
            {sections.name && (
              <div style={{ fontWeight: 600, fontSize: 14, marginBottom: sections.description ? 2 : 0 }}>
                {sections.name}
              </div>
            )}
            {sections.description && (
              <Text type="secondary" style={{ fontSize: 12 }}>{sections.description}</Text>
            )}
          </div>
        )}

        <div style={{
          flex: 1, minHeight: 200,
          border: `1px solid ${themeToken.colorBorderSecondary}`,
          borderRadius: 8,
          overflow: 'hidden',
        }}>
          {scriptContent ? (
            <CodeMirror
              value={scriptContent}
              extensions={editorExtensions}
              theme={isDark ? 'dark' : 'light'}
              height="100%"
              style={{ height: '100%', overflow: 'auto' }}
              editable={false}
              basicSetup={{
                lineNumbers: true,
                foldGutter: true,
                highlightActiveLine: false,
                autocompletion: false,
              }}
            />
          ) : (
            <div style={{
              height: '100%', display: 'flex', alignItems: 'center', justifyContent: 'center',
              color: themeToken.colorTextTertiary,
            }}>
              {generating ? (
                <Space direction="vertical" align="center">
                  <LoadingOutlined style={{ fontSize: 24 }} spin />
                  <Text type="secondary">{t('script.ai.preparingScript')}</Text>
                </Space>
              ) : (
                <Text type="secondary" italic>{t('script.ai.noContent')}</Text>
              )}
            </div>
          )}
        </div>
      </div>
    );
  };

  // Render the Diff tab — side-by-side comparison using CodeMirrorMerge
  const renderDiffTab = () => {
    const original = preview?.original;
    const modified = sections?.content;

    if (!modified) {
      return (
        <div style={{ height: '100%', display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
          <Text type="secondary" italic>{t('script.ai.noDiffContent')}</Text>
        </div>
      );
    }

    if (!original?.trim()) {
      return (
        <div style={{ height: '100%', display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
          <Space direction="vertical" align="center">
            <Tag color="green">{t('script.ai.newScript')}</Tag>
            <Text type="secondary">{t('script.ai.noDiffNewScript')}</Text>
          </Space>
        </div>
      );
    }

    return (
      <div style={{
        height: '100%',
        border: `1px solid ${themeToken.colorBorderSecondary}`,
        borderRadius: 8,
        overflow: 'auto',
      }}>
        <CodeMirrorMerge
          theme={isDark ? 'dark' : 'light'}
          style={{ width: '100%' }}
        >
          <CodeMirrorMerge.Original
            value={original}
            extensions={editorExtensions}
          />
          <CodeMirrorMerge.Modified
            value={modified}
            extensions={editorExtensions}
          />
        </CodeMirrorMerge>
      </div>
    );
  };

  // Render the Summary tab — AI's description of changes
  const renderSummaryTab = () => {
    const summary = sections?.summary;

    return (
      <div style={{ height: '100%', overflow: 'auto', padding: '8px 4px' }}>
        {summary ? (
          <div>
            <div style={{
              padding: 12,
              background: themeToken.colorFillAlter,
              borderRadius: 8,
              border: `1px solid ${themeToken.colorBorderSecondary}`,
            }}>
              <Paragraph style={{
                margin: 0, whiteSpace: 'pre-wrap', lineHeight: 1.8, fontSize: 13,
              }}>
                {summary}
              </Paragraph>
            </div>
          </div>
        ) : (
          <div style={{ height: '100%', display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
            {generating ? (
              <Space direction="vertical" align="center">
                <LoadingOutlined style={{ fontSize: 24 }} spin />
                <Text type="secondary">{t('script.ai.waitingSummary')}</Text>
              </Space>
            ) : isModification ? (
              <Text type="secondary" italic>{t('script.ai.noSummary')}</Text>
            ) : (
              <Text type="secondary" italic>{t('script.ai.summaryOnlyModify')}</Text>
            )}
          </div>
        )}
      </div>
    );
  };

  // Build tab items
  const tabItems = () => {
    const items = [
      {
        key: 'code',
        label: (
          <Space size={4}>
            <CodeOutlined />
            <span>{t('script.ai.tabCode')}</span>
            {generating && (
              <LoadingOutlined spin style={{ fontSize: 12, color: themeToken.colorPrimary }} />
            )}
          </Space>
        ),
        children: renderCodeTab(),
      },
    ];

    // Only show diff tab when there's an original script (modification mode)
    if (isModification) {
      items.push({
        key: 'diff',
        label: (
          <Space size={4}>
            <DiffOutlined />
            <span>{t('script.ai.tabDiff')}</span>
          </Space>
        ),
        children: renderDiffTab(),
      });
    }

    // Show summary tab for modifications
    if (isModification) {
      items.push({
        key: 'summary',
        label: (
          <Space size={4}>
            <FileTextOutlined />
            <span>{t('script.ai.tabSummary')}</span>
          </Space>
        ),
        children: renderSummaryTab(),
      });
    }

    return items;
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: '100%', gap: 10 }}>
      {stopped && <Alert type="warning" showIcon title={t('script.ai.stopped')} />}
      {/* Header */}
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
        <Space size={8}>
          <RobotOutlined style={{ fontSize: 18, color: themeToken.colorPrimary }} />
          <Text strong style={{ fontSize: 15 }}>{t('script.ai.title')}</Text>
        </Space>
        {isModification && (
          <Tooltip title={t('script.ai.modifyMode')}>
            <Tag icon={<EditOutlined />} color="blue">{t('script.ai.modifying')}</Tag>
          </Tooltip>
        )}
      </div>

      <Alert
        type="warning"
        showIcon
        title={t('script.ai.externalDataWarningTitle')}
        description={t('script.ai.externalDataWarningDescription')}
      />

      {/* OS Selector */}
      <div>
        <Text type="secondary" style={{ fontSize: 12, display: 'block', marginBottom: 4 }}>
          {t('script.ai.targetOs')}
        </Text>
        <Select
          value={os}
          disabled={disabled || generating}
          onChange={os => { setOs(os); setPreview(null); }}
          style={{ width: '100%' }}
          options={OS_OPTIONS.map((o) => ({ value: o.value, label: t(o.labelKey) }))}
        />
      </div>

      {/* Prompt Input */}
      <div>
        <Text type="secondary" style={{ fontSize: 12, display: 'block', marginBottom: 4 }}>
          {t('script.ai.promptLabel')}
        </Text>
        <TextArea
          value={prompt}
          onChange={(e) => { setPrompt(e.target.value); setPreview(null); }}
          placeholder={isModification ? t('script.ai.modifyPlaceholder') : t('script.ai.promptPlaceholder')}
          autoSize={{ minRows: 2, maxRows: 5 }}
          disabled={disabled || generating}
          onPressEnter={(e) => {
            if (e.ctrlKey || e.metaKey) {
              e.preventDefault();
              handleGenerate();
            }
          }}
        />
      </div>

      {/* Generate / Stop Button */}
      <Space>
        {generating ? (
          <Button icon={<StopOutlined />} onClick={handleStop} danger>
            {t('script.ai.stop')}
          </Button>
        ) : (
          <Button
            type="primary"
            icon={<ThunderboltOutlined />}
            onClick={handleGenerate}
            disabled={disabled || !prompt.trim()}
          >
            {t('script.ai.generate')}
          </Button>
        )}
      </Space>

      {/* Tabbed Content Area */}
      <div ref={codeEditorContainerRef} style={{
        ...(codeEditorHeight ? { height: codeEditorHeight, flexShrink: 0 } : { flex: 1, minHeight: 0 }),
        display: 'flex', flexDirection: 'column', overflow: 'hidden',
      }}>
        <Tabs
          activeKey={isModification ? activeTab : 'code'}
          onChange={setActiveTab}
          size="small"
          className="script-ai-tabs"
          style={{ flex: 1, display: 'flex', flexDirection: 'column', minHeight: 0 }}
          items={tabItems()}
          tabBarStyle={{ marginBottom: 8, flexShrink: 0 }}
        />
      </div>

      {/* Vertical resize handle for AI panel */}
      <div
        onMouseDown={handleCodeEditorVResizeDown}
        style={{
          height: 6,
          cursor: 'row-resize',
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'center',
          flexShrink: 0,
          marginTop: 2,
        }}
      >
        <div style={{
          width: 40,
          height: 3,
          borderRadius: 2,
          backgroundColor: themeToken.colorBorderSecondary,
        }} />
      </div>

      {/* Apply Button */}
      {sections && !generating && (
        <Button
          type="primary"
          icon={<CheckOutlined />}
          disabled={disabled || applied}
          onClick={handleApply}
          block
          style={applied
            ? { background: themeToken.colorSuccess, borderColor: themeToken.colorSuccess }
            : {}
          }
        >
          {applied ? t('script.ai.applied') : t('script.ai.apply')}
        </Button>
      )}

      <style>{`
        .cm-merge-a .cm-changedLine { background: rgba(255, 100, 100, 0.15) !important; }
        .cm-merge-b .cm-changedLine { background: rgba(100, 255, 100, 0.15) !important; }
        /* Fix Ant Design Tabs to fill available height */
        .script-ai-tabs .ant-tabs-content { height: 100%; }
        .script-ai-tabs .ant-tabs-content > .ant-tabs-tabpane { height: 100%; }
        .script-ai-tabs .ant-tabs-content > .ant-tabs-tabpane-active { display: flex; flex-direction: column; }
        /* Constrain CodeMirrorMerge width */
        .script-ai-tabs .cm-mergeView { max-width: 100%; overflow-x: auto; }
        .script-ai-tabs .cm-editor { max-height: 100%; }
      `}</style>
    </div>
  );
}
