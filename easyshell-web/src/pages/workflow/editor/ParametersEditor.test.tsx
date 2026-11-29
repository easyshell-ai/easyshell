import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { useState } from 'react';
import { ParametersEditor } from './NodeConfigFields';
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('./inspector/VariablePicker', () => ({ VariableInput: ({ value, onChange, ariaLabel }: { value: string; onChange: (value: string) => void; ariaLabel: string }) => <input aria-label={ariaLabel} value={value} onChange={event => onChange(event.target.value)} /> }));
afterEach(cleanup);
it('reports trim collisions immediately on loaded controlled values', () => {
  const validity = vi.fn();
  render(<ParametersEditor value={{ alpha: 'one', ' alpha ': 'two' }} onValidityChange={validity} />);
  expect(screen.getByText('workflow.form.duplicateParameter')).toBeTruthy();
  expect(validity).toHaveBeenLastCalledWith(false);
  expect(screen.getAllByRole('textbox', { name: 'workflow.form.parameterValue' })).toHaveLength(2);
});
it('keeps duplicate rows recoverable and validates trimmed names before creating a Record', () => {
  const changed = vi.fn(), validity = vi.fn();
  function Host() {
    const [value, setValue] = useState({ alpha: 'one', beta: 'two' } as Record<string, string>);
    return <ParametersEditor value={value} onChange={next => { changed(next); setValue(next); }} onValidityChange={validity} />;
  }
  render(<Host />);
  const keys = screen.getAllByRole('textbox', { name: 'workflow.form.parameterKey' });
  fireEvent.change(keys[1], { target: { value: ' alpha ' } });
  expect(screen.getByText('workflow.form.duplicateParameter')).toBeTruthy();
  expect(screen.getAllByRole('textbox', { name: 'workflow.form.parameterValue' })).toHaveLength(2);
  expect(changed).not.toHaveBeenCalled();
  expect(validity).toHaveBeenLastCalledWith(false);
  fireEvent.change(keys[1], { target: { value: ' gamma ' } });
  expect(changed).toHaveBeenLastCalledWith({ alpha: 'one', gamma: 'two' });
  expect(validity).toHaveBeenLastCalledWith(true);
});
