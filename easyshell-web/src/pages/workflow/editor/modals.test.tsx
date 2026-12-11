import { describe, it, expect, vi, beforeAll, afterEach } from 'vitest';
import { render, screen, fireEvent, cleanup, waitFor } from '@testing-library/react';
import { message } from 'antd';
import i18next from 'i18next';
import { initReactI18next } from 'react-i18next';
import zhCN from '../../../i18n/locales/zh-CN.json';
import enUS from '../../../i18n/locales/en-US.json';
import { TriggerModal, EdgeEditModal } from './modals';
import type { WorkflowDefinition, WorkflowNode } from '../types';

/**
 * Guard against the run dialog doing nothing for workflows without input variables.
 * Previously validateFields rejection escaped, the Ant Design Form only mounted
 * when variables existed, and the unnamed idempotency key input showed a required
 * marker without participating in validation.
 *
 * Use a dedicated en-US i18n instance without localStorage or navigator. Assert
 * the visible English labels and keep the new keys present in both locale bundles.
 */
i18next.use(initReactI18next).init({
  resources: {
    'zh-CN': { translation: zhCN },
    'en-US': { translation: enUS },
  },
  lng: 'en-US',
  fallbackLng: 'en-US',
  interpolation: { escapeValue: false },
});

/** Stub matchMedia. Ant Design Modal/Form subscribes to breakpoints, and jsdom does not provide it. */
beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: (query: string) => ({
      matches: false,
      media: query,
      onchange: null,
      addListener: () => {},
      removeListener: () => {},
      addEventListener: () => {},
      removeEventListener: () => {},
      dispatchEvent: () => false,
    }),
  });
  if (!('ResizeObserver' in window)) {
    (window as unknown as { ResizeObserver: unknown }).ResizeObserver = class {
      observe() {}
      unobserve() {}
      disconnect() {}
    };
  }
});

/**
 * Clean up explicitly because Testing Library does not auto-unmount in this setup.
 *
 * cleanup() removes DOM without draining React's scheduler. A pending state
 * update can leave a setImmediate callback for performWorkUntilDeadline queued.
 * If it runs after jsdom teardown, Vitest reports "ReferenceError: window is
 * not defined" even when every assertion passed. Let one macrotask run while
 * the environment is still alive so pending scheduler callbacks can finish.
 */
afterEach(async () => {
  cleanup();
  await new Promise((resolve) => setTimeout(resolve, 0));
});

const emptyDefinition: WorkflowDefinition = {
  schemaVersion: 1,
  defaultOnUpstreamFailure: 'skip',
  onRejection: 'abort',
  variables: {},
  nodes: [],
  edges: [],
};

const definitionWithRequiredVariable: WorkflowDefinition = {
  ...emptyDefinition,
  variables: {
    target: { type: 'string', required: true, description: 'deploy target' },
  },
};

const definitionWithOptionalVariable: WorkflowDefinition = {
  ...emptyDefinition,
  variables: {
    target: { type: 'string', required: false, default: 'staging' },
  },
};

const definitionWithOptions: WorkflowDefinition = {
  ...emptyDefinition,
  variables: {
    env: { type: 'string', label: 'Environment', required: true, options: ['prod', 'staging'] },
  },
};

const renderTrigger = (
  definition: WorkflowDefinition,
  onSubmit: (inputs: Record<string, unknown>, idempotencyKey: string) => void | Promise<void>,
) =>
  render(
    <TriggerModal
      open
      definition={definition}
      workflowName="deploy-flow"
      loading={false}
      onCancel={() => {}}
      onSubmit={onSubmit}
    />,
  );

const clickOk = () => fireEvent.click(screen.getByRole('button', { name: 'Trigger' }));

/**
 * Ant Design uses the Form.Item name as the input ID, so the idempotency input
 * has ID __idem. The icon-only refresh button is the .ant-btn inside Compact.
 */
const idempotencyInput = () =>
  document.querySelector<HTMLInputElement>('input[id="__idem"]')!;

const refreshButton = () =>
  document.querySelector<HTMLButtonElement>('.ant-space-compact .ant-btn')!;

describe('TriggerModal', () => {
  it.each([new Error('Network Error'), { response: { status: 503 } }])(
    'shows an unknown outcome and keeps the original key after a rejected submission (%s)',
    async (failure) => {
      const warning = vi.spyOn(message, 'warning').mockImplementation(message.info);
      try {
        const onSubmit = vi.fn().mockRejectedValueOnce(failure).mockResolvedValueOnce(undefined);
        renderTrigger(emptyDefinition, onSubmit);
        const key = idempotencyInput().value;
        expect(key).not.toBe('');
        clickOk();
        await waitFor(() => expect(warning).toHaveBeenCalledWith(enUS.workflow.trigger.outcomeUnknown));
        expect(idempotencyInput().value).toBe(key);
        clickOk();
        await waitFor(() => expect(onSubmit.mock.calls).toEqual([[{}, key], [{}, key]]));
      } finally {
        warning.mockRestore();
      }
    },
  );

  it('无入参变量时点"触发"直接放行：onSubmit 收到空 inputs 与一把幂等键', async () => {
    const onSubmit = vi.fn();
    renderTrigger(emptyDefinition, onSubmit);

    clickOk();

    await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
    const [inputs, key] = onSubmit.mock.calls[0];
    expect(inputs).toEqual({});
    expect(key).toMatch(/\S/);
  });

  it('无入参变量时也不会留下 unhandled rejection（原 .then() 无 .catch() 的回归）', async () => {
    const rejections: PromiseRejectionEvent[] = [];
    const onUnhandled = (event: PromiseRejectionEvent) => {
      rejections.push(event);
      event.preventDefault();
    };
    window.addEventListener('unhandledrejection', onUnhandled);

    try {
      const onSubmit = vi.fn();
      renderTrigger(emptyDefinition, onSubmit);
      clickOk();
      await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
      // Drain microtasks before checking for unhandledrejection at the end of the event-loop turn.
      await new Promise((resolve) => setTimeout(resolve, 0));
    } finally {
      window.removeEventListener('unhandledrejection', onUnhandled);
    }

    expect(rejections).toEqual([]);
  });

  it('必填变量未填时点"触发"：不提交，且给出可见的错误提示', async () => {
    const errorSpy = vi.spyOn(message, 'error');
    const onSubmit = vi.fn();
    renderTrigger(definitionWithRequiredVariable, onSubmit);

    clickOk();

    // Wait for validation to finish: the form must not submit and message.error must show feedback.
    // The mock observes calls without changing rendering. The toast and spy assertions both check the feedback.
    await waitFor(() => expect(errorSpy).toHaveBeenCalled());
    expect(onSubmit).not.toHaveBeenCalled();
    expect(errorSpy.mock.calls[0][0]).toBe('Please fix the form errors and try again');
    await waitFor(() =>
      expect(document.body.textContent).toContain('Please fix the form errors and try again'),
    );
    errorSpy.mockRestore();
  });

  it('幂等键被清空时点"触发"：不提交，且报错（原红星永不进校验的回归）', async () => {
    const errorSpy = vi.spyOn(message, 'error');
    const onSubmit = vi.fn();
    renderTrigger(emptyDefinition, onSubmit);

    const input = idempotencyInput();
    expect(input).toBeTruthy();
    fireEvent.change(input, { target: { value: '' } });
    clickOk();

    await waitFor(() => expect(errorSpy).toHaveBeenCalled());
    expect(onSubmit).not.toHaveBeenCalled();
    errorSpy.mockRestore();
  });

  it('幂等键的值正确传透给 onSubmit：改输入框 → 第二参数就是新值', async () => {
    const onSubmit = vi.fn();
    renderTrigger(emptyDefinition, onSubmit);

    const input = idempotencyInput();
    fireEvent.change(input, { target: { value: 'my-idem-key-42' } });
    clickOk();

    await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
    expect(onSubmit.mock.calls[0][1]).toBe('my-idem-key-42');
    expect(onSubmit.mock.calls[0][0]).toEqual({});
  });

  it('点刷新按钮换一把新幂等键，随后提交传透的是新值', async () => {
    const onSubmit = vi.fn();
    renderTrigger(emptyDefinition, onSubmit);

    const input = idempotencyInput();
    const before = input.value;
    expect(before).toMatch(/\S/);

    fireEvent.click(refreshButton());
    await waitFor(() => expect(input.value).not.toBe(before));

    clickOk();
    await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
    expect(onSubmit.mock.calls[0][1]).toBe(input.value);
    expect(onSubmit.mock.calls[0][1]).not.toBe(before);
  });

  it('变量值一起传透：onSubmit 的 inputs 带上填了的入参', async () => {
    const onSubmit = vi.fn();
    renderTrigger(definitionWithOptionalVariable, onSubmit);

    // Select the variable input by its label association because the dialog also has an idempotency input.
    const variableInput = document.querySelector<HTMLInputElement>('input[id="target"]')!;
    fireEvent.change(variableInput, { target: { value: 'prod-cluster' } });
    clickOk();

    await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
    expect(onSubmit.mock.calls[0][0]).toEqual({ target: 'prod-cluster' });
  });

  it('展示 label（缺省回落 name），有 options 的 string 渲染 Select 并提交选项值', async () => {
    const onSubmit = vi.fn();
    renderTrigger(definitionWithOptions, onSubmit);

    expect(screen.getByText('Environment')).toBeTruthy();
    expect(screen.getByText('env')).toBeTruthy();

    const select = document.querySelector('#env')?.closest('.ant-select') as HTMLElement;
    expect(select).toBeTruthy();
    fireEvent.mouseDown(select);
    fireEvent.click(screen.getByTitle('prod'));

    clickOk();
    await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
    expect(onSubmit.mock.calls[0][0]).toEqual({ env: 'prod' });
  });
});

/* EdgeEditModal: sourceHandle controls condition branches. */

const edgeNode = (key: string, type: WorkflowNode['type']): WorkflowNode => ({
  key,
  type,
  name: key,
  position: { x: 0, y: 0 },
  config: {},
});

describe('EdgeEditModal', () => {
  it('condition 来源：隐藏表达式输入，展示 IF/ELSE 分支，并在保存时清掉旧 condition', () => {
    const onSave = vi.fn();
    render(
      <EdgeEditModal
        open
        edge={{ id: 'cond:false->end', from: 'cond', to: 'end', sourceHandle: 'false', condition: 'legacy expr' }}
        nodes={[edgeNode('cond', 'condition'), edgeNode('end', 'end')]}
        onCancel={() => {}}
        onSave={onSave}
      />
    );

    expect(screen.getByText('IF / ELSE is gated by the outgoing handle')).toBeTruthy();
    expect(screen.getByText('ELSE')).toBeTruthy();
    expect(screen.getByText('false')).toBeTruthy();
    expect(screen.queryByLabelText('Condition (empty = always true)')).toBeNull();

    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    expect(onSave).toHaveBeenCalledWith('cond:false->end', { condition: undefined, onUpstreamFailure: 'skip' });
  });

  it('普通来源：继续保留 condition 表达式编辑', async () => {
    const onSave = vi.fn();
    render(
      <EdgeEditModal
        open
        edge={{ id: 'n1:out->end', from: 'n1', to: 'end', sourceHandle: 'out' }}
        nodes={[edgeNode('n1', 'script-exec'), edgeNode('end', 'end')]}
        onCancel={() => {}}
        onSave={onSave}
      />
    );

    const input = screen.getByLabelText('Condition (empty = always true)') as HTMLInputElement;
    fireEvent.change(input, { target: { value: 'nodes.n1.output.count > 0' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(onSave).toHaveBeenCalled());
    expect(onSave.mock.calls[0][1].condition).toBe('nodes.n1.output.count > 0');
  });

  it('classifier 来源：隐藏表达式、展示 class 分支并清掉旧 condition', () => {
    const onSave = vi.fn();
    const classifier: WorkflowNode = {
      ...edgeNode('pick', 'classifier'),
      config: { classes: [{ name: 'disk' }, { name: 'network' }] },
    };
    render(
      <EdgeEditModal
        open
        edge={{ id: 'pick:disk->end', from: 'pick', to: 'end', sourceHandle: 'disk', condition: 'legacy' }}
        nodes={[classifier, edgeNode('end', 'end')]}
        onCancel={() => {}}
        onSave={onSave}
      />
    );

    expect(screen.getByText('Routing is determined by the outgoing handle')).toBeTruthy();
    expect(screen.getAllByText('disk').length).toBeGreaterThan(0);
    expect(screen.queryByLabelText('Condition (empty = always true)')).toBeNull();

    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    expect(onSave).toHaveBeenCalledWith('pick:disk->end', {
      condition: undefined,
      onUpstreamFailure: 'skip',
    });
  });
});
