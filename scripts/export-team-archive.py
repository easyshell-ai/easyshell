#!/usr/bin/env python3
"""Offline, read-only export. Output is evidence, never a runnable migration."""
import argparse
import datetime
import decimal
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3


def encoded(value):
    if isinstance(value, (datetime.datetime, datetime.date)):
        return value.isoformat()
    if isinstance(value, decimal.Decimal):
        return str(value)
    if isinstance(value, bytes):
        return {"base64": __import__('base64').b64encode(value).decode()}
    raise TypeError(type(value).__name__)


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'), default=encoded)


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


REQUIRED = {
    'ai_chat_session': {'id', 'title', 'mode', 'team_schema_version'},
    'ai_chat_message': {'id', 'session_id', 'content'},
    'ai_team_work_item': {'id', 'session_id', 'scope_snapshot_json'},
    'ai_team_run': {'id', 'session_id'},
    'ai_team_call': {'id', 'session_id', 'status'},
    'ai_team_model_input': {'id', 'session_id'},
    'ai_team_tool_call': {'id', 'session_id', 'state'},
    'audit_log': {'id'},
    'flyway_schema_history': {'installed_rank', 'version', 'success'},
}
EXTRA = {'ai_chat_session', 'ai_chat_message', 'ai_iteration_message', 'ai_session_summary',
         'resource_ai_agent', 'audit_log', 'task', 'job', 'job_send_attempt',
         'dispatch_confirmation', 'task_target_snapshot', 'task_target_snapshot_item',
         'host_identity', 'host_provision_attempt', 'host_managed_install',
         'host_provision_confirmation', 'flyway_schema_history'}


def rows(connection, query):
    cursor = connection.cursor()
    cursor.execute(query)
    names = [c[0] for c in cursor.description]
    result = [dict(zip(names, row)) for row in cursor.fetchall()]
    cursor.close()
    return result


def inspect(connection, sqlite=False):
    if sqlite:
        names = [r['name'] for r in rows(connection, "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")]
        schema = {name: rows(connection, f'PRAGMA table_info("{name}")') for name in names if re.fullmatch(r'[a-zA-Z0-9_]+', name)}
    else:
        schema = {}
        for row in rows(connection, 'SELECT TABLE_NAME,COLUMN_NAME,COLUMN_TYPE,IS_NULLABLE,COLUMN_KEY FROM information_schema.columns WHERE table_schema=DATABASE() ORDER BY TABLE_NAME,ORDINAL_POSITION'):
            schema.setdefault(row['TABLE_NAME'], []).append(row)
    return schema


def export(connection, identity, output, expected_schema, sqlite=False):
    schema = inspect(connection, sqlite)
    fingerprint = digest(canonical(schema))
    if fingerprint != expected_schema:
        raise ValueError('SOURCE_SCHEMA_FINGERPRINT_MISMATCH')
    for table, required in REQUIRED.items():
        columns = {r['name' if sqlite else 'COLUMN_NAME'] for r in schema.get(table, [])}
        if not required <= columns:
            raise ValueError('UNSUPPORTED_SOURCE_SCHEMA:' + table)
    history = rows(connection, 'SELECT * FROM flyway_schema_history ORDER BY installed_rank')
    if not history or any(not r['success'] for r in history):
        raise ValueError('SOURCE_MIGRATION_HISTORY_INCOMPLETE')
    output = Path(output)
    # Atomic refusal of existing paths, including symlinks. No source/output overwrite mode.
    output.mkdir(mode=0o700, parents=False, exist_ok=False)
    evidence = []
    counts = {}
    for table in sorted(schema):
        if not (table.startswith('ai_team_') or table in EXTRA):
            continue
        if not re.fullmatch(r'[a-zA-Z0-9_]+', table):
            raise ValueError('SOURCE_IDENTIFIER_INVALID')
        primary = [r['name'] for r in sorted(schema[table], key=lambda r: r['pk']) if r['pk']] if sqlite else [r['COLUMN_NAME'] for r in schema[table] if r['COLUMN_KEY'] == 'PRI']
        if not primary:
            raise ValueError('SOURCE_PRIMARY_KEY_MISSING:' + table)
        data = rows(connection, f'SELECT * FROM `{table}`')
        counts[table] = len(data)
        for row in data:
            key = str(row[primary[0]]) if len(primary) == 1 else canonical([row[k] for k in primary])
            payload = canonical(row)
            evidence.append({'sourceTable': table, 'sourceId': key,
                             'sessionId': str(row['id']) if table == 'ai_chat_session' else (str(row['session_id']) if row.get('session_id') is not None else None),
                             'schemaVersion': 1, 'payloadJson': payload, 'payloadSha256': digest(payload)})
    evidence.sort(key=lambda r: (r['sourceTable'], r['sourceId']))
    data = canonical({'formatVersion': 1, 'sourceIdentity': identity, 'schemaFingerprint': fingerprint,
                      'sourceSchema': schema, 'counts': counts, 'evidence': evidence})
    for name, text in [('archive.json', data), ('archive.sha256', digest(data) + '\n')]:
        fd = os.open(output / name, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, 'w', encoding='utf-8') as stream:
            stream.write(text)
    return counts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument('--mysql-config', type=Path, help='private JSON: host,port,user,password,database (mysql-connector-python required)')
    source.add_argument('--sqlite-fixture', type=Path, help='test fixtures only, opened mode=ro')
    parser.add_argument('--expect-identity', required=True, help='MySQL server_uuid/database, or sqlite:<absolute fixture path>')
    parser.add_argument('--expect-schema', help='SHA-256 from inspect; mandatory for export')
    parser.add_argument('--inspect', action='store_true', help='print identity/fingerprint only; no business records')
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    if args.sqlite_fixture:
        path = args.sqlite_fixture.resolve(strict=True)
        connection = sqlite3.connect(path.as_uri() + '?mode=ro', uri=True)
        connection.execute('PRAGMA query_only=ON')
        connection.execute('BEGIN')
        identity = 'sqlite:' + str(path)
    else:
        if args.mysql_config.stat().st_mode & 0o077:
            raise ValueError('MYSQL_CONFIG_MUST_BE_PRIVATE')
        import mysql.connector
        config = json.loads(args.mysql_config.read_text())
        connection = mysql.connector.connect(**config)
        cursor = connection.cursor()
        cursor.execute("SET SESSION time_zone = '+00:00'")
        cursor.close()
        connection.start_transaction(consistent_snapshot=True, isolation_level='REPEATABLE READ', readonly=True)
        row = rows(connection, 'SELECT @@server_uuid AS uuid,DATABASE() AS db')[0]
        identity = row['uuid'] + '/' + row['db']
        engines = rows(connection, "SELECT TABLE_NAME,ENGINE FROM information_schema.tables WHERE table_schema=DATABASE() AND TABLE_TYPE='BASE TABLE'")
        if any(r['ENGINE'] != 'InnoDB' for r in engines):
            raise ValueError('SOURCE_REQUIRES_TRANSACTIONAL_TABLES')
    try:
        if identity != args.expect_identity:
            raise ValueError('SOURCE_IDENTITY_MISMATCH')
        if args.inspect:
            print(canonical({'identity': identity, 'schemaFingerprint': digest(canonical(inspect(connection, bool(args.sqlite_fixture))))}))
        else:
            if not args.expect_schema or not args.output:
                raise ValueError('EXPORT_REQUIRES_EXPECT_SCHEMA_AND_NEW_OUTPUT')
            counts = export(connection, identity, args.output, args.expect_schema, bool(args.sqlite_fixture))
            print(canonical({'tables': len(counts), 'rows': sum(counts.values()), 'complete': True}))
    finally:
        connection.rollback()
        connection.close()


if __name__ == '__main__':
    try:
        main()
    except Exception as error:
        # Driver errors may contain credentials or data. Never dump raw exceptions.
        print('Archive export failed: ' + type(error).__name__, file=__import__('sys').stderr)
        raise SystemExit(1)
