import { Space, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { normalizeScriptOS, scriptOSName } from '../../utils/scriptOS';

export default function ScriptOSTags({ values }: { values?: string[] | null }) {
  const { t } = useTranslation();
  const platforms = normalizeScriptOS(values);
  if (platforms.length === 0) return <Tag>{t('script.osUnspecified')}</Tag>;
  return (
    <Space size={[4, 4]} wrap>
      {platforms.map((value) => <Tag key={value}>{scriptOSName(value)}</Tag>)}
    </Space>
  );
}
