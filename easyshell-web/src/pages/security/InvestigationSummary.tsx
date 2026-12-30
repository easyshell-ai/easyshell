import type { ReactNode } from 'react';
import { FileSearchOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { Root } from 'mdast';
import remarkGfm from 'remark-gfm';
import MarkdownContent from '../../components/MarkdownContent';

// Older reports use short colon-delimited labels and indented output in list items.
// Format only plain text nodes, leaving existing Markdown and fenced code intact.
function reportLayout() {
  return (tree: Root) => {
    for (const [index, block] of tree.children.entries()) {
      if (block.type === 'paragraph') {
        const first = block.children[0];
        if (first?.type !== 'text') continue;
        const label = /^[^:\n：]{1,30}(?:：|:(?=\s|$))/u.exec(first.value)?.[0];
        if (!label) continue;
        if (block.children.length === 1 && label === first.value) {
          tree.children[index] = { type: 'heading', depth: 2, children: block.children };
        } else {
          first.value = first.value.slice(label.length);
          block.children.unshift({ type: 'strong', children: [{ type: 'text', value: label }] });
        }
      } else if (block.type === 'list') {
        for (const item of block.children) {
          const paragraph = item.children[0];
          if (paragraph?.type !== 'paragraph' || !paragraph.children.some(node => node.type === 'inlineCode')) continue;
          const last = paragraph.children.at(-1);
          if (last?.type !== 'text') continue;
          const [line, ...output] = last.value.split('\n');
          if (!/[:：]\s*$/u.test(line) || !output.length) continue;
          last.value = line;
          item.children.splice(1, 0, { type: 'code', lang: 'text', value: output.join('\n') });
        }
      }
    }
  };
}

const plugins = [remarkGfm, reportLayout];

export default function InvestigationSummary({ text, children }: { text?: string | null; children?: ReactNode }) {
  const { t } = useTranslation();
  return <section className="security-panel security-investigation-summary">
    <header className="security-panel-head">
      <h2 className="security-panel-title"><FileSearchOutlined aria-hidden />{t('security.invest.detail.aiSummary')}</h2>
    </header>
    <div className="security-panel-body">
      {text?.trim() ? <MarkdownContent content={text} hideImages remarkPlugins={plugins} />
        : <span className="security-kicker">{t('security.invest.detail.noAiSummary')}</span>}
    </div>
    {children}
  </section>;
}
