import React, { useState, useRef } from 'react';
import ReactMarkdown from 'react-markdown';
import type { Components } from 'react-markdown';
import type { PluggableList, Plugin } from 'unified';
import type { Root } from 'mdast';
import { visitParents } from 'unist-util-visit-parents';
import remarkGfm from 'remark-gfm';
import rehypeHighlight from 'rehype-highlight';
import { useTranslation } from 'react-i18next';
import { CheckOutlined, CopyOutlined } from '@ant-design/icons';
import { message } from 'antd';
import { copyText } from '../utils/copyText';
import './MarkdownContent.css';

interface MarkdownContentProps {
  content: string;
  deferHighlight?: boolean;
  hideImages?: boolean;
  remarkPlugins?: PluggableList;
}

interface CodeBlockProps {
  children?: React.ReactNode;
  className?: string;
}

const CodeBlock = ({ children, className }: CodeBlockProps) => {
  const { t } = useTranslation();
  const [copied, setCopied] = useState(false);
  const codeRef = useRef<HTMLElement>(null);
  
  const match = /language-(\w+)/.exec(className || '');
  const language = match ? match[1] : '';

  const handleCopy = async () => {
    if (!codeRef.current) return;
    if (!await copyText(codeRef.current.textContent || '')) {
      message.error(t('common.copyFailed'));
      return;
    }
    setCopied(true);
    setTimeout(() => setCopied(false), 2000);
  };

  return (
    <div className="code-block-wrapper">
      <div className="code-block-header">
        <span className="code-block-lang">{language}</span>
        <button type="button" className="code-block-copy" onClick={handleCopy} title={t('markdown.copyCode')}
          aria-label={t(copied ? 'common.copied' : 'markdown.copyCode')}>
          {copied ? <CheckOutlined aria-hidden /> : <CopyOutlined aria-hidden />}
        </button>
      </div>
      <pre className="code-block-pre">
        <code ref={codeRef} className={className}>
          {children}
        </code>
      </pre>
    </div>
  );
};

const markdownComponents: Components = {
  pre: ({ children }) => <>{children}</>,
  code: ({ children, className }) => {
    const isBlock = /language-(\w+)/.exec(className || '') || className?.includes('hljs');
    if (isBlock) {
      return (
        <CodeBlock className={className}>
          {children}
        </CodeBlock>
      );
    }
    return (
      <code className="inline-code">
        {children}
      </code>
    );
  },
  table: ({ children }) => (
    <div className="markdown-table-wrapper">
      <table className="markdown-table">
        {children}
      </table>
    </div>
  ),
  th: ({ children }) => <th>{children}</th>,
  td: ({ children }) => <td>{children}</td>,
  h1: ({ children }) => <h2 style={{ margin: '12px 0 4px' }}>{children}</h2>,
  h2: ({ children }) => <h3 style={{ margin: '12px 0 4px' }}>{children}</h3>,
  h3: ({ children }) => <h4 style={{ margin: '12px 0 4px' }}>{children}</h4>,
  li: ({ children }) => <li style={{ marginLeft: 16 }}>{children}</li>,
  p: ({ children }) => <p style={{ margin: '3px 0' }}>{children}</p>,
};

// GFM splits cells before parsing inline code, then drops cells past the header width.
// Parse a suspect row as a paragraph to let Markdown identify matching backtick runs.
const tableCodePipes: Plugin<[], Root> = function () {
  const escapeRow = (row: string) => {
    if (!row.includes('`') || !row.includes('|')) return row;
    const line = `x ${row}`;
    let result = '';
    let cursor = 0;
    visitParents(this.parse(line) as Root, 'inlineCode', code => {
      const start = code.position?.start.offset;
      const end = code.position?.end.offset;
      if (start == null || end == null || !code.value.includes('|')) return;
      const escaped = line.slice(start, end).replace(/(?<!\\)(?:\\\\)*\|/g, match => `\\${match}`);
      result += line.slice(cursor, start) + escaped;
      cursor = end;
    });
    return cursor ? (result + line.slice(cursor)).slice(2) : row;
  };

  return (tree, file) => {
    const source = String(file);
    if (!source.includes('`') || !source.includes('|')) return;
    let result = '';
    let cursor = 0;
    visitParents(tree, ['tableRow', 'paragraph'], (node, parents) => {
      const start = node.position?.start.offset;
      const end = node.position?.end.offset;
      if (start == null || end == null) return;
      const raw = source.slice(start, end);
      if (node.type === 'paragraph') {
        // A pipe in the header can prevent recognition of the entire table.
        const [header, delimiter] = raw.split(/\r\n?|\n/, 2);
        if (!delimiter?.includes('|') || !/^[ \t>:|-]+$/.test(delimiter)) return;
        const fixedHeader = escapeRow(header);
        if (fixedHeader === header) return;

        // Only the first line's quote markers are outside the paragraph range.
        const depth = parents.filter(parent => parent.type === 'blockquote').length;
        const candidate = '>'.repeat(depth) + fixedHeader + raw.slice(header.length);
        let table = (this.parse(candidate) as Root).children[0];
        while (table?.type === 'blockquote') table = table.children[0];
        if (table?.type !== 'table' || table.position?.end.offset == null) return;

        // Lazy continuation lines can fall outside the table after the header is fixed.
        const tableEnd = end - (candidate.length - table.position.end.offset);
        const body = source.slice(start + header.length, tableEnd);
        result += source.slice(cursor, start) + fixedHeader + body.replace(/[^\r\n]+/g, escapeRow);
        cursor = tableEnd;
      } else if (node.type === 'tableRow' && node.children.some(cell =>
        cell.children.some(child => child.type === 'text' && child.value.includes('`')))) {
        const fixed = escapeRow(raw);
        if (fixed === raw) return;
        result += source.slice(cursor, start) + fixed;
        cursor = end;
      }
    });
    if (cursor) return this.parse(result + source.slice(cursor)) as Root;
  };
};

const defaultPlugins = [remarkGfm];
const highlightPlugins = [rehypeHighlight];
const noHighlightPlugins: [] = [];
const noImages = ['img'];

const MarkdownContent: React.FC<MarkdownContentProps> = React.memo(({ content, deferHighlight, hideImages, remarkPlugins = defaultPlugins }) => (
  <div className="markdown-container" style={{ userSelect: 'text', cursor: 'text' }}>
    <ReactMarkdown
      remarkPlugins={[tableCodePipes, ...remarkPlugins]}
      rehypePlugins={deferHighlight ? noHighlightPlugins : highlightPlugins}
      disallowedElements={hideImages ? noImages : undefined}
      components={markdownComponents}
    >
      {content}
    </ReactMarkdown>
  </div>
));

export default MarkdownContent;
