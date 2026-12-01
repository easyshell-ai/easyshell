"""Static release-contract checks. No Docker, network, .env or Gradle access.

Requires PyYAML (also used by verify-lite-sandbox-compose.py).
"""
from pathlib import Path
import re
import unittest
import yaml

ROOT = Path(__file__).resolve().parent.parent


class UniqueKeys(yaml.SafeLoader):
    pass


def mapping(loader, node, deep=False):
    result = {}
    for key_node, value_node in node.value:
        key = loader.construct_object(key_node, deep=deep)
        if key in result:
            raise ValueError(f"duplicate YAML key: {key}")
        result[key] = loader.construct_object(value_node, deep=deep)
    return result


UniqueKeys.add_constructor(yaml.resolver.BaseResolver.DEFAULT_MAPPING_TAG, mapping)


def load(path):
    return yaml.load((ROOT / path).read_text(), Loader=UniqueKeys)


def expand(text, env):
    """Evaluate only the nested default interpolation used in image declarations."""
    expression = re.compile(r"\$\{([A-Z_]+):-([^{}]*)\}")
    while "${" in text:
        updated = expression.sub(lambda m: env.get(m[1]) or m[2], text)
        if updated == text:
            raise ValueError("unsupported interpolation")
        text = updated
    return text


class DeliveryTests(unittest.TestCase):
    def setUp(self):
        self.compose = load("docker-compose.yml")
        self.build = load("docker-compose.build.yml")
        self.workflow = load(".github/workflows/docker-publish.yml")
        self.images = {
            "easyshell-secrets": "EASYSHELL_SERVER_IMAGE",
            "easyshell-server": "EASYSHELL_SERVER_IMAGE",
            "easyshell-web": "EASYSHELL_WEB_IMAGE",
            "easyshell-code-sandbox": "EASYSHELL_CODE_SANDBOX_IMAGE",
        }

    def test_default_and_product_version_images(self):
        defaults = set()
        for service in self.compose["services"].values():
            self.assertNotIn("build", service)
        for service in self.images:
            declaration = self.compose["services"][service]["image"]
            default = expand(declaration, {})
            defaults.add(default.rsplit(":", 1)[1])
            self.assertRegex(default, r"^laolupaojiao/easyshell-(server|web|code-sandbox):\d+\.\d+\.\d+[-.\w]*$")
            self.assertTrue(expand(declaration, {"EASYSHELL_VERSION": "9.8.7"}).endswith(":9.8.7"))
        self.assertEqual(len(defaults), 1)
        self.assertEqual(defaults, {self.workflow["on" if "on" in self.workflow else True]["workflow_dispatch"]["inputs"]["tag"]["default"]})

    def test_upgrade_image_override_precedence(self):
        script = (ROOT / "scripts/upgrade.sh").read_text()
        for service, variable in self.images.items():
            self.assertIn(variable, script)
            image = f"other.registry/{service}@sha256:" + "a" * 64
            actual = expand(self.compose["services"][service]["image"], {
                variable: image, "EASYSHELL_VERSION": "9.8.7"
            })
            self.assertEqual(actual, image)

    def test_secret_consumers_wait_for_initializer(self):
        for compose in (self.compose, self.build):
            redis = compose["services"]["easyshell-redis"]
            self.assertEqual(
                redis.get("depends_on", {}).get("easyshell-secrets", {}).get("condition"),
                "service_completed_successfully",
                "Redis must wait for the secrets volume to contain redis.conf",
            )

    def test_source_build_and_secrets_preserved(self):
        sandbox = self.build["services"]["easyshell-code-sandbox"]["build"]
        self.assertEqual(sandbox, {"context": "./easyshell-code-worker", "dockerfile": "lite/Dockerfile"})
        for compose in (self.compose, self.build):
            server = compose["services"]["easyshell-server"]
            self.assertEqual(server["environment"]["SPRING_PROFILES_ACTIVE"], "${SPRING_PROFILES_ACTIVE:-workspace-final}")
            self.assertEqual(server["environment"]["SPRING_FLYWAY_LOCATIONS"], "classpath:db/finalmigration")
            self.assertEqual(server["environment"]["SPRING_JPA_HIBERNATE_DDL_AUTO"], "none")
            self.assertEqual(server["environment"]["SPRING_JPA_GENERATE_DDL"], "false")
            profile = load("easyshell-server/src/main/resources/application-workspace-final.yml")
            self.assertEqual(profile["spring"]["flyway"]["locations"], "classpath:db/finalmigration")
            self.assertEqual(profile["spring"]["jpa"]["hibernate"]["ddl-auto"], "none")
            self.assertEqual(server["environment"]["EASYSHELL_AI_ATTACHMENTS_DIRECTORY"], "/var/lib/easyshell/chat-attachments")
            self.assertIn("chat_attachments:/var/lib/easyshell/chat-attachments", server["volumes"])
            self.assertIn("chat_attachments", compose["volumes"])
            for name, service in compose["services"].items():
                if name != "easyshell-server":
                    self.assertFalse(any(v.startswith("chat_attachments:") for v in service.get("volumes", [])))
            initializer = compose["services"]["easyshell-secrets"]
            self.assertEqual(initializer["entrypoint"], ["/opt/easyshell/scripts/init-secrets.sh"])
            self.assertIn("easyshell_secrets:/secrets", initializer["volumes"])
            self.assertIn("sandbox_secrets:/sandbox-secrets", initializer["volumes"])
            for service in ("easyshell-mysql", "easyshell-code-sandbox"):
                self.assertEqual(compose["services"][service]["depends_on"]["easyshell-secrets"]["condition"], "service_completed_successfully")

    def test_publish_matrix_and_lite_context(self):
        job = self.workflow["jobs"]["build-and-push"]
        rows = {row["component"]: row for row in job["strategy"]["matrix"]["include"]}
        self.assertEqual(set(rows), {"server", "web", "code-sandbox"})
        sandbox = rows["code-sandbox"]
        self.assertEqual(sandbox["context"], "./easyshell-code-worker")
        self.assertEqual(sandbox["dockerfile"], "easyshell-code-worker/lite/Dockerfile")
        self.assertEqual(sandbox["platforms"], "linux/amd64")
        for component in ("server", "web"):
            self.assertEqual(rows[component]["context"], ".")
            self.assertEqual(rows[component]["platforms"], "linux/amd64,linux/arm64")
        for row in rows.values():
            self.assertTrue((ROOT / row["context"]).is_dir())
            self.assertTrue((ROOT / row["dockerfile"]).is_file())
        self.assertIs(job["strategy"]["fail-fast"], False)
        build = next(s["with"] for s in job["steps"] if s.get("name") == "Build image archive for scanning")
        self.assertEqual(build["context"], "${{ matrix.context }}")
        self.assertEqual(build["file"], "${{ matrix.dockerfile }}")
        self.assertEqual(build["platforms"], "${{ matrix.platforms }}")
        self.assertFalse(build["push"])
        self.assertIn("type=oci", build["outputs"])
        self.assertIn(".tar", build["outputs"])
        prepare = next(s for s in job["steps"] if s.get("name") == "Prepare OCI layout for scanning")
        self.assertIn("tar -xf", prepare["run"])
        self.assertIn("index.json", prepare["run"])
        # The scanned archive is rebuilt for publishing, then the registry
        # digest must match the digest recorded by the scan/SBOM evidence.
        push = next(s for s in job["steps"] if s.get("name") == "Push image")
        self.assertTrue(push["with"]["push"])
        self.assertIs(push["with"]["oci-mediatypes"], True)
        self.assertIs(push["with"]["provenance"], False)
        self.assertIs(push["with"]["sbom"], False)
        verify = next(s for s in job["steps"] if s.get("name") == "Verify published image digest")
        self.assertIn("scripts/image-security-evidence.py", verify["run"])
        self.assertIn("$PUSHED_DIGEST", verify["run"])
        self.assertIn("steps.push.outputs.digest", verify["env"]["PUSHED_DIGEST"])
        # Local path context ensures the Dockerfile is not interpreted relative to worker/ twice.
        meta = next(s["with"] for s in job["steps"] if s.get("id") == "meta")
        self.assertIn("${{ matrix.component }}", meta["images"])
        self.assertIn("type=semver,pattern={{version}}", meta["tags"])

    def test_provision_runtime_is_a_private_writable_volume(self):
        for compose in (self.compose, self.build):
            server = compose["services"]["easyshell-server"]
            self.assertIs(server["read_only"], True)
            self.assertIn(
                "provision_runtime:/var/lib/easyshell/provision-runtime",
                server["volumes"],
            )
            self.assertIn("provision_runtime", compose["volumes"])
            self.assertEqual(
                server["environment"]["EASYSHELL_PROVISION_RUNTIME_DIR"],
                "/var/lib/easyshell/provision-runtime",
            )
        entrypoint = (ROOT / "scripts/server-entrypoint.sh").read_text()
        self.assertIn("chmod 700 /var/lib/easyshell/provision-runtime", entrypoint)
        # The parent lives on the read-only image layer and must not be chowned.
        self.assertNotIn("chown -R 10001:10001 /var/lib/easyshell ", entrypoint)

    def test_lite_gate_and_dockerfile_inputs(self):
        steps = self.workflow["jobs"]["verify-code-worker"]["steps"]
        commands = "\n".join(s.get("run", "") for s in steps)
        self.assertIn("-s lite -t .", commands)
        self.assertIn("installDist exportResources", commands)
        self.assertNotIn("-s supervisor", commands)
        self.assertNotIn("deploy/static-verify.sh", commands)
        self.assertIn("scripts/test-docker-delivery.py", commands)
        self.assertIn("scripts/test-docker-upgrade.sh", commands)
        self.assertIn("RELEASE_VERSION", commands)
        context = ROOT / "easyshell-code-worker"
        dockerfile = (context / "lite/Dockerfile").read_text()
        for source in ("gradlew", "build.gradle.kts", "settings.gradle.kts", "gradle", "gradle.lockfile", "src", "gradle/locking.init.gradle", "lite/supervisor.py", "lite/entrypoint.py", "lite/healthcheck.py"):
            self.assertTrue((context / source).exists(), source)
            self.assertIn(source, dockerfile)
        self.assertIn("installDist exportResources", dockerfile)
        self.assertIn("USER 65532:65532", dockerfile)
        self.assertIn("HEALTHCHECK", dockerfile)
        self.assertIn("/opt/code-worker/lite/entrypoint.py", dockerfile)
        self.assertNotIn("supervisor/server.py", dockerfile)


if __name__ == "__main__":
    unittest.main(verbosity=2)
