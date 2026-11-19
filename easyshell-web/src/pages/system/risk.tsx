import { useState, useEffect, useCallback } from 'react';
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
import HelpTip from '../../components/HelpTip';

const { Title, Text } = Typography;
const { TextArea } = Input;

const RiskConfig: React.FC = () => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const { isMobile } = useResponsive();
  const [loading, setLoading] = useState(false);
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
  const [assessment, setAssessment] = useState<RiskAssessment | null>(null);

  const fetchRules = useCallback(() => {
    setLoading(true);
    getRiskRules()
      .then((res) => {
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
        }
      })
      .catch(() => message.error(t('risk.fetchError')))
      .finally(() => setLoading(false));
  }, []);

  useEffect(() => {
    fetchRules();
  }, [fetchRules]);

  const handleSave = async () => {
    setSaving(true);
    try {
      const res = await saveRiskRules({
        bannedCommands,
        highCommands,
        lowCommands,
        lowCompoundCommands,
      });
      if (res.code === 200) {
        message.success(t('risk.saveSuccess'));
        fetchRules();
      } else {
        message.error(res.message || t('risk.saveError'));
      }
    } catch {
      message.error(t('risk.saveError'));
    } finally {
      setSaving(false);
    }
  };

  const handleAssess = async () => {
    if (!scriptContent.trim()) {
      message.warning(t('risk.scriptRequired'));
      return;
    }
    setAssessing(true);
    setAssessment(null);
    try {
      const res = await assessRisk({ scriptContent });
      if (res.code === 200 && res.data) {
        setAssessment(res.data);
      } else {
        message.error(res.message || t('risk.assessError'));
      }
    } catch {
      message.error(t('risk.assessError'));
    } finally {
      setAssessing(false);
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
        <HelpTip text={description} />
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
                closable
                onClose={() => removeCommand(commands, setCommands, cmd)}
                style={{ marginBottom: 4 }}
              >
                <code>{cmd}</code>
              </Tag>
            ))}
          </div>
        )}
      </div>

      <Space.Compact style={{ width: '100%' }}>
        <Input
          value={newValue}
          onChange={(e) => setNewValue(e.target.value)}
          onPressEnter={() => addCommand(commands, setCommands, newValue, setNewValue)}
          placeholder={placeholder}
          style={{ flex: 1 }}
        />
        <Button
          type="primary"
          icon={<PlusOutlined />}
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
      <div style={{ 
        marginBottom: 16, 
        display: 'flex', 
        justifyContent: 'space-between', 
        alignItems: 'center',
        flexWrap: isMobile ? 'wrap' : 'nowrap',
        gap: 8,
      }}>
        <Title level={isMobile ? 5 : 4} style={{ margin: 0, color: token.colorText }}>
          {t('risk.title')}
        </Title>
        <Button
          type="primary"
          icon={<SaveOutlined />}
          loading={saving}
          onClick={handleSave}
          size={isMobile ? 'small' : 'middle'}
        >
          {t('risk.saveRules')}
        </Button>
      </div>

      <Card style={{ marginBottom: 16 }}>
        <Title level={5} style={{ marginTop: 0 }}>{t('risk.behavior.title', { defaultValue: '执行行为与覆盖范围' })}<HelpTip text={t('risk.behavior.coverage', { defaultValue: '覆盖任务派发、AI Shell、工作流 script-exec；不逐条覆盖交互终端和所有 SSH 运维通道。未知命令按 MEDIUM 处理，需要确认。' })} /></Title>
        <Steps size="small" responsive={false} items={[
          { title: t('risk.behavior.low', { defaultValue: 'LOW 自动执行' }), status: 'finish' },
          { title: t('risk.behavior.confirm', { defaultValue: 'MEDIUM / HIGH 本人确认' }), status: 'process' },
          { title: t('risk.behavior.banned', { defaultValue: 'BANNED 直接拒绝' }), status: 'error' },
        ]} />
        {dirty && <Alert style={{ marginTop: 12 }} type="warning" showIcon
          title={t('risk.behavior.dirty', { defaultValue: '当前有未保存草稿；下方风险测试仍使用已生效策略。' })} />}
        {!!conflicts.length && <Alert style={{ marginTop: 12 }} type="error" showIcon
          title={t('risk.behavior.conflict', { defaultValue: '规则冲突：{{rules}} 同时出现在低风险和高/封禁列表中。执行时按更严格等级处理，HIGH/封禁优先。', rules: conflicts.join(', ') })} />}
      </Card>

      <Row gutter={[16, 16]} style={{ marginBottom: 16 }}>
        <Col xs={24} md={12}>
          {renderCommandCard(
            t('risk.bannedCommands'),
            t('risk.bannedDescription'),
            <StopOutlined style={{ fontSize: isMobile ? 16 : 18, color: token.colorError }} />,
            'magenta',
            token.colorError,
            token.colorErrorBg,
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
            <WarningOutlined style={{ fontSize: isMobile ? 16 : 18, color: token.colorWarning }} />,
            'red',
            token.colorWarning,
            token.colorWarningBg,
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
            t('risk.lowCompoundCommands', { defaultValue: '低风险复合命令' }),
            t('risk.lowCompoundDescription', { defaultValue: '只匹配完整命令或带惰性参数的已验证前缀；单条规则不会授权任意后续参数。' }),
            <SafetyCertificateOutlined style={{ fontSize: isMobile ? 16 : 18, color: token.colorSuccess }} />,
            'cyan',
            token.colorSuccess,
            token.colorSuccessBg,
            lowCompoundCommands,
            setLowCompoundCommands,
            newLowCompound,
            setNewLowCompound,
            t('risk.lowCompoundPlaceholder', { defaultValue: '例如 git status' }),
          )}
        </Col>
      </Row>

      <Collapse style={{ marginBottom: 16 }} items={[{
        key: 'builtin',
        label: <Space>{t('risk.builtin.title', { defaultValue: '内置规则（只读，删除自定义项不会删除它们）' })}
          <HelpTip text={t('risk.builtin.help', { defaultValue: '在 docker-compose.yml 的 easyshell-server.environment 中设置 RISK_BUILTIN_BANNED_COMMANDS、RISK_BUILTIN_HIGH_COMMANDS、RISK_BUILTIN_LOW_COMMANDS、RISK_BUILTIN_LOW_COMPOUND_COMMANDS（逗号分隔），或修改 application.yml 的 easyshell.risk.builtin.*；留空使用代码默认规则，重启后端生效。' })} />
          <Tag color={builtinFromDeployment ? 'blue' : 'default'}>{builtinFromDeployment
            ? t('risk.builtin.deployment', { defaultValue: '来自部署配置' })
            : t('risk.builtin.code', { defaultValue: '代码默认' })}</Tag></Space>,
        children: <Row gutter={[16, 16]}>
          {([
            [t('risk.bannedCommands'), defaultBanned, 'magenta'],
            [t('risk.highCommands'), defaultHigh, 'red'],
            [t('risk.lowCommands'), defaultLow, 'green'],
            [t('risk.lowCompoundCommands', { defaultValue: '低风险复合命令' }), defaultLowCompound, 'cyan'],
          ] as const).map(([label, items, color]) => <Col xs={24} md={12} key={label}>
            <Text strong>{label}</Text>
            <div style={{ marginTop: 8, display: 'flex', flexWrap: 'wrap', gap: 6 }}>
              {items.map(item => <Tag key={item} color={color}><code>{item}</code></Tag>)}
            </div>
          </Col>)}
        </Row>,
      }]} />

      <Card style={{ marginBottom: 16 }}>
        <Title level={5} style={{ marginTop: 0, color: token.colorText }}>
          {t('risk.scriptAssess.title')}<HelpTip text={t('risk.scriptAssess.description')} />
        </Title>

        <TextArea
          value={scriptContent}
          onChange={(e) => setScriptContent(e.target.value)}
          rows={8}
          placeholder={t('risk.scriptAssess.placeholder')}
          style={{ marginBottom: 12, fontFamily: 'monospace' }}
        />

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
              <Space>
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

export default RiskConfig;
