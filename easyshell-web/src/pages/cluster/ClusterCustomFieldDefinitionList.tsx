import { Button, Checkbox, Form, Input, InputNumber, Select, Typography } from 'antd';
import { DeleteOutlined, PlusOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';

/** Definition editor rendered inside the cluster create/edit Form. */
export default function ClusterCustomFieldDefinitionList({ newFieldKey }: { newFieldKey?: () => string }) {
  const { t } = useTranslation();
  const form = Form.useFormInstance();
  return <Form.List name="customFields">
    {(fields, { add, remove }) => <>
      <div className="cluster-custom-field-definition-head">
        <Typography.Text strong>{t('cluster.customFields.title')}</Typography.Text>
        <Typography.Text type="secondary">{t('cluster.customFields.definitionHint')}</Typography.Text>
      </div>
      <div className="cluster-custom-field-definitions">
        {fields.map(field => <div key={field.key} className="cluster-custom-field-definition"
          role="group" aria-label={`${t('cluster.customFields.title')} ${field.name + 1}`}>
          <Form.Item name={[field.name, 'id']} hidden><InputNumber /></Form.Item>
          {newFieldKey && <Form.Item name={[field.name, 'key']} hidden><Input /></Form.Item>}
          <div className="cluster-custom-field-definition-grid">
            <Form.Item
              name={[field.name, 'label']}
              label={t('cluster.customFields.label')}
              rules={[{ required: true, whitespace: true, message: t('cluster.customFields.labelRequired') }]}
            >
              <Input maxLength={64} placeholder={t('cluster.customFields.labelPlaceholder')} />
            </Form.Item>
            <Form.Item
              name={[field.name, 'type']}
              label={t('cluster.customFields.type')}
              rules={[{ required: true, message: t('cluster.customFields.typeRequired') }]}
            >
              <Select options={[
                { value: 'text', label: t('cluster.customFields.typeText') },
                { value: 'single_select', label: t('cluster.customFields.typeSingle') },
                { value: 'multi_select', label: t('cluster.customFields.typeMulti') },
              ]} />
            </Form.Item>
            <div className="cluster-custom-field-actions">
              <Form.Item name={[field.name, 'required']} valuePropName="checked" noStyle>
                <Checkbox>{t('cluster.customFields.required')}</Checkbox>
              </Form.Item>
              <Button
                type="text"
                danger
                aria-label={t('cluster.customFields.removeField')}
                icon={<DeleteOutlined />}
                onClick={() => remove(field.name)}
              />
            </div>
          </div>
          <Form.Item noStyle shouldUpdate={(previous, current) =>
            previous.customFields?.[field.name]?.type !== current.customFields?.[field.name]?.type}>
            {({ getFieldValue }) => getFieldValue(['customFields', field.name, 'type']) === 'text' ? null : (
              <Form.Item
                name={[field.name, 'options']}
                label={t('cluster.customFields.options')}
                normalize={(values: string[]) => [...new Set(values.map(value => value.trim()).filter(Boolean))]}
                rules={[
                  { type: 'array', required: true, message: t('cluster.customFields.optionsRequired') },
                  { type: 'array', max: 50, defaultField: { type: 'string', max: 128 } },
                ]}
              >
                <Select
                  mode="tags"
                  tokenSeparators={[',']}
                  placeholder={t('cluster.customFields.optionsPlaceholder')}
                  options={[]}
                />
              </Form.Item>
            )}
          </Form.Item>
        </div>)}
      </div>
      <Button
        type="dashed"
        block
        icon={<PlusOutlined />}
        disabled={fields.length >= 30 || undefined}
        style={{ marginTop: 10 }}
        onClick={() => {
          add({ label: '', type: 'text', options: [], required: false, ...(newFieldKey && { key: newFieldKey() }) });
          requestAnimationFrame(() => form.scrollToField(['customFields', fields.length, 'label'], { focus: true }));
        }}
      >
        {t('cluster.customFields.addField')}
      </Button>
    </>}
  </Form.List>;
}
