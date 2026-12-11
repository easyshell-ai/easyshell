#!/usr/bin/env node
/**
 * One-time WEB-20 extraction.
 *
 * Scans `t('key', { defaultValue: '<Chinese text>' })` and `t('key', '<Chinese text>')`, removes the Chinese
 * fallback, and merges the missing keys into both locale bundles. Missing English values
 * are provided by the reviewed table below; existing translations are never overwritten.
 */
import fs from 'node:fs';
import path from 'node:path';

const ROOT = path.resolve(import.meta.dirname, '..');
const SRC = path.join(ROOT, 'src');
const LOCALES = path.join(SRC, 'i18n', 'locales');
const CJK = /[\u4e00-\u9fff]/;

const EN = {
  'aiConfig.connections.add': 'Add connection',
  'aiConfig.connections.apiKeyPlaceholder': 'Stored encrypted on the server only',
  'aiConfig.connections.archive': 'Archive',
  'aiConfig.connections.archiveConfirm': 'Archive this connection? Switch the default model first.',
  'aiConfig.connections.archived': 'Connection archived',
  'aiConfig.connections.archivedHint': 'Archived connections: {{count}} (historical references kept; no longer used for calls).',
  'aiConfig.connections.archiveFailed': 'Archive failed',
  'aiConfig.connections.chatDefault': 'Chat',
  'aiConfig.connections.clearKey': 'Clear stored credential',
  'aiConfig.connections.created': 'Connection added; syncing models',
  'aiConfig.connections.createFailed': 'Failed to add connection',
  'aiConfig.connections.credential': 'Stored credential',
  'aiConfig.connections.defaultFailed': 'Failed to save the default model',
  'aiConfig.connections.defaults': 'Defaults',
  'aiConfig.connections.defaultSaved': 'Default model saved',
  'aiConfig.connections.disabled': 'Disabled',
  'aiConfig.connections.discoveryFailed': 'Sync failed',
  'aiConfig.connections.empty': 'No additional connections yet',
  'aiConfig.connections.enabled': 'Enabled',
  'aiConfig.connections.enabledColumn': 'Selector',
  'aiConfig.connections.enabledLabel': 'Enabled',
  'aiConfig.connections.hint': 'The same protocol can have multiple endpoints and credentials; the five legacy providers remain available.',
  'aiConfig.connections.imported': 'Legacy providers imported as connections',
  'aiConfig.connections.importFailed': 'Failed to import legacy configuration',
  'aiConfig.connections.importLegacy': 'Import legacy providers',
  'aiConfig.connections.loadFailed': 'Failed to load connections',
  'aiConfig.connections.manage': 'Manage',
  'aiConfig.connections.manualModel': 'Manual model ID (optional)',
  'aiConfig.connections.manualModelPlaceholder': 'You can still sync the model catalog after saving',
  'aiConfig.connections.modelDeleteConfirm': 'Remove this model from the catalog?',
  'aiConfig.connections.modelDeleteFailed': 'Failed to delete model',
  'aiConfig.connections.modelId': 'Model ID',
  'aiConfig.connections.modelUpdateFailed': 'Failed to update model',
  'aiConfig.connections.name': 'Connection name',
  'aiConfig.connections.namePlaceholder': 'e.g. Company OpenAI gateway',
  'aiConfig.connections.noModels': 'No models yet; sync first',
  'aiConfig.connections.protocol': 'Protocol',
  'aiConfig.connections.replaceKey': 'Replace API key (leave empty to keep)',
  'aiConfig.connections.requiredModelHint': 'At least one enabled model is required to use this as the default. A failed sync does not delete the old catalog.',
  'aiConfig.connections.sync': 'Sync models',
  'aiConfig.connections.synced': 'Model list synced',
  'aiConfig.connections.syncFailed': 'Failed to sync models',
  'aiConfig.connections.test': 'Test connection',
  'aiConfig.connections.testFailed': 'Connection failed',
  'aiConfig.connections.testOk': 'Connected successfully',
  'aiConfig.connections.title': 'Additional model connections',
  'aiConfig.connections.updated': 'Connection updated',
  'aiConfig.connections.updateFailed': 'Failed to update connection',
  'approval.filter.all': 'All',
  'approval.filter.approved': 'Approved',
  'approval.filter.cancelled': 'Cancelled',
  'approval.filter.expired': 'Expired',
  'approval.filter.pending': 'Pending',
  'approval.filter.rejected': 'Rejected',
  'approval.filter.timeout': 'Timed out',
  'audit.filterResult': 'Result',
  'audit.searchPlaceholder': 'Search user or resource ID',
  'common.reset': 'Reset',
  'nav.taskCenter.noNotifications': 'No new notifications',
  'nav.taskCenter.notifications': 'Notifications',
  'nav.taskCenter.readAll': 'Mark all read',
  'questions.answered': 'Answered',
  'questions.cancelled': 'Cancelled',
  'questions.cancelledShort': 'Cancel',
  'questions.expired': 'Expired',
  'questions.expiredShort': 'Expired',
  'questions.history': 'Q&A history',
  'questions.rejected': 'Rejected',
  'questions.rejectedShort': 'Reject',
  'questions.skipped': 'Skipped',
  'questions.skippedShort': 'Skip',
  'scheduled.col.timeZone': 'Time zone',
  'scheduled.field.timeZone': 'Time zone',
  'scheduled.occurrence.error': 'Details',
  'scheduled.occurrence.hint': 'SENT means execution was submitted only; actual completion follows the task/report. UNKNOWN is never automatically retried.',
  'scheduled.occurrence.loadFailed': 'Failed to load run records',
  'scheduled.occurrence.state': 'Status',
  'scheduled.occurrence.time': 'Claimed at',
  'scheduled.occurrence.title': 'History',
  'taskCenter.allHistory': 'Global execution history',
  'taskCenter.executionNodes': 'Execution nodes',
  'taskCenter.nodes': 'nodes',
  'taskCenter.scriptOrWorkflow': 'Script / workflow',
  'taskCenter.shellPreview': 'Shell output preview',
  'taskCenter.workflowRun': 'Workflow run',
  'workspace.childAgents': 'Subagents',
  'workspace.childContextHint': "The main agent's full conversation stays in the parent session; you can return to it at any time.",
  'workspace.childContextTitle': 'Subagent session (read-only)',
  'workspace.defaultAgent': 'Default',
  'workspace.followUpMode': 'Message delivery',
  'workspace.followUpQueue': 'Queue',
  'workspace.followUpSteer': 'Now',
  'workspace.noChildAgents': 'No subagents yet',
  'workspace.openParent': 'View main agent',
  'workspace.processNoSession': 'Select a session to view its execution process',
  'workspace.queuedHint': 'Sent automatically when the current task finishes; you can also send now.',
  'workspace.queuedTitle': 'Queued messages',
  'workspace.queueMessage': 'Queue',
  'workspace.queueMessageHint': 'Queue the message and send it when the current task finishes',
  'workspace.removeQueued': 'Remove queued message',
  'workspace.sendNow': 'Send now',
  'workspace.steerFailed': 'Failed to send now. Try queueing instead.',
  'workspace.steerMessage': 'Send now',
  'workspace.steerMessageHint': 'Send to the current task immediately, applied on the next model call',
  'workspace.toggleChildSessions': 'Expand subagent sessions',
  'workspace.usageUnavailable': 'Usage unavailable',
};

const EXTRA_ZH = {
  'workspace.sessionTodos.runningSessions': '进行中',
  'dashboard.arithmeticAverageSamples': '算术平均 · {{count}} 个有效样本',
  'workflow.list.stats.runningSessions': '进行中',
};

const EN_FIXES = {
  'header.switch_to_zh': 'Switch to Chinese',
  'aiConfig.channel.dingtalkStreamTip1': 'Add the server IP to the "Server IP Whitelist".',
  'aiConfig.channel.dingtalkStreamTip2': 'Enable the "Enterprise internal robot send message" permission.',
};

function walk(dir, out = []) {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const file = path.join(dir, entry.name);
    if (entry.isDirectory()) walk(file, out);
    else if (/\.(ts|tsx)$/.test(entry.name) && !/\.(test|spec)\.(ts|tsx)$/.test(entry.name)) out.push(file);
  }
  return out;
}

function setDeep(bundle, key, value) {
  const parts = key.split('.');
  let cursor = bundle;
  for (const part of parts.slice(0, -1)) {
    if (!cursor[part] || typeof cursor[part] !== 'object') cursor[part] = {};
    cursor = cursor[part];
  }
  const leaf = parts.at(-1);
  if (!(leaf in cursor)) cursor[leaf] = value;
}

function hasDeep(bundle, key) {
  let cursor = bundle;
  for (const part of key.split('.')) {
    if (!cursor || typeof cursor !== 'object' || !(part in cursor)) return false;
    cursor = cursor[part];
  }
  return typeof cursor === 'string';
}

function removeDefaultValue(call, quote, key, options) {
  const withoutDefault = options
    .replace(/\bdefaultValue\s*:\s*(['"])(?:\\.|(?!\1).)*\1\s*,?\s*/s, '')
    .replace(/^\s*,\s*/, '')
    .replace(/\s*,\s*$/, '')
    .trim();
  if (!withoutDefault) return `t(${quote}${key}${quote})`;
  return `t(${quote}${key}${quote}, { ${withoutDefault} })`;
}

const zh = JSON.parse(fs.readFileSync(path.join(LOCALES, 'zh-CN.json'), 'utf8'));
const en = JSON.parse(fs.readFileSync(path.join(LOCALES, 'en-US.json'), 'utf8'));
const extracted = new Map();

for (const file of walk(SRC)) {
  let source = fs.readFileSync(file, 'utf8');
  const original = source;
  source = source.replace(
    /\bt\(\s*(['"])([^'"]+)\1\s*,\s*\{([\s\S]{0,400}?)\}\s*\)/g,
    (call, quote, key, options) => {
      const match = /\bdefaultValue\s*:\s*(['"])((?:\\.|(?!\1).)*)\1/.exec(options);
      if (!match || !CJK.test(match[2])) return call;
      const value = match[2].replace(/\\n/g, '\n').replace(/\\'/g, "'").replace(/\\"/g, '"');
      if (!extracted.has(key)) extracted.set(key, value);
      return removeDefaultValue(call, quote, key, options);
    },
  );
  source = source.replace(
    /\bt\(\s*(['"])([^'"]+)\1\s*,\s*(['"])((?:\\.|(?!\3).)*)\3\s*\)/g,
    (call, quote, key, _valueQuote, value) => {
      if (!CJK.test(value)) return call;
      if (!extracted.has(key)) extracted.set(key, value);
      return `t(${quote}${key}${quote})`;
    },
  );
  if (source !== original) fs.writeFileSync(file, source);
}

for (const [key, value] of extracted) {
  setDeep(zh, key, value);
  if (hasDeep(en, key)) continue;
  const english = EN[key];
  if (!english) throw new Error(`Missing English translation for ${key}`);
  setDeep(en, key, english);
}
for (const [key, value] of Object.entries(EXTRA_ZH)) setDeep(zh, key, value);
for (const [key, value] of Object.entries(EN_FIXES)) setDeep(en, key, value);

fs.writeFileSync(path.join(LOCALES, 'zh-CN.json'), `${JSON.stringify(zh, null, 2)}\n`);
fs.writeFileSync(path.join(LOCALES, 'en-US.json'), `${JSON.stringify(en, null, 2)}\n`);

console.log(`Extracted ${extracted.size} Chinese defaultValue keys.`);
