#!/usr/bin/env python3
"""Deterministic local fixture only; never opens a developer database."""
import importlib.util
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
import os

spec = importlib.util.spec_from_file_location('archive_export', Path(__file__).with_name('export-team-archive.py'))
exporter = importlib.util.module_from_spec(spec)
spec.loader.exec_module(exporter)


def fixture(path):
    with sqlite3.connect(path) as c:
        c.executescript('''
CREATE TABLE ai_chat_session(id TEXT PRIMARY KEY,title TEXT,mode TEXT,team_schema_version INT,updated_at TEXT);
CREATE TABLE ai_chat_message(id INTEGER PRIMARY KEY,session_id TEXT,content TEXT,message_seq INT,topic_id TEXT,created_at TEXT);
CREATE TABLE ai_team_work_item(id TEXT PRIMARY KEY,session_id TEXT,scope_snapshot_json TEXT,state TEXT);
CREATE TABLE ai_team_run(id TEXT PRIMARY KEY,session_id TEXT,state TEXT,work_item_id TEXT);
CREATE TABLE ai_team_call(id TEXT PRIMARY KEY,session_id TEXT,status TEXT,usage_status TEXT,work_item_id TEXT,run_id TEXT);
CREATE TABLE ai_team_model_input(id TEXT PRIMARY KEY,session_id TEXT,input_json TEXT);
CREATE TABLE ai_team_tool_call(id TEXT PRIMARY KEY,session_id TEXT,state TEXT,intent_digest TEXT,task_id TEXT);
CREATE TABLE task(id TEXT PRIMARY KEY,name TEXT,status INT);
CREATE TABLE job(id TEXT PRIMARY KEY,task_id TEXT,status INT,output TEXT);
CREATE TABLE ai_team_participant(id TEXT PRIMARY KEY,session_id TEXT,kind TEXT,state TEXT,revision INT,display_name_snapshot TEXT);
CREATE TABLE ai_team_topic(id TEXT PRIMARY KEY,session_id TEXT,title TEXT,state TEXT,revision INT);
CREATE TABLE ai_team_event(id TEXT PRIMARY KEY,session_id TEXT,seq INT,type TEXT,payload_json TEXT);
CREATE TABLE ai_team_tool_provision_ref(tool_call_id TEXT PRIMARY KEY,parent_call_id TEXT,credential_id INT,provision_attempt_id TEXT,operation TEXT);
CREATE TABLE host_provision_attempt(id TEXT PRIMARY KEY,credential_id INT,status TEXT,target_revision INT,summary TEXT);
CREATE TABLE audit_log(id INTEGER PRIMARY KEY,action TEXT);
CREATE TABLE flyway_schema_history(installed_rank INTEGER PRIMARY KEY,version TEXT,success INT);
INSERT INTO ai_chat_session VALUES('s','Historical investigation','GROUP',1,'2026-11-16T00:00:00Z');
INSERT INTO ai_chat_message VALUES(1,'s','first',1,'topic','2026-11-16T00:00:00Z');
INSERT INTO ai_chat_message VALUES(2,'s','second',2,'topic','2026-11-16T00:01:00Z');
INSERT INTO ai_chat_message VALUES(3,'s','third',3,'topic','2026-11-16T00:02:00Z');
INSERT INTO ai_team_work_item VALUES('work','s','{"hosts":["historic-host"],"generation":7}','FINISHED');
INSERT INTO ai_team_run VALUES('run','s','UNKNOWN','work');
INSERT INTO ai_team_call VALUES('call','s','UNKNOWN','UNKNOWN','work','run');
INSERT INTO ai_team_model_input VALUES('input','s','{"messages":["original prompt"]}');
INSERT INTO ai_team_tool_call VALUES('tool','s','UNKNOWN','frozen-intent','task');
INSERT INTO task VALUES('task','Archived task',6);
INSERT INTO job VALUES('job','task',6,'Uncertain output');
INSERT INTO ai_team_participant VALUES('participant','s','AGENT','ACTIVE',0,'Historical expert');
INSERT INTO ai_team_topic VALUES('topic','s','Historical topic','OPEN',0);
INSERT INTO ai_team_event VALUES('event','s',1,'message.created','{"messageId":"1","messageSeq":"1"}');
INSERT INTO ai_team_tool_provision_ref VALUES('tool',NULL,71,'attempt','INSTALL');
INSERT INTO host_provision_attempt VALUES('attempt',71,'UNKNOWN',7,'Unknown result; do not retry');
INSERT INTO audit_log VALUES(1,'WORKFLOW_RUN_TRIGGER');
INSERT INTO flyway_schema_history VALUES(1,'1.2.25',1);
''')


class ExportTest(unittest.TestCase):
    def test_read_only_deterministic_export_and_digest(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / 'source.sqlite'
            fixture(source)
            before = source.read_bytes()
            with sqlite3.connect(source.as_uri() + '?mode=ro', uri=True) as c:
                c.execute('PRAGMA query_only=ON')
                c.execute('BEGIN')
                fingerprint = exporter.digest(exporter.canonical(exporter.inspect(c, True)))
                for name in ['one', 'two']:
                    exporter.export(c, 'sqlite-fixture', root / name, fingerprint, True)
                self.assertEqual((root / 'one/archive.json').read_bytes(), (root / 'two/archive.json').read_bytes())
                document = json.loads((root / 'one/archive.json').read_text())
                for row in document['evidence']:
                    self.assertEqual(exporter.digest(row['payloadJson']), row['payloadSha256'])
                call = next(r for r in document['evidence'] if r['sourceTable'] == 'ai_team_call')
                self.assertEqual('UNKNOWN', json.loads(call['payloadJson'])['status'])
                self.assertEqual(1, document['counts']['audit_log'])
                self.assertEqual(0o700, (root / 'one').stat().st_mode & 0o777)
                self.assertEqual(0o600, (root / 'one/archive.json').stat().st_mode & 0o777)
                with self.assertRaises(FileExistsError):
                    exporter.export(c, 'sqlite-fixture', root / 'one', fingerprint, True)
                with self.assertRaises(ValueError):
                    exporter.export(c, 'sqlite-fixture', root / 'wrong', 'wrong', True)
                with self.assertRaises(sqlite3.OperationalError):
                    c.execute('DELETE FROM audit_log')
            self.assertEqual(before, source.read_bytes())


if __name__ == '__main__':
    unittest.main()
