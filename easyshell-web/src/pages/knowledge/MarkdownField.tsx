import { useLayoutEffect, useMemo, useRef, type ReactNode, type RefObject } from 'react';
import { Button, Tooltip } from 'antd';
import {
  BoldOutlined, CodeOutlined, FolderOpenOutlined, ItalicOutlined, LinkOutlined,
  UnorderedListOutlined,
} from '@ant-design/icons';
import CodeMirror, { EditorView, keymap, type Extension, type ReactCodeMirrorRef, type ViewUpdate } from '@uiw/react-codemirror';
import { markdown, markdownLanguage } from '@codemirror/lang-markdown';
import { useTranslation } from 'react-i18next';
import { useTheme } from '../../contexts/themeContext';
import { useDocumentLabels } from './documentTools';

const tools = {
  heading: <strong>H₂</strong>, bold: <BoldOutlined />, italic: <ItalicOutlined />,
  list: <UnorderedListOutlined />, quote: <strong className="knowledge-quote">“</strong>, code: <CodeOutlined />, link: <LinkOutlined />,
};
type Tool = keyof typeof tools;
const prefixes = { heading: '## ', list: '- ', quote: '> ' };
const wrappers = { bold: ['**', '**'], italic: ['_', '_'], link: ['[', '](https://)'], code: ['```\n', '\n```'] };

function format(view: EditorView, tool: Tool) {
  if (view.state.readOnly) return false;
  const { doc, selection } = view.state;
  let { from, to } = selection.main;
  let insert: string;
  let anchor: number;
  let head: number;
  if (tool === 'heading' || tool === 'list' || tool === 'quote') {
    const prefix = prefixes[tool];
    const first = doc.lineAt(from);
    const last = doc.lineAt(Math.max(from, to - 1));
    const lines = doc.sliceString(first.from, last.to).split('\n');
    const remove = lines.every(line => line.startsWith(prefix));
    insert = lines.map(line => remove ? line.slice(prefix.length) : prefix + line).join('\n');
    const shift = remove ? -prefix.length : prefix.length;
    anchor = Math.max(first.from, from + shift);
    head = from === to ? anchor : first.from + insert.length;
    from = first.from;
    to = last.to;
  } else {
    let [left, right] = wrappers[tool];
    const text = doc.sliceString(from, to);
    if (tool === 'code') {
      if (doc.lineAt(from).from !== from) left = '\n' + left;
      if (doc.lineAt(to).to !== to) right += '\n';
    }
    const unwrap = (tool === 'bold' || tool === 'italic') && from >= left.length
      && doc.sliceString(from - left.length, from) === left && doc.sliceString(to, to + right.length) === right;
    if (unwrap) {
      from -= left.length;
      to += right.length;
      left = right = '';
    }
    insert = left + text + right;
    anchor = from + left.length;
    head = anchor + text.length;
    if (tool === 'link' && text) {
      anchor = head + 2;
      head = from + insert.length - 1;
    }
  }
  view.dispatch({ changes: { from, to, insert }, selection: { anchor, head }, scrollIntoView: true, userEvent: 'input' });
  view.focus();
  return true;
}

const setup = {
  lineNumbers: false, foldGutter: false, highlightActiveLine: false, highlightActiveLineGutter: false,
  autocompletion: false, highlightSelectionMatches: false, closeBrackets: false,
};
const language = markdown({ base: markdownLanguage });
const shortcuts = keymap.of([
  { key: 'Mod-b', run: view => format(view, 'bold') },
  { key: 'Mod-i', run: view => format(view, 'italic') },
  { key: 'Mod-k', run: view => format(view, 'link') },
]);

type EditorRef = RefObject<ReactCodeMirrorRef | null>;

export function MarkdownToolbar({ label, editor }: { label: string; editor: EditorRef }) {
  const labels = useDocumentLabels();
  return <div className="knowledge-format" role="group" aria-label={label}>
    {(Object.keys(tools) as Tool[]).map(tool =>
      <Tooltip key={tool} title={labels[tool]}>
        <Button type="text" aria-label={labels[tool]} icon={tools[tool]}
          onMouseDown={event => event.preventDefault()}
          onClick={() => { if (editor.current?.view) format(editor.current.view, tool); }} />
      </Tooltip>)}
  </div>;
}

interface SourceProps {
  value?: string;
  onChange?: (value: string) => void;
  label: string;
  disabled: boolean;
}

// CodeMirror uses LF offsets. Apply edits to the original text so mixed endings survive as well.
function preserveEndings(original: string, text: string, update: ViewUpdate) {
  if (!original.includes('\r')) return text;
  const separator = original.match(/\r\n?|\n/)![0];
  let extra = 0;
  let next = original.indexOf('\r\n');
  function offset(position: number) {
    while (next >= 0 && next < position + extra) {
      extra++;
      next = original.indexOf('\r\n', next + 2);
    }
    return position + extra;
  }
  let result = '';
  let cursor = 0;
  update.changes.iterChanges((from, to, _start, _end, inserted) => {
    result += original.slice(cursor, offset(from)) + inserted.sliceString(0, inserted.length, separator);
    cursor = offset(to);
  });
  return result + original.slice(cursor);
}

const codeSetup = { autocompletion: false, foldGutter: false, highlightActiveLine: false, highlightActiveLineGutter: false };

export function SourceEditor({ value = '', onChange, label, disabled, editor, syntax, placeholder, required = true }: SourceProps & {
  editor: EditorRef; syntax?: Extension; placeholder?: string; required?: boolean;
}) {
  const { isDark } = useTheme();
  const original = useRef(value);
  useLayoutEffect(() => { original.current = value; }, [value]);
  const extensions = useMemo(() => [
    syntax ?? [language, shortcuts], EditorView.lineWrapping,
    EditorView.contentAttributes.of({ 'aria-label': label, 'aria-required': String(required),
      'aria-readonly': String(disabled), tabindex: '0' }),
  ], [label, syntax, required, disabled]);
  return <div className="knowledge-source" onPasteCapture={event => {
    const state = editor.current?.view?.state;
    if (!state || disabled || state.selection.main.from !== 0 || state.selection.main.to !== state.doc.length) return;
    const text = event.clipboardData.getData('text/plain');
    if (!text.includes('\r')) return;
    event.preventDefault();
    onChange?.(text);
  }}>
    <CodeMirror ref={editor} theme={isDark ? 'dark' : 'light'} height="100%" basicSetup={syntax ? codeSetup : setup}
      placeholder={placeholder} indentWithTab={false} extensions={extensions}
      editable={!disabled} readOnly={disabled} value={value.replace(/\r\n?/g, '\n')}
      onChange={(text, update) => {
        original.current = preserveEndings(original.current, text, update);
        onChange?.(original.current);
      }} />
  </div>;
}

interface Props extends SourceProps {
  onFile?: (file: File) => void;
  tabs: ReactNode;
  children: ReactNode;
}

export default function MarkdownField({ value = '', onChange, label, disabled, onFile, tabs, children }: Props) {
  const { t } = useTranslation();
  const labels = useDocumentLabels();
  const editor = useRef<ReactCodeMirrorRef>(null);
  const input = useRef<HTMLInputElement>(null);
  return <div className="knowledge-editor-grid">
    <div className="knowledge-editor-bar">
      <strong>{label}</strong>
      <MarkdownToolbar label={label} editor={editor} />
      {onFile && <>
        <input type="file" style={{ display: 'none' }} ref={input} disabled={disabled}
          accept=".md,.txt,.markdown,text/plain,text/markdown" onChange={event => {
            const file = event.target.files?.[0];
            event.target.value = '';
            if (file) onFile(file);
          }} />
        <Button type="text" icon={<FolderOpenOutlined aria-hidden />} onClick={() => input.current?.click()}>
          {labels.file}
        </Button>
      </>}
    </div>
    <div className="knowledge-preview-tabs">{tabs}</div>
    <SourceEditor editor={editor} value={value} onChange={onChange} label={label} disabled={disabled}
      placeholder={t('knowledge.markdownHint')} />
    <div className="knowledge-result">{children}</div>
  </div>;
}
