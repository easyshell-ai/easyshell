import { cleanup, render } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import MarkdownContent from './MarkdownContent';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
afterEach(cleanup);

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
