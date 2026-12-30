import { cleanup, render } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import MarkdownContent from './MarkdownContent';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
afterEach(cleanup);

it('keeps shell operators in the original table cell and renders all subsequent cells while streaming and settled', () => {
  const script = 'systemctl is-active docker 2>/dev/null || echo 0 | head -1';
  const content = [
    '| Key | Value | Status |',
    '| --- | :--- | ---: |',
    `| probe | **shell**: \`${script}\` | done |`,
    '| other | ``a ` b || c`` and `d | e` | [link](javascript:alert) ![img](https://example.org/tracker) |',
  ].join('\n');
  const view = render(<MarkdownContent content={content} hideImages deferHighlight />);
  const check = () => {
    const cells = view.container.querySelectorAll('td');
    expect(cells).toHaveLength(6);
    expect(cells[1].querySelector('strong')?.textContent).toBe('shell');
    expect(cells[1].querySelector('code')?.textContent).toBe(script);
    expect(cells[2].textContent).toBe('done');
    expect(Array.from(cells[4].querySelectorAll('code'), node => node.textContent)).toEqual(['a ` b || c', 'd | e']);
    expect(cells[5].querySelector('a')?.getAttribute('href')).toBe('');
    expect(view.container.querySelector('img')).toBeNull();
  };
  check();
  view.rerender(<MarkdownContent content={content} hideImages />);
  check();
});

it('recovers a code span in a header without double-escaping existing GFM escapes or changing other Markdown', () => {
  const content = [
    'Text `x || y`',
    '',
    'Key | `a | b`',
    ':-- | --:',
    'a\\|b | `x \\|\\| y`',
    'b | `first || second`',
    '',
    '```sh',
    'Key | Value',
    '--- | ---',
    'a | `leave || intact`',
    '```',
  ].join('\r\n');
  const { container } = render(<MarkdownContent content={content} />);
  expect(container.querySelector('p code')?.textContent).toBe('x || y');
  expect(container.querySelector('th code')?.textContent).toBe('a | b');
  expect(Array.from(container.querySelectorAll('td'), cell => cell.textContent)).toEqual(['a|b', 'x || y', 'b', 'first || second']);
  expect(container.querySelector('pre code')?.textContent).toContain('a | `leave || intact`');
});

it('recovers a quoted table with an unescaped pipe in a header code span', () => {
  const { container } = render(<MarkdownContent content={[
    '> | Name | `a | b` |',
    '> | --- | --- |',
    '> | Check | OK |',
  ].join('\n')} />);
  expect(container.querySelector('blockquote th code')?.textContent).toBe('a | b');
  expect(Array.from(container.querySelectorAll('blockquote td'), cell => cell.textContent)).toEqual(['Check', 'OK']);
});

it('keeps nested quote boundaries, link filtering and adjacent text when repairing a header', () => {
  const { container } = render(<MarkdownContent hideImages content={[
    'Before `x | y`',
    '',
    '> > | Name | `a || b` |',
    '>> | :--- | ---: |',
    '> > | `x | y` | [link](javascript:alert) ![img](https://example.org/tracker) |',
    'After `c | d`',
  ].join('\r\n')} />);
  const table = container.querySelector('blockquote > blockquote table');
  expect(table?.querySelector('th code')?.textContent).toBe('a || b');
  expect(table?.querySelector('td code')?.textContent).toBe('x | y');
  expect(table?.querySelector('a')?.getAttribute('href')).toBe('');
  expect(container.querySelector('img')).toBeNull();
  expect(Array.from(container.querySelectorAll('.markdown-container > p'), p => p.textContent))
    .toEqual(['Before x | y', 'After c | d']);
});

it('preserves ordinary delimiters, escaped backticks, incomplete spans and nested tables', () => {
  const { container } = render(<MarkdownContent content={[
    '> | Name | Value |',
    '> | -- | -- |',
    '> | `one` | `two` |',
    '> | \\`literal | other\\` |',
    '> | `open | remaining |',
    '> | `a || b` | final |',
  ].join('\n')} />);
  expect(Array.from(container.querySelectorAll('blockquote td'), cell => cell.textContent)).toEqual([
    'one', 'two', '`literal', 'other`', '`open', 'remaining', 'a || b', 'final',
  ]);
});

it('keeps the code block and copy control while streaming and applies syntax highlighting when settled', () => {
  const source = '```js\nconst count = 1;\n';
  const expectedCode = 'const count = 1;\n';
  const view = render(<MarkdownContent content={source} deferHighlight />);
  const live = view.container.querySelector('pre code')!;
  expect(live.textContent).toBe(expectedCode);
  expect(live.querySelector('.hljs-keyword')).toBeNull();
  expect(view.getByTitle('markdown.copyCode')).toBeTruthy();

  view.rerender(<MarkdownContent content={source + '```'} />);
  const settled = view.container.querySelector('pre code')!;
  expect(settled.textContent).toBe(expectedCode);
  expect(settled.querySelector('.hljs-keyword')?.textContent).toBe('const');
  expect(view.getByTitle('markdown.copyCode')).toBeTruthy();
});
