import { Form, InputNumber } from 'antd';
import { useTranslation } from 'react-i18next';

export default function WindowField({ interval }: { interval: number }) {
  const { t } = useTranslation();
  return <Form.Item name="windowSeconds" label={t('monitorRules.window')}
    rules={[{ type: 'integer', min: interval, max: 86400 }]}>
    <InputNumber min={interval} max={86400} placeholder={t('monitorRules.eachSample')} suffix={t('common.seconds')} />
  </Form.Item>;
}
