"""Private optional released credential fixture and internal candidate API probe.

Import from rehearsal driver only; never print generated credentials or tokens.
"""
import hashlib
import json
from pathlib import Path
import secrets
import subprocess
import tarfile


def seed(driver, state, libraries):
    # Require explicit audited dependency directory, not arbitrary current host libraries.
    libraries = libraries.resolve()
    required = ("hutool-all-5.8.48.jar", "spring-security-crypto-6.5.7.jar")
    for name in required:
        if not (libraries / name).is_file():
            raise ValueError("released dependency absent: " + name)
    # Require an independently reviewed release manifest, not a self-generated checksum list.
    expected = json.loads((libraries / "released-dependency-sha256.json").read_text())
    for library in libraries.glob("*.jar"):
        if expected.get(library.name) != hashlib.sha256(library.read_bytes()).hexdigest():
            raise ValueError("released dependency checksum mismatch: " + library.name)
    source = driver.run(["git", "-C", str(driver.ROOT), "show",
                         "v1.1.2:easyshell-server/src/main/java/com/easyshell/server/util/CryptoUtils.java"])
    private = state / "credential-fixture"
    private.mkdir(mode=0o700)
    driver.private_write(private / "CryptoUtils.java", source)
    driver.private_write(private / "ReleasedCredentialFixture.java",
                         (driver.ROOT / "scripts/fixtures/ReleasedCredentialFixture.java").read_bytes())
    with tarfile.open(state / "secrets.tar") as archive:
        driver.private_write(private / "fixture-key", archive.extractfile("encryption_key").read())
    for name in ("password", "api-key"):
        driver.private_write(private / ("fixture-" + name), secrets.token_hex(24))
    classes = private / "classes"
    classes.mkdir(mode=0o700)
    cp = str(libraries / "*")
    for command in (["javac", "-cp", cp, "-d", str(classes), str(private / "CryptoUtils.java"),
                     str(private / "ReleasedCredentialFixture.java")],
                    ["java", "-cp", str(classes) + ":" + cp, "ReleasedCredentialFixture", str(private)]):
        process = subprocess.run(command, capture_output=True)
        with (private / "generation.log").open("ab") as log:
            log.write(process.stdout + process.stderr)
        if process.returncode:
            raise RuntimeError("released fixture generation failed; inspect private generation.log")
    hashed = (private / "fixture-bcrypt").read_text()
    encrypted = (private / "fixture-ciphertext").read_text()
    assert hashed.startswith("$2a$") and encrypted.startswith("v2:")
    # HEX literals avoid shell/SQL quote interpretation. No secrets in argv or logs.
    literal = lambda value: "CONVERT(0x" + value.encode().hex() + " USING utf8mb4)"
    sql = "UPDATE sys_user SET password=" + literal(hashed) + " WHERE id=91001;\n"
    for key, value in (("ai.openai.api-key", encrypted),
                       ("ai.openai.base-url", "http://easyshell-code-sandbox:18999")):
        sql += "INSERT INTO system_config(config_group,config_key,config_value) VALUES('ai'," + literal(key) + "," + literal(value) + ");\n"
    driver.sql(state, "easyshell-mysql", sql)
    driver.private_write(private / "provenance.json", json.dumps({
        "crypto_source_sha256": hashlib.sha256(source).hexdigest(),
        "dependency_sha256": {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in libraries.glob("*.jar")},
        "baseline_commit": driver.COMMIT, "original_application_run": False}, indent=2))


def verify(driver, state):
    private = state / "credential-fixture"
    payload = {"password": (private / "fixture-password").read_text(),
               "key": (private / "fixture-api-key").read_text()}
    # Run in the isolated sandbox's Python, no host port or outbound provider access.
    code = r'''
import json,sys,threading,urllib.request,urllib.error
from http.server import BaseHTTPRequestHandler,HTTPServer
p=json.loads(sys.stdin.readline()); accepted=[]
class Handler(BaseHTTPRequestHandler):
 def log_message(self,*args): pass
 def do_GET(self):
  ok=self.path=="/v1/models" and self.headers.get("Authorization")=="Bearer "+p["key"]
  accepted.append(ok)
  body=json.dumps({"data":[{"id":"private-decrypt-proof"}]} if ok else {"error":"denied"}).encode()
  self.send_response(200 if ok else 401);self.end_headers();self.wfile.write(body)
s=HTTPServer(("0.0.0.0",18999),Handler)
threading.Thread(target=s.serve_forever,daemon=True).start()
def req(path,data=None,token=None):
 headers={"Content-Type":"application/json"}
 if token: headers["Authorization"]="Bearer "+token
 r=urllib.request.Request("http://easyshell-server:18080"+path,data=json.dumps(data).encode() if data is not None else None,headers=headers)
 with urllib.request.urlopen(r,timeout=25) as response: return json.load(response)
try:
 login=req("/api/v1/auth/login",{"username":"upgrade-proof","password":p["password"]})
 token=login["data"]["accessToken"]
 result=req("/api/v1/ai/config/models?provider=openai",token=token)
 assert result["code"]==200 and "private-decrypt-proof" in json.dumps(result) and accepted==[True]
 for path in ("/api/v1/ai/chat","/api/v1/ai/chat/stream"):
  try:
   req(path,{"message":"rehearsal must not execute","enableTools":False},token)
   raise AssertionError("legacy write unexpectedly accepted")
  except urllib.error.HTTPError as error:
   body=json.load(error)
   assert error.code==409 and body["code"]==409 and body["message"]=="USE_RUN_SUBMISSION"
 # Invalid cursor rejects before run lookup: no run submission, provider or execution.
 request=urllib.request.Request("http://easyshell-server:18080/api/v1/ai/chat/runs/rehearsal-missing/events",
   headers={"Authorization":"Bearer "+token,"Last-Event-ID":"invalid","Accept":"text/event-stream"})
 try:
  urllib.request.urlopen(request,timeout=25)
  raise AssertionError("invalid event cursor unexpectedly accepted")
 except urllib.error.HTTPError as error:
  assert error.code==400
 assert accepted==[True]
 print(json.dumps({"old_bcrypt_login":True,"released_ciphertext_decrypt_via_api":True,
   "legacy_chat_and_stream_409":True,"events_invalid_cursor_400":True,
   "provider_generation_invoked":False,"successful_sse_replay_tested":False}))
finally: s.shutdown()
'''
    process = subprocess.run(["docker", "exec", "-i", driver.cid(state, "easyshell-code-sandbox"),
                              "/usr/bin/python3", "-c", code], input=(json.dumps(payload) + "\n").encode(), capture_output=True)
    if process.returncode:
        driver.private_write(private / "api-probe-error.log", process.stderr)
        raise RuntimeError("credential API probe failed; inspect private api-probe-error.log")
    driver.private_write(state / "credential-api-result.json", process.stdout)
