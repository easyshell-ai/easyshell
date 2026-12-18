import { useEffect, useEffectEvent, useLayoutEffect, useRef, useImperativeHandle, forwardRef, useCallback, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { message } from 'antd';
import { Terminal } from '@xterm/xterm';
import { FitAddon } from '@xterm/addon-fit';
import { WebLinksAddon } from '@xterm/addon-web-links';
import { SearchAddon } from '@xterm/addon-search';
import '@xterm/xterm/css/xterm.css';
import { useReconnectingWebSocket } from '../../../hooks/useReconnectingWebSocket';
import { buildTerminalWsUrl } from '../../../utils/ws';
import type { ConnectionStatus } from '../types';
import { terminalTheme } from '../types';

interface TerminalInstanceProps {
  tabId: string;
  agentId: string;
  isActive: boolean;
  onStatusChange: (tabId: string, status: ConnectionStatus) => void;
  /** A reviewed script pasted after the PTY is ready. It is never followed by Enter. */
  initialDraft?: string;
}

export interface TerminalInstanceRef {
  searchAddon: SearchAddon | null;
  copySelection: () => void;
  pasteFromClipboard: () => void;
  focus: () => void;
}

const TerminalSession = forwardRef<TerminalInstanceRef, TerminalInstanceProps>(
  ({ tabId, agentId, isActive, onStatusChange, initialDraft }, ref) => {
    const { t } = useTranslation();
    const containerRef = useRef<HTMLDivElement>(null);
    const termRef = useRef<Terminal | null>(null);
    const fitAddonRef = useRef<FitAddon | null>(null);
    const searchAddonRef = useRef<SearchAddon | null>(null);
    const [status, setStatus] = useState<ConnectionStatus>('connecting');
    const ended = useRef(false);
    const clipboardRequest = useRef<symbol | null>(null);
    const draftPastedRef = useRef(false);

    const copySelection = useCallback(() => {
      if (termRef.current) {
        const selection = termRef.current.getSelection();
        if (selection) {
          navigator.clipboard.writeText(selection).catch(() => {
            if (termRef.current) message.error(t('common.copyFailed'));
          });
        }
      }
    }, [t]);

    const announceConnecting = useEffectEvent((term: Terminal) => {
      onStatusChange(tabId, 'connecting');
      term.writeln('\x1b[36m' + t('terminal.system') + '\x1b[0m ' + t('terminal.connectingHost'));
    });

    const finishReady = useEffectEvent((term: Terminal) => {
      if (term !== termRef.current || ended.current) return;
      fitAddonRef.current?.fit();
      send(JSON.stringify({ type: 'resize', cols: term.cols, rows: term.rows }));
      if (initialDraft && !draftPastedRef.current) {
        draftPastedRef.current = true;
        term.paste(initialDraft);
        if (isActive) term.focus();
      }
    });

    const disconnect = (error: boolean) => {
      const term = termRef.current;
      if (!term || ended.current) return;
      ended.current = true;
      setStatus('disconnected');
      onStatusChange(tabId, 'disconnected');
      const color = error ? '\x1b[31m' : '\x1b[33m';
      term.writeln(`\r\n${color}${t('terminal.system')}\x1b[0m ${error ? t('terminal.connectionError') : t('terminal.disconnectedRefresh')}`);
    };

    // Disable visibility-driven connection attempts as well as retries after losing the PTY.
    const { send } = useReconnectingWebSocket(
      (ticket) => buildTerminalWsUrl(agentId, ticket, window.location),
      {
        enabled: !!agentId && status !== 'disconnected',
        connectKey: agentId,
        autoReconnect: false,
        onOpen: () => {
          if (!ended.current) termRef.current?.writeln('\x1b[36m' + t('terminal.system') + '\x1b[0m ' + t('terminal.wsConnected'));
        },
        onMessage: (event: MessageEvent) => {
          const term = termRef.current;
          if (!term || ended.current) return;
          try {
            const msg = JSON.parse(event.data as string) as { type: string; data?: string };
            switch (msg.type) {
              case 'terminal_ready':
                setStatus('connected');
                onStatusChange(tabId, 'connected');
                break;
              case 'output':
                if (msg.data) term.write(msg.data);
                break;
              case 'error':
              case 'terminal_error':
                term.writeln(`\x1b[31m[${t('terminal.error')}]\x1b[0m ${msg.data || t('terminal.unknownError')}`);
                break;
            }
          } catch {
            term.write(event.data as string);
          }
        },
        onClose: () => disconnect(false),
        onError: () => disconnect(true),
      },
    );

    const pasteFromClipboard = useCallback(() => {
      if (!isActive || !termRef.current || ended.current) return;
      const request = Symbol();
      clipboardRequest.current = request;
      navigator.clipboard.readText().then((text) => {
        if (request === clipboardRequest.current && !ended.current) send(JSON.stringify({ type: 'input', data: text }));
      }).catch(() => {
        if (request === clipboardRequest.current && !ended.current) message.error(t('common.pasteUnavailable'));
      });
    }, [isActive, send, t]);

    const sendTerminalEvent = useEffectEvent((term: Terminal, event: object) => {
      if (term === termRef.current && !ended.current) send(JSON.stringify(event));
    });

    useImperativeHandle(ref, () => ({
      get searchAddon() { return searchAddonRef.current; },
      copySelection,
      pasteFromClipboard,
      focus: () => termRef.current?.focus(),
    }), [copySelection, pasteFromClipboard]);

    useLayoutEffect(() => {
      if (!containerRef.current || !agentId) return;

      const term = new Terminal({
        cursorBlink: true,
        fontSize: 14,
        fontFamily: "'JetBrains Mono', 'Fira Code', 'Cascadia Code', Menlo, Monaco, monospace",
        theme: terminalTheme,
        allowProposedApi: true,
        scrollback: 5000,
        convertEol: true,
      });

      const fitAddon = new FitAddon();
      const webLinksAddon = new WebLinksAddon();
      const searchAddon = new SearchAddon();

      term.loadAddon(fitAddon);
      term.loadAddon(webLinksAddon);
      term.loadAddon(searchAddon);
      term.open(containerRef.current);

      termRef.current = term;
      fitAddonRef.current = fitAddon;
      searchAddonRef.current = searchAddon;

      announceConnecting(term);

      const inputDisposable = term.onData((data: string) => {
        sendTerminalEvent(term, { type: 'input', data });
      });

      const resizeDisposable = term.onResize(({ cols, rows }: { cols: number; rows: number }) => {
        sendTerminalEvent(term, { type: 'resize', cols, rows });
      });

      const observer = new ResizeObserver(() => {
        if (termRef.current === term) fitAddon.fit();
      });
      observer.observe(containerRef.current);

      return () => {
        observer.disconnect();
        inputDisposable.dispose();
        resizeDisposable.dispose();
        term.dispose();
        termRef.current = null;
        fitAddonRef.current = null;
        searchAddonRef.current = null;
      };
    }, [agentId]);

    useEffect(() => {
      const term = termRef.current;
      if (status !== 'connected' || !term) return;
      const timer = window.setTimeout(() => finishReady(term), 200);
      return () => window.clearTimeout(timer);
    }, [status]);

    // Refit when tab becomes active
    useLayoutEffect(() => {
      if (isActive) {
        fitAddonRef.current?.fit();
        termRef.current?.focus();
      }
      return () => { clipboardRequest.current = null; };
    }, [isActive]);

    return (
      <div
        ref={containerRef}
        style={{
          width: '100%',
          height: '100%',
          padding: 8,
          display: isActive ? 'block' : 'none',
        }}
      />
    );
  }
);

TerminalSession.displayName = 'TerminalSession';

const TerminalInstance = forwardRef<TerminalInstanceRef, TerminalInstanceProps>((props, ref) => (
  <TerminalSession key={JSON.stringify([props.agentId, props.tabId])} {...props} ref={ref} />
));
TerminalInstance.displayName = 'TerminalInstance';

export default TerminalInstance;
