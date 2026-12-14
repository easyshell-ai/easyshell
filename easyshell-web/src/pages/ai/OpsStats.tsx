import { RightOutlined } from '@ant-design/icons';
import { Link } from 'react-router-dom';

interface Metric {
  label: string;
  value?: number;
  to?: string;
  tone?: 'active' | 'error' | 'warning' | 'neutral';
  total?: number;
}

export default function OpsStats({ items, selected, onSelect }: {
  items: Metric[];
  selected?: number;
  onSelect?: (index: number) => void;
}) {
  return <div className="ops-stats">
    {items.map(({ label, value, tone, total, to }, index) => {
      const content = <>
        <span>{label}{to && <RightOutlined aria-hidden />}</span>
        <strong>{value ?? '—'}{total != null && <small> / {total}</small>}</strong>
      </>;
      if (to) return <Link key={label} to={to} data-tone={tone}>{content}</Link>;
      return onSelect
        ? <button key={label} type="button" aria-pressed={index === selected} data-tone={tone}
          onClick={() => onSelect(index === selected ? 0 : index)}>{content}</button>
        : <div key={label} data-tone={tone}>{content}</div>;
    })}
  </div>;
}
