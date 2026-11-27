import { Button, Space, Tooltip } from 'antd';
import {
  SearchOutlined,
  FullscreenOutlined,
  FullscreenExitOutlined,
  CopyOutlined,
  SnippetsOutlined,
  FolderOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';

interface TerminalToolbarProps {
  onToggleFiles: () => void;
  onSearch: () => void;
  onToggleFullscreen: () => void;
  onCopy: () => void;
  onPaste: () => void;
  isFullscreen: boolean;
  isFileManagerOpen: boolean;
}

const TerminalToolbar: React.FC<TerminalToolbarProps> = ({
  onToggleFiles,
  onSearch,
  onToggleFullscreen,
  onCopy,
  onPaste,
  isFullscreen,
  isFileManagerOpen,
}) => {
  const { t } = useTranslation();

  return (
    <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 4 }}>
      <Space size={2}>
        <Tooltip title={t('terminal.toolbar.files')}>
          <Button
            type={isFileManagerOpen ? 'default' : 'text'}
            size="small"
            icon={<FolderOutlined />}
            onClick={onToggleFiles}
            disabled={false}
          />
        </Tooltip>
        <Tooltip title={t('terminal.toolbar.search')}>
          <Button
            type="text"
            size="small"
            icon={<SearchOutlined />}
            onClick={onSearch}
          />
        </Tooltip>
        <Tooltip title={t('terminal.toolbar.copy')}>
          <Button
            type="text"
            size="small"
            icon={<CopyOutlined />}
            onClick={onCopy}
          />
        </Tooltip>
        <Tooltip title={t('terminal.toolbar.paste')}>
          <Button
            type="text"
            size="small"
            icon={<SnippetsOutlined />}
            onClick={onPaste}
          />
        </Tooltip>
        <Tooltip
          title={
            isFullscreen
              ? t('terminal.toolbar.exitFullscreen')
              : t('terminal.toolbar.fullscreen')
          }
        >
          <Button
            type="text"
            size="small"
            icon={isFullscreen ? <FullscreenExitOutlined /> : <FullscreenOutlined />}
            onClick={onToggleFullscreen}
          />
        </Tooltip>
      </Space>
    </div>
  );
};

export default TerminalToolbar;
