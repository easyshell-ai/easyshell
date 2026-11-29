"""Safety contract for the rehearsal generator; no Docker invoked."""
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

path = Path(__file__).with_name("rehearse-docker-upgrade.py")
spec = importlib.util.spec_from_file_location("rehearsal", path)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class RehearsalTests(unittest.TestCase):
    def test_released_credentials_use_actual_library_and_private_api_probe(self):
        source = path.with_name("rehearsal-credentials.py").read_text()
        self.assertIn("released-dependency-sha256.json", source)
        self.assertIn("v1.1.2:easyshell-server/src/main/java/com/easyshell/server/util/CryptoUtils.java", source)
        self.assertIn('login["data"]["accessToken"]', source)
        self.assertIn('accepted==[True]', source)
        self.assertIn('/api/v1/ai/config/models?provider=openai', source)
        self.assertIn('legacy_chat_and_stream_409', source)
        self.assertIn('events_invalid_cursor_400', source)
        self.assertIn('"successful_sse_replay_tested":False', source)
        fixture = path.with_name("fixtures").joinpath("ReleasedCredentialFixture.java").read_text()
        self.assertIn("new BCryptPasswordEncoder().encode", fixture)
        self.assertIn("crypto.encrypt", fixture)

    def test_attachment_rehearsal_contract(self):
        source = path.read_text()
        self.assertIn('"chat_attachments:/var/lib/easyshell/chat-attachments"', source)
        self.assertIn('"EASYSHELL_AI_ATTACHMENTS_DIRECTORY": "/var/lib/easyshell/chat-attachments"', source)
        self.assertIn('"restore_chat_attachments"', source)
        self.assertIn('"rm", "-f", "easyshell-server"', source)
        self.assertIn('if restored != fixture:', source)
        self.assertIn('"SPRING_PROFILES_ACTIVE": "workspace-final"', source)
        self.assertIn('"SPRING_FLYWAY_LOCATIONS": "classpath:db/finalmigration"', source)
        self.assertIn('"SPRING_JPA_HIBERNATE_DDL_AUTO": "none"', source)
        self.assertIn('"SPRING_JPA_GENERATE_DDL": "false"', source)
        self.assertIn('original backup hash changed', source)
        self.assertIn('isolated Sandbox health timeout', source)
        self.assertIn('container JAR differs from verified snapshot', source)
        self.assertIn('container-jar-evidence.json', source)

    def test_fixture_is_released_schema_without_intermediate_tables(self):
        text = module.SCHEMA.read_text()
        self.assertEqual(text.count("CREATE TABLE "), 22)
        self.assertNotIn("CREATE TABLE flyway", text)
        self.assertNotIn("CREATE TABLE workflow", text)
        self.assertNotIn("CREATE TABLE host_acl", text)
        self.assertNotIn("setup_state", text)

    def test_load_refuses_non_generated_project_and_ports(self):
        with tempfile.TemporaryDirectory(prefix="rehearsal-static-") as base:
            root = Path(base)
            with self.assertRaises(ValueError):
                module.load(root)
            state = root / "es112-proof-012345abcdef"
            state.mkdir()
            config = {"name": state.name, "services": {"db": {"image": "sha256:fixture"}}, "volumes": {}}
            (state / "compose.json").write_text(json.dumps(config))
            self.assertEqual(module.load(state), config)
            for key, value in (("ports", ["3306:3306"]), ("build", "."), ("container_name", "existing"), ("volumes", ["/real:/data"])):
                config["services"]["db"][key] = value
                (state / "compose.json").write_text(json.dumps(config))
                with self.assertRaises(ValueError):
                    module.load(state)
                del config["services"]["db"][key]
            config["volumes"] = {"data": {"external": True}}
            (state / "compose.json").write_text(json.dumps(config))
            with self.assertRaises(ValueError):
                module.load(state)


if __name__ == "__main__":
    unittest.main(verbosity=2)
