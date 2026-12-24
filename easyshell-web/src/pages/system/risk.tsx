import { useState, useEffect, useRef } from 'react';
import { useSessionEpoch, useSessionOwner } from '../../hooks/useSessionOwner';
import {
  Card,
  Button,
  Tag,
  Input,
  Space,
  Typography,
  Spin,
  message,
  theme,
  Row,
  Col,
  Table,
  Empty,
  Collapse,
  Steps,
  Alert,
} from 'antd';
import {
  SaveOutlined,
  PlusOutlined,
  ThunderboltOutlined,
  StopOutlined,
  WarningOutlined,
  SafetyCertificateOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useResponsive } from '../../hooks/useResponsive';
import { getRiskRules, saveRiskRules, assessRisk } from '../../api/ai';
import { riskLevelMap } from '../../utils/status';
import type { RiskLevel, RiskAssessment } from '../../types';
import HelpTip from '../../components/common/HelpTip';
import '../../components/form/FormModal.css';

const { Title, Text } = Typography;
const { TextArea } = Input;

const RiskConfig: React.FC = () => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const { isMobile } = useResponsive();
  const current = useSessionOwner();
  const [loading, setLoading] = useState(true);
  const [loadFailed, setLoadFailed] = useState(false);
  const [revision, setRevision] = useState(0);
  const assessmentId = useRef(0);
  const [saving, setSaving] = useState(false);
  const [assessing, setAssessing] = useState(false);

  const [bannedCommands, setBannedCommands] = useState<string[]>([]);
  const [highCommands, setHighCommands] = useState<string[]>([]);
  const [lowCommands, setLowCommands] = useState<string[]>([]);
  const [lowCompoundCommands, setLowCompoundCommands] = useState<string[]>([]);
  const [defaultBanned, setDefaultBanned] = useState<string[]>([]);
  const [defaultHigh, setDefaultHigh] = useState<string[]>([]);
  const [defaultLow, setDefaultLow] = useState<string[]>([]);
  const [defaultLowCompound, setDefaultLowCompound] = useState<string[]>([]);
  const [builtinFromDeployment, setBuiltinFromDeployment] = useState(false);

  const [newBanned, setNewBanned] = useState('');
  const [newHigh, setNewHigh] = useState('');
  const [newLow, setNewLow] = useState('');
  const [newLowCompound, setNewLowCompound] = useState('');
  const [dirty, setDirty] = useState(false);

  const [scriptContent, setScriptContent] = useState('');
  const [scriptRequired, setScriptRequired] = useState(false);
  const [assessment, setAssessment] = useState<RiskAssessment | null>(null);

  const reload = () => {
    setLoading(true);
    setLoadFailed(false);
    setRevision(value => value + 1);
  };
  useEffect(() => {
    let active = true;
    getRiskRules()
      .then((res) => {
        if (!active || !current()) return;
        if (res.code === 200 && res.data) {
          setBannedCommands(res.data.bannedCommands || []);
          setHighCommands(res.data.highCommands || []);
          setLowCommands(res.data.lowCommands || []);
          setLowCompoundCommands(res.data.lowCompoundCommands || []);
          setDefaultBanned(res.data.defaultBannedCommands || []);
          setDefaultHigh(res.data.defaultHighCommands || []);
          setDefaultLow(res.data.defaultLowCommands || []);
          setDefaultLowCompound(res.data.defaultLowCompoundCommands || []);
          setBuiltinFromDeployment(res.data.builtinFromDeployment === true);
          setDirty(false);
        } else setLoadFailed(true);
      })
      .catch(() => { if (active && current()) setLoadFailed(true); })
      .finally(() => { if (active && current()) setLoading(false); });
    return () => { active = false; };
  }, [current, revision]);

  const handleSave = async () => {
    if (!current() || saving || loading || loadFailed) return;
    setSaving(true);
    try {
      const res = await saveRiskRules({
        bannedCommands,
        highCommands,
        lowCommands,
        lowCompoundCommands,
      });
      if (!current()) return;
      if (res.code === 200) {
        message.success(t('risk.saveSuccess'));
        reload();
      } else {
        message.error(res.message || t('risk.saveError'));
      }
    } catch {
      if (current()) message.error(t('risk.saveError'));
    } finally {
      if (current()) setSaving(false);
    }
  };

  const handleAssess = async () => {
    if (!scriptContent.trim()) {
      setScriptRequired(true);
      return;
    }
    const id = ++assessmentId.current;
    setAssessing(true);
    setAssessment(null);
    try {
      const res = await assessRisk({ scriptContent });
      if (!current() || id !== assessmentId.current) return;
      if (res.code === 200 && res.data) {
        setAssessment(res.data);
      } else {
        message.error(res.message || t('risk.assessError'));
      }
    } catch {
      if (current() && id === assessmentId.current) message.error(t('risk.assessError'));
    } finally {
      if (current() && id === assessmentId.current) setAssessing(false);
    }
  };

  const addCommand = (
    list: string[],
    setList: (v: string[]) => void,
    value: string,
    setValue: (v: string) => void,
  ) => {
    const trimmed = value.trim();
    if (!trimmed) return;
    if (list.includes(trimmed)) {
      message.warning(t('risk.commandExists'));
      return;
    }
    setList([...list, trimmed]);
    setValue('');
    setDirty(true);
  };

  const removeCommand = (list: string[], setList: (v: string[]) => void, cmd: string) => {
    setList(list.filter((c) => c !== cmd));
    setDirty(true);
  };

  const renderCommandCard = (
    title: string,
    description: string,
    icon: React.ReactNode,
    color: string,
    borderColor: string,
    bgColor: string,
    commands: string[],
    setCommands: (v: string[]) => void,
    newValue: string,
    setNewValue: (v: string) => void,
    placeholder: string,
  ) => (
    <Card
      style={{ borderTop: `3px solid ${borderColor}`, height: '100%' }}
      styles={{ body: { padding: '12px 16px' } }}
    >
      <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 12 }}>
        {icon}
        <Text strong style={{ fontSize: 15, color: token.colorText }}>{title}</Text>
        <Tag color={color}>{commands.length}</Tag>
        <HelpTip interactive title={description} ariaLabel={`${title} · ${t('header.help')}`} />
      </div>

      <div
        style={{
          minHeight: 80,
          maxHeight: 200,
          overflowY: 'auto',
          padding: 12,
          borderRadius: 8,
          background: bgColor,
          marginBottom: 12,
        }}
      >
        {commands.length === 0 ? (
          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('risk.noCommands')} style={{ margin: '8px 0' }} />
        ) : (
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
            {commands.map((cmd) => (
              <Tag
                key={`custom-${cmd}`}
                color={color}
                closable={!saving}
                onClose={() => removeCommand(commands, setCommands, cmd)}
                style={{ marginBottom: 4, maxWidth: '100%', whiteSpace: 'normal', overflowWrap: 'anywhere' }}
              >
                <code>{cmd}</code>
              </Tag>
            ))}
          </div>
        )}
      </div>

      <Space.Compact style={{ width: '100%' }}>
        <Input
          aria-label={title}
          value={newValue}
          disabled={saving}
          onChange={(e) => setNewValue(e.target.value)}
          onPressEnter={() => addCommand(commands, setCommands, newValue, setNewValue)}
          placeholder={placeholder}
          style={{ flex: 1, minWidth: 0 }}
        />
        <Button
          type="primary"
          icon={<PlusOutlined />}
          disabled={saving || !newValue.trim()}
          onClick={() => addCommand(commands, setCommands, newValue, setNewValue)}
        >
          {t('common.add')}
        </Button>
      </Space.Compact>
    </Card>
  );

  const conflicts = Array.from(new Set([
    ...lowCommands.filter(item => highCommands.includes(item) || bannedCommands.includes(item)),
    ...lowCompoundCommands.filter(item => highCommands.includes(item) || bannedCommands.includes(item)),
  ]));

  if (loading) {
    return (
      <div style={{ display: 'flex', justifyContent: 'center', paddingTop: 120 }}>
        <Spin size="large" />
      </div>
    );
  }

  return (
    <div>
      {dirty && !loadFailed && <div className="risk-dirty-banner" role="status" style={{ flexWrap: 'wrap' }}>
        <span>{t('risk.behavior.dirty')}</span>
        <Button type="primary" size="small" icon={<SaveOutlined />} loading={saving} onClick={handleSave}>{t('risk.saveRules')}</Button>
      </div>}
      <div className="settings-inline-head">
        <Title level={4} className="settings-page-title" style={{ margin: 0, color: token.colorText }}>
          {t('risk.title')}
        </Title>
        <Button
          type="primary"
          icon={<SaveOutlined />}
          loading={saving}
          disabled={loadFailed}
          onClick={handleSave}
          size={isMobile ? 'small' : 'middle'}
        >
          {t('risk.saveRules')}
        </Button>
      </div>

      <div className="risk-behavior-strip">
        <Text strong>{t('risk.behavior.title')}<HelpTip interactive title={t('risk.behavior.coverage')}
          ariaLabel={`${t('risk.behavior.title')} · ${t('header.help')}`} /></Text>
        <Steps size="small" items={[
          { title: t('risk.behavior.low'), status: 'finish' },
          { title: t('risk.behavior.confirm'), status: 'process' },
          { title: t('risk.behavior.banned'), status: 'error' },
        ]} />
        {!!conflicts.length && <Alert style={{ marginTop: 12 }} type="error" showIcon
          title={t('risk.behavior.conflict', { rules: conflicts.join(', ') })} />}
      </div>

      {loadFailed ? <Alert type="error" showIcon title={t('risk.fetchError')} style={{ marginBottom: 16 }}
        action={<Button onClick={reload}>{t('common.retry')}</Button>} /> : <Row gutter={[16, 16]} style={{ marginBottom: 16 }}>
        <Col xs={24} md={12}>
          {renderCommandCard(
            t('risk.bannedCommands'),
            t('risk.bannedDescription'),
            <StopOutlined style={{ fontSize: isMobile ? 16 : 18, color: 'var(--es-sem-risk-banned-text)' }} />,
            'purple',
            'var(--es-sem-risk-banned-text)',
            'var(--es-sem-risk-banned-bg)',
            bannedCommands,
            setBannedCommands,
            newBanned,
            setNewBanned,
            t('risk.bannedPlaceholder'),
          )}
        </Col>
        <Col xs={24} md={12}>
          {renderCommandCard(
            t('risk.highCommands'),
            t('risk.highDescription'),
            <WarningOutlined style={{ fontSize: isMobile ? 16 : 18, color: token.colorError }} />,
            'red',
            token.colorError,
            token.colorErrorBg,
            highCommands,
            setHighCommands,
            newHigh,
            setNewHigh,
            t('risk.highPlaceholder'),
          )}
        </Col>
        <Col xs={24} md={12}>
          {renderCommandCard(
            t('risk.lowCommands'),
            t('risk.lowDescription'),
            <SafetyCertificateOutlined style={{ fontSize: isMobile ? 16 : 18, color: token.colorSuccess }} />,
            'green',
            token.colorSuccess,
            token.colorSuccessBg,
            lowCommands,
            setLowCommands,
            newLow,
            setNewLow,
            t('risk.lowPlaceholder'),
          )}
        </Col>
        <Col xs={24} md={12}>
          {renderCommandCard(
            t('risk.lowCompoundCommands'),
            t('risk.lowCompoundDescription'),
            <SafetyCertificateOutlined style={{ fontSize: isMobile ? 16 : 18, color: token.colorSuccess }} />,
            'green',
            token.colorSuccess,
            token.colorSuccessBg,
            lowCompoundCommands,
            setLowCompoundCommands,
            newLowCompound,
            setNewLowCompound,
            t('risk.lowCompoundPlaceholder'),
          )}
        </Col>
      </Row>}

      {!loadFailed && <Collapse style={{ marginBottom: 16 }} items={[{
        key: 'builtin',
        label: <Space wrap>{t('risk.builtin.title')}
          <Tag color={builtinFromDeployment ? 'blue' : 'default'}>{builtinFromDeployment
            ? t('risk.builtin.deployment')
            : t('risk.builtin.code')}</Tag></Space>,
        children: <Row gutter={[16, 16]}>
          <Col span={24}><Text type="secondary" style={{ overflowWrap: 'anywhere' }}>{t('risk.builtin.help')}</Text></Col>
          {([
            [t('risk.bannedCommands'), defaultBanned, 'purple'],
            [t('risk.highCommands'), defaultHigh, 'red'],
            [t('risk.lowCommands'), defaultLow, 'green'],
            [t('risk.lowCompoundCommands'), defaultLowCompound, 'green'],
          ] as const).map(([label, items, color]) => <Col xs={24} md={12} key={label}>
            <Text strong>{label}</Text>
            <div style={{ marginTop: 8, display: 'flex', flexWrap: 'wrap', gap: 6 }}>
              {items.map(item => <Tag key={item} color={color} style={{ maxWidth: '100%', whiteSpace: 'normal', overflowWrap: 'anywhere' }}><code>{item}</code></Tag>)}
            </div>
          </Col>)}
        </Row>,
      }]} />}

      <Card style={{ marginBottom: 16 }}>
        <Title level={5} style={{ marginTop: 0, color: token.colorText }}>
          <label htmlFor="risk-script">{t('risk.scriptAssess.title')}</label>
          <HelpTip interactive title={t('risk.scriptAssess.description')} ariaLabel={`${t('risk.scriptAssess.title')} · ${t('header.help')}`} />
        </Title>

        <TextArea
          id="risk-script"
          className="es-form-code"
          spellCheck={false}
          status={scriptRequired ? 'error' : undefined}
          aria-invalid={scriptRequired}
          aria-describedby={scriptRequired ? 'risk-script-error' : undefined}
          value={scriptContent}
          onChange={(e) => {
            assessmentId.current++;
            setAssessing(false);
            setAssessment(null);
            setScriptRequired(false);
            setScriptContent(e.target.value);
          }}
          rows={8}
          placeholder={t('risk.scriptAssess.placeholder')}
          style={{ marginBottom: 12 }}
        />
        {scriptRequired && <Typography.Paragraph id="risk-script-error" role="alert" type="danger">{t('risk.scriptRequired')}</Typography.Paragraph>}

        <Button
          type="primary"
          icon={<ThunderboltOutlined />}
          loading={assessing}
          onClick={handleAssess}
          style={{ marginBottom: 16 }}
        >
          {t('risk.scriptAssess.button')}
        </Button>

        {assessment && (
          <div>
            <div
              style={{
                padding: '12px 16px',
                borderRadius: 8,
                marginBottom: 16,
                background: assessment.overallRisk === 'LOW'
                  ? token.colorSuccessBg
                  : assessment.overallRisk === 'MEDIUM'
                  ? token.colorWarningBg
                  : token.colorErrorBg,
                border: `1px solid ${
                  assessment.overallRisk === 'LOW'
                    ? token.colorSuccessBorder
                    : assessment.overallRisk === 'MEDIUM'
                    ? token.colorWarningBorder
                    : token.colorErrorBorder
                }`,
              }}
            >
              <Space wrap>
                <Text strong style={{ color: token.colorText }}>{t('risk.scriptAssess.overallRisk')}</Text>
                <Tag color={riskLevelMap[assessment.overallRisk]?.color} style={{ fontSize: 14, padding: '2px 12px' }}>
                  {t(riskLevelMap[assessment.overallRisk]?.text)}
                </Tag>
                {assessment.autoExecutable && (
                  <Tag color="green">{t('risk.scriptAssess.autoExecutable')}</Tag>
                )}
                {!assessment.autoExecutable && (
                  <Tag color="red">{t('risk.scriptAssess.notAutoExecutable')}</Tag>
                )}
              </Space>
              {assessment.bannedMatches && assessment.bannedMatches.length > 0 && (
                <div style={{ marginTop: 8 }}>
                  <Text type="danger">
                    {t('risk.scriptAssess.bannedMatch')}{assessment.bannedMatches.join(', ')}
                  </Text>
                </div>
              )}
            </div>

            {assessment.commandRisks && assessment.commandRisks.length > 0 && (
              <Table
                scroll={{ x: 500 }}
                dataSource={assessment.commandRisks.map((r, i) => ({ ...r, key: i }))}
                columns={[
                  {
                    title: t('risk.scriptAssess.colCommand'),
                    dataIndex: 'command',
                    key: 'command',
                    render: (text: string) => <code>{text}</code>,
                  },
                  {
                    title: t('risk.scriptAssess.colLevel'),
                    dataIndex: 'level',
                    key: 'level',
                    width: 120,
                    render: (level: RiskLevel) => (
                      <Tag color={riskLevelMap[level]?.color}>{t(riskLevelMap[level]?.text)}</Tag>
                    ),
                  },
                  {
                    title: t('risk.scriptAssess.colReason'),
                    dataIndex: 'reason',
                    key: 'reason',
                  },
                ]}
                pagination={false}
                size="small"
              />
            )}
          </div>
        )}
      </Card>
    </div>
  );
};

export default function RiskSettings() {
  return <RiskConfig key={useSessionEpoch()} />;
}
