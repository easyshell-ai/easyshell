"""Static deployment boundary check. Does not contact a Docker daemon or read .env."""
from pathlib import Path
import yaml


class UniqueKeys(yaml.SafeLoader):
    pass


def unique_mapping(loader, node, deep=False):
    result = {}
    for key_node, value_node in node.value:
        key = loader.construct_object(key_node, deep=deep)
        if key in result:
            raise ValueError("Duplicate YAML key: " + str(key))
        result[key] = loader.construct_object(value_node, deep=deep)
    return result


UniqueKeys.add_constructor(yaml.resolver.BaseResolver.DEFAULT_MAPPING_TAG, unique_mapping)


for filename in ("docker-compose.yml", "docker-compose.build.yml"):
    compose = yaml.load(Path(filename).read_text(), Loader=UniqueKeys)
    services = compose["services"]
    sandbox = services["easyshell-code-sandbox"]
    server = services["easyshell-server"]
    assert sandbox["networks"] == ["code_internal"]
    assert compose["networks"]["code_internal"]["internal"] is True
    assert "code_internal" in server["networks"]
    assert "default" in server["networks"]
    assert "ports" not in sandbox
    assert sandbox["user"] == "65532:65532"
    assert sandbox["read_only"] is True
    assert sandbox["cap_drop"] == ["ALL"]
    assert "no-new-privileges:true" in sandbox["security_opt"]
    assert not sandbox.get("privileged", False)
    assert not sandbox.get("cap_add")
    assert sandbox["mem_limit"] == sandbox["memswap_limit"]
    assert sandbox["pids_limit"]
    assert sandbox["ulimits"]["nofile"] == {"soft": 1024, "hard": 1024}
    for volume in sandbox["volumes"]:
        assert "easyshell_secrets" not in volume
        assert "docker.sock" not in volume
        assert "containerd" not in volume
        assert volume.split(":")[0] in {"sandbox_secrets", "sandbox_state"}
    assert "sandbox_secrets:/run/secrets:ro" in sandbox["volumes"]
    assert server["environment"]["CODE_WORKER_BACKEND"] == "lite"
    assert server["environment"]["CODE_WORKER_API_KEY_FILE"] == "/run/secrets/code-sandbox-key"
    assert "sandbox_secrets:/sandbox-secrets" in services["easyshell-secrets"]["volumes"]
    print(filename + ": Lite Sandbox deployment boundaries verified")
