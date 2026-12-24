import { useLayoutEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Input, Modal, Popconfirm, Tooltip, Typography } from 'antd';
import {
  CodeOutlined, DeleteOutlined, DownOutlined, EditOutlined, EyeOutlined, FileAddOutlined, FileMarkdownOutlined,
  FileTextOutlined, FolderOpenOutlined, FolderOutlined, LockOutlined, RightOutlined, SafetyCertificateOutlined, UploadOutlined,
} from '@ant-design/icons';
import type { Extension, ReactCodeMirrorRef } from '@uiw/react-codemirror';
import { javascript } from '@codemirror/lang-javascript';
import { python } from '@codemirror/lang-python';
import { StreamLanguage } from '@codemirror/language';
import { shell } from '@codemirror/legacy-modes/mode/shell';
import { json } from '@codemirror/legacy-modes/mode/javascript';
import { yaml } from '@codemirror/legacy-modes/mode/yaml';
import { toml } from '@codemirror/legacy-modes/mode/toml';
import { properties } from '@codemirror/legacy-modes/mode/properties';
import { html, xml } from '@codemirror/legacy-modes/mode/xml';
import { jinja2 } from '@codemirror/legacy-modes/mode/jinja2';
import { useTranslation } from 'react-i18next';
import { MarkdownPreview } from './DocumentEditor';
import { MarkdownToolbar, SourceEditor } from './MarkdownField';
import { useDocumentLabels } from './documentTools';
import { useSkillLabels } from './skillTools';

const body = 'SKILL.md';
const encoder = new TextEncoder();
type Files = Record<string, string>;
type FileAction = { kind: 'add' | 'rename' } | { kind: 'upload'; file: File };

// Syntax highlighting is independent of the server's storage and runtime policies.
function syntaxFor(path: string): Extension | undefined {
  switch (path.split('.').at(-1)?.toLowerCase()) {
    case 'md': case 'markdown': case 'mdx': return undefined;
    case 'py': case 'pyi': return python();
    case 'js': case 'cjs': case 'mjs': case 'jsx': return javascript({ jsx: true });
    case 'ts': case 'tsx': return javascript({ typescript: true, jsx: path.endsWith('.tsx') });
    case 'sh': case 'bash': case 'zsh': return StreamLanguage.define(shell);
    case 'json': case 'jsonc': case 'jsonl': return StreamLanguage.define(json);
    case 'yaml': case 'yml': return StreamLanguage.define(yaml);
    case 'toml': return StreamLanguage.define(toml);
    case 'ini': case 'properties': case 'cfg': case 'conf': return StreamLanguage.define(properties);
    case 'html': case 'htm': return StreamLanguage.define(html);
    case 'xml': return StreamLanguage.define(xml);
    case 'j2': case 'jinja': case 'jinja2': case 'tpl': return StreamLanguage.define(jinja2);
    default: return [];
  }
}

interface Node {
  name: string;
  path: string;
  children?: Map<string, Node>;
}

function fileTree(paths: string[]) {
  const root = new Map<string, Node>();
  for (const path of [body, ...paths]) {
    let parent = root;
    let prefix = '';
    const parts = path.split('/');
    const name = parts.pop()!;
    for (const folder of parts) {
      prefix += `${folder}/`;
      if (!parent.has(prefix)) parent.set(prefix, { name: folder, path: prefix, children: new Map() });
      parent = parent.get(prefix)!.children!;
    }
    parent.set(path, { name, path });
  }
  return root;
}

function FileTree({ paths, active, select }: { paths: string[]; active: string; select: (path: string) => void }) {
  const [collapsed, setCollapsed] = useState<Set<string>>(new Set());
  const tree = useRef<HTMLElement>(null);
  const labels = useSkillLabels();
  useLayoutEffect(() => {
    const container = tree.current;
    if (!container) return;
    const revealSelection = () => {
      const selected = container.querySelector<HTMLElement>('[aria-current]');
      if (!selected) return;
      const { top, bottom } = selected.getBoundingClientRect();
      const bounds = container.getBoundingClientRect();
      if (top < bounds.top) container.scrollTop += top - bounds.top - 4;
      else if (bottom > bounds.bottom) container.scrollTop += bottom - bounds.bottom + 4;
    };
    revealSelection();
    const observer = new ResizeObserver(revealSelection);
    observer.observe(container);
    return () => observer.disconnect();
  }, [active]);
  function render(nodes: Map<string, Node>) {
    return <ul>{Array.from(nodes.values(), ({ path, name, children }) => {
      const open = !collapsed.has(path);
      const icon = children ? <>{open ? <DownOutlined /> : <RightOutlined />}{open ? <FolderOpenOutlined /> : <FolderOutlined />}</>
        : path === body ? <FileMarkdownOutlined /> : <FileTextOutlined />;
      return <li key={path}>
        <button type="button" title={path} aria-label={children ? name : path}
          aria-current={active === path ? 'true' : undefined} aria-expanded={children ? open : undefined}
          onClick={() => {
            if (!children) return select(path);
            const next = new Set(collapsed);
            if (open) next.add(path);
            else next.delete(path);
            setCollapsed(next);
          }}>
          {icon}<span>{name}</span>
        </button>
        {children && open && render(children)}
      </li>;
    })}</ul>;
  }
  return <nav ref={tree} className="skill-tree" aria-label={labels.files}>{render(fileTree(paths))}</nav>;
}

function PathDialog({ action, active, files, onClose, onApply }: {
  action: FileAction; active: string; files: Files; onClose: () => void; onApply: (path: string, text: string) => void;
}) {
  const { t } = useTranslation();
  const labels = useSkillLabels();
  const [input, setInput] = useState(action.kind === 'rename' ? active : action.kind === 'upload' ? action.file.name : '');
  const [reading, setReading] = useState(false);
  const [error, setError] = useState('');
  const path = input.trim();
  const loadingBody = action.kind === 'upload' && path === body;
  const duplicate = !loadingBody && [body, ...Object.keys(files)].some(other =>
    !(action.kind === 'rename' && active === other) && other.toLowerCase() === path.toLowerCase());
  const invalid = path.length > 256 || path && path.split('/').some(part => !part || part === '.' || part === '..' || part.includes('\\'));
  const full = !loadingBody && action.kind !== 'rename' && Object.keys(files).length >= 24;
  const issue = full ? labels.limits : duplicate ? labels.duplicate : invalid ? labels.invalidPath : error;
  const disabled = !path || !!issue || (action.kind === 'rename' && path === active);
  async function apply() {
    if (disabled || reading) return;
    if (action.kind !== 'upload') return onApply(path, action.kind === 'rename' ? files[active] : '');
    if (action.file.size > (loadingBody ? 256_000 : 64_000)) return setError(labels.limits);
    setReading(true);
    try {
      const text = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(await action.file.arrayBuffer());
      onApply(path, text);
    } catch {
      setError(labels.invalidText);
      setReading(false);
    }
  }
  return <Modal open centered className="knowledge-page-modal skill-path-modal" title={labels[action.kind]}
    onCancel={() => !reading && onClose()} onOk={() => void apply()} confirmLoading={reading}
    okText={loadingBody ? labels.replace : t(action.kind === 'rename' ? 'common.save' : 'common.add')}
    okButtonProps={{ disabled }} cancelButtonProps={{ disabled: reading }}>
    <label>{labels.path}
      <Input autoFocus value={input} disabled={reading} status={issue ? 'error' : undefined} aria-invalid={!!issue}
        placeholder="scripts/check.py" spellCheck={false} onPressEnter={event => { event.preventDefault(); void apply(); }}
        onChange={event => { setInput(event.target.value); setError(''); }} />
    </label>
    {issue ? <Alert showIcon type="error" title={issue} /> : loadingBody
      ? <Alert showIcon type="warning" title={labels.replaceHint} />
      : <Typography.Text type="secondary">{labels.pathHint}</Typography.Text>}
  </Modal>;
}

interface Props {
  value?: string;
  files: Files;
  disabled?: boolean;
  extensionId?: string;
  onChange?: (value: string) => void;
  onFilesChange?: (files: Files) => void;
}

export default function SkillPackage({ value = '', files, disabled, extensionId, onChange, onFilesChange }: Props) {
  const { t } = useTranslation();
  const labels = useSkillLabels();
  const documentLabels = useDocumentLabels();
  const editor = useRef<ReactCodeMirrorRef>(null);
  const input = useRef<HTMLInputElement>(null);
  const [active, setActive] = useState(body);
  const [preview, setPreview] = useState(false);
  const [action, setAction] = useState<FileAction>();
  const paths = Object.keys(files).sort();
  const editable = !!onFilesChange;
  const main = active === body;
  const text = main ? value : files[active];
  const label = main ? t('knowledge.skillContent') : active;
  const syntax = useMemo(() => syntaxFor(active), [active]);
  const bytes = useMemo(() => encoder.encode(text).length, [text]);
  const reference = extensionId && active.length <= 240 ? `@skill:${extensionId}${main ? '' : '#' + active}` : null;

  function select(path: string) {
    setActive(path);
    setPreview(false);
  }

  function apply(path: string, content: string) {
    if (path === body) onChange?.(content);
    else {
      const next = { ...files, [path]: content };
      if (action?.kind === 'rename') delete next[active];
      onFilesChange?.(next);
    }
    select(path);
    setAction(undefined);
  }

  function remove() {
    const next = { ...files };
    delete next[active];
    onFilesChange?.(next);
    select(body);
  }

  return <>
    <div className="skill-package">
      <aside>
        <div className="skill-bar">
          <strong title={labels.limits}>{labels.files} <span>{paths.length + 1}</span></strong>
          {editable && <>
            <Tooltip title={labels.add}><Button type="text" aria-label={labels.add} icon={<FileAddOutlined />}
              onClick={() => setAction({ kind: 'add' })} /></Tooltip>
            <input type="file" style={{ display: 'none' }} ref={input} disabled={disabled} onChange={event => {
              const file = event.target.files?.[0];
              event.target.value = '';
              if (file) setAction({ kind: 'upload', file });
            }} />
            <Tooltip title={labels.upload}><Button type="text" aria-label={labels.upload} icon={<UploadOutlined />}
              onClick={() => input.current?.click()} /></Tooltip>
          </>}
        </div>
        <FileTree key={JSON.stringify(paths)} paths={paths} active={active} select={select} />
      </aside>
      <section className="skill-pane">
        <div className="skill-bar">
          <strong className="skill-path" title={active}>{active}</strong>
          {!syntax && editable && !preview && <MarkdownToolbar label={label} editor={editor} />}
          {!syntax && <Button type="text" aria-pressed={preview} icon={preview ? <CodeOutlined aria-hidden /> : <EyeOutlined aria-hidden />}
            onClick={() => setPreview(!preview)}>{preview ? labels.source : t('knowledge.preview')}</Button>}
          {editable && !main && <>
            <Tooltip title={labels.rename}><Button type="text" aria-label={labels.rename} icon={<EditOutlined />}
              onClick={() => setAction({ kind: 'rename' })} /></Tooltip>
            <Popconfirm title={labels.remove} description={<span className="skill-path">{active}</span>}
              onConfirm={remove} okButtonProps={{ danger: true }}
              okText={t('common.delete')}>
              <Button danger type="text" aria-label={t('common.delete')} title={t('common.delete')} icon={<DeleteOutlined />} />
            </Popconfirm>
          </>}
        </div>
        <div className="skill-content" hidden={preview}>
          <SourceEditor key={active} editor={editor} value={text} label={label} syntax={syntax} required={main}
            disabled={!editable || !!disabled} placeholder={main && editable ? documentLabels.skillHint : undefined}
            onChange={editable ? content => main ? onChange?.(content) : onFilesChange({ ...files, [active]: content }) : undefined} />
        </div>
        {preview && <div className="knowledge-result"><MarkdownPreview text={text} /></div>}
        <div className="skill-status">
          {!editable && <span><LockOutlined /> {labels.readOnly}</span>}
          {reference && <Typography.Text code copyable={{ text: reference }}>{reference}</Typography.Text>}
          <span>UTF-8 · {text.includes('\r\n') ? 'CRLF' : text.includes('\r') ? 'CR' : 'LF'} · {bytes.toLocaleString()} B</span>
        </div>
      </section>
    </div>
    <div className="skill-runtime">
      <SafetyCertificateOutlined aria-hidden />
      <span>{labels.runtime}{!main && ` ${labels.resources}`}</span>
    </div>
    {action && <PathDialog action={action} active={active} files={files} onClose={() => setAction(undefined)} onApply={apply} />}
  </>;
}
