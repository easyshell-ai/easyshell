import React from 'react';
import { Input, Select, Switch, TreeSelect, Button, Tooltip, theme } from 'antd';
import { ArrowUpOutlined, StopOutlined, ToolOutlined, ApartmentOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { PROVIDER_OPTIONS, MODEL_OPTIONS } from './constants';
import type { TreeNode } from './types';
import './chat-workspace.css';

const { TextArea } = Input;

interface ChatInputProps {
  resourceScopeLocked?: boolean;
  provider: string;
  model: string;
  enableTools: boolean;
  inputValue: string;
  loading: boolean;
  isStreaming: boolean;
  targetTreeData: TreeNode[];
  selectedTargetIds: string[];
  loadingTargets: boolean;
  inputRef: React.RefObject<React.ComponentRef<typeof TextArea> | null>;
  onProviderChange: (val: string) => void;
  onModelChange: (val: string) => void;
  onEnableToolsChange: (val: boolean) => void;
  onInputChange: (val: string) => void;
  onSelectedTargetIdsChange: (ids: string[]) => void;
  onSend: () => void;
  onStop: () => void;
  onKeyDown: (e: React.KeyboardEvent) => void;
}

const ChatInput: React.FC<ChatInputProps> = ({
  resourceScopeLocked = false,
  provider, model, enableTools, inputValue, loading, isStreaming,
  targetTreeData, selectedTargetIds, loadingTargets, inputRef,
  onProviderChange, onModelChange, onEnableToolsChange,
  onInputChange, onSelectedTargetIdsChange, onSend, onStop, onKeyDown,
}) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();

  return (
    <div className="ai-chat-input-wrapper workspace-input" style={{ color: token.colorText }}>
      <div className="workspace-composer" style={{ background: token.colorBgContainer, border: `1px solid ${token.colorBorder}`, borderRadius: token.borderRadiusLG * 2 }}>
        <TextArea
          ref={inputRef}
          value={inputValue}
          onChange={(e) => onInputChange(e.target.value)}
          onKeyDown={onKeyDown}
          placeholder={t('workspace.inputPlaceholder', { defaultValue: '描述你的目标，或从一个问题开始…' })}
          aria-label={t('workspace.messageInput', { defaultValue: '消息输入' })}
          autoSize={{ minRows: 2, maxRows: 8 }}
          variant="borderless"
          className="workspace-textarea"
        />
        <div className="workspace-composer-toolbar">
          <div className="workspace-composer-options">
            <Select
              aria-label={t('workspace.provider', { defaultValue: '模型提供商' })}
              value={provider}
              onChange={onProviderChange}
              options={PROVIDER_OPTIONS.map(opt => ({ ...opt, label: opt.label.startsWith('chat.') ? t(opt.label) : opt.label }))}
              className="workspace-provider" size="small" variant="borderless"
            />
            <Select
              aria-label={t('workspace.model', { defaultValue: '模型' })}
              value={model} onChange={onModelChange}
              options={(MODEL_OPTIONS[provider] || MODEL_OPTIONS.default).map(opt => ({ ...opt, label: opt.label.startsWith('chat.') ? t(opt.label) : opt.label }))}
              className="workspace-model" size="small" variant="borderless"
            />
            {!resourceScopeLocked && <TreeSelect
              aria-label={t('chat.selectTargets')}
              treeData={targetTreeData} value={selectedTargetIds} onChange={onSelectedTargetIdsChange}
              treeCheckable showCheckedStrategy={TreeSelect.SHOW_CHILD}
              placeholder={t('chat.selectTargets')} className="workspace-targets"
              size="small" variant="borderless" maxTagCount={1} maxTagTextLength={8}
              allowClear loading={loadingTargets} treeDefaultExpandAll suffix={<ApartmentOutlined />}
            />}
            {!resourceScopeLocked && <Tooltip title={t('chat.toolsTooltip')}>
              <label className="workspace-tools" style={{ color: token.colorTextSecondary }}>
                <ToolOutlined /><span>{t('chat.tools')}</span>
                <Switch size="small" aria-label={t('chat.tools')} checked={enableTools} onChange={onEnableToolsChange} />
              </label>
            </Tooltip>}
          </div>
          {isStreaming ? (
            <Button aria-label={t('ai.chat.stop')} title={t('ai.chat.stop')} icon={<StopOutlined />} onClick={onStop} shape="circle" />
          ) : (
            <Button
              aria-label={t('workspace.sendMessage', { defaultValue: '发送消息' })}
              title={t('workspace.sendMessage', { defaultValue: '发送消息' })}
              icon={<ArrowUpOutlined />} onClick={onSend} disabled={!inputValue.trim() || loading} shape="circle"
              style={!inputValue.trim() || loading ? undefined : { background: token.colorText, color: token.colorBgContainer, borderColor: token.colorText }}
            />
          )}
        </div>
      </div>
      <div className="workspace-input-note" style={{ color: token.colorTextTertiary }}>
        {t('workspace.displayMaskHint', { defaultValue: '常见凭据仅在消息展示中遮罩；输入与发送内容保持原样。' })}
      </div>
    </div>
  );
};

export default ChatInput;
