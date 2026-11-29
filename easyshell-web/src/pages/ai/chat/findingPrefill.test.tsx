import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, renderHook } from '@testing-library/react';
import { parseFindingReference, useFindingPrefill } from './findingPrefill';

const antd = vi.hoisted(() => ({ info: vi.fn() }));
vi.mock('antd', () => ({ message: antd }));
vi.mock('react-i18next', () => ({
  useTranslation: () => ({
    t: (key: string, options?: { id?: number; title?: string }) =>
      options === undefined ? key : `${key}:${options.id ?? ''}:${options.title ?? ''}`,
  }),
}));

beforeEach(() => {
  antd.info.mockReset();
});
afterEach(cleanup);

function mount(search: string, initialDraft = '') {
  const setInputValue = vi.fn();
  const view = renderHook(
    (props: { search: string; inputValue: string; setInputValue: (value: string) => void }) => useFindingPrefill(props),
    { initialProps: { search, inputValue: initialDraft, setInputValue } },
  );
  return { ...view, setInputValue };
}

describe('parseFindingReference', () => {
  it('accepts a positive id and decodes the title', () => {
    expect(parseFindingReference('?finding=7&findingTitle=Exposed%20SSH%20root')).toEqual({
      id: 7,
      title: 'Exposed SSH root',
    });
    expect(parseFindingReference('?finding=9')).toEqual({ id: 9, title: '' });
  });

  it.each(['', '?finding=', '?finding=0', '?finding=-1', '?finding=1.5', '?finding=abc', '?finding=01'])(
    'ignores invalid or missing ids: %s',
    (search) => {
      expect(parseFindingReference(search)).toBeNull();
    },
  );
});

describe('useFindingPrefill', () => {
  it('prefills the localized finding reference without sending', () => {
    const { setInputValue } = mount('?finding=7&findingTitle=Exposed%20SSH%20root');

    expect(setInputValue).toHaveBeenCalledExactlyOnceWith(
      'workspace.findingPrefill:7:Exposed SSH root',
    );
    expect(antd.info).not.toHaveBeenCalled();
  });

  it('uses a no-title hint when the title is absent', () => {
    const { setInputValue } = mount('?finding=9');
    expect(setInputValue).toHaveBeenCalledExactlyOnceWith('workspace.findingPrefillNoTitle:9:');
  });

  it('keeps an existing user draft and only explains once', () => {
    const { rerender, setInputValue } = mount('?finding=7&findingTitle=Exposed%20SSH', 'my draft');

    expect(setInputValue).not.toHaveBeenCalled();
    expect(antd.info).toHaveBeenCalledExactlyOnceWith('workspace.findingDraftKept:7:');

    rerender({ search: '?finding=7&findingTitle=Exposed%20SSH', inputValue: 'my draft', setInputValue });
    rerender({ search: '?finding=7&findingTitle=Exposed%20SSH', inputValue: 'my draft edited', setInputValue });
    expect(antd.info).toHaveBeenCalledTimes(1);
    expect(setInputValue).not.toHaveBeenCalled();
  });

  it('prefills a finding id only once across re-renders and draft updates', () => {
    const { rerender, setInputValue } = mount('?finding=7&findingTitle=Exposed%20SSH');

    rerender({
      search: '?finding=7&findingTitle=Exposed%20SSH',
      inputValue: 'workspace.findingPrefill:7:Exposed SSH',
      setInputValue,
    });
    rerender({ search: '?finding=7&findingTitle=Exposed%20SSH', inputValue: '', setInputValue });

    expect(setInputValue).toHaveBeenCalledTimes(1);
  });

  it.each(['', '?finding=abc', '?finding=0'])('ignores an invalid finding query: %s', (search) => {
    const { setInputValue } = mount(search);
    expect(setInputValue).not.toHaveBeenCalled();
    expect(antd.info).not.toHaveBeenCalled();
  });
});
