package com.easyshell.server.service.provision;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Validate once and upload the same bytes; no post-validation path reopen. */
@Component
public class HostAgentArtifacts {
    private final ObjectMapper json;
    public HostAgentArtifacts(ObjectMapper json){this.json=json;}
    public record Binary(byte[] bytes,String sha256,String version) {
        public Binary { bytes=bytes.clone(); }
        @Override public byte[] bytes(){return bytes.clone();}
    }
    public Binary load(HostProvisionSettings.Snapshot settings,String arch) throws Exception {
        try {
            return loadVerified(settings, arch);
        } catch (NoSuchFileException missing) {
            throw new ProvisionFailure("AGENT_ARTIFACT_MISSING");
        }
    }

    private Binary loadVerified(HostProvisionSettings.Snapshot settings, String arch) throws Exception {
        Path root=ProvisionTrustedPaths.canonicalInput(Path.of(settings.artifacts));
        ProvisionTrustedPaths.validate(root,false);
        byte[] manifest=read(root.resolve("manifest.json"),65536);
        // Expected provenance pins are optional for self-hosted/source builds. When they are
        // configured, every field is enforced exactly. The binary digests are always verified.
        if (!blank(settings.manifestSha) && !sha(manifest).equals(settings.manifestSha))
            throw new IllegalStateException("MANIFEST_DIGEST_MISMATCH");
        var node=json.readTree(manifest);
        String manifestVersion=node.path("agentVersion").asText();
        String manifestGo=node.path("goVersion").asText();
        if(node.path("schemaVersion").asInt()!=1
                || (!blank(settings.sourceRevision) && !node.path("sourceRevision").asText().equals(settings.sourceRevision))
                || (!blank(settings.sourceTree) && !node.path("sourceTreeSha256").asText().equals(settings.sourceTree))
                || (!blank(settings.version) && !manifestVersion.equals(settings.version))
                || (!blank(settings.goVersion) && !manifestGo.equals(settings.goVersion))
                || manifestVersion.isBlank()
                || !manifestGo.matches("go1\\.(?:26|27)\\.[0-9]+")
                || !node.path("sourceTreeSha256").asText().matches("[a-f0-9]{64}")
                || !node.path("sourceRevision").asText().matches("[a-f0-9]{40}"))
            throw new IllegalStateException("MANIFEST_PROVENANCE_MISMATCH");
        Binary selected=null;
        var seen=new java.util.HashSet<String>();
        for(var artifact:node.path("artifacts")) {
            String a=artifact.path("goarch").asText();
            String name="easyshell-agent-linux-"+a;
            if(!java.util.Set.of("amd64","arm64").contains(a)||!seen.add(a)||!artifact.path("file").asText().equals(name)
                    ||!artifact.path("goos").asText().equals("linux")||!artifact.has("cgoEnabled")||artifact.path("cgoEnabled").asBoolean(true))throw new IllegalStateException("INVALID_ARTIFACT_ENTRY");
            byte[] bytes=read(root.resolve(name),64*1024*1024);
            String digest=sha(bytes);
            if(bytes.length!=artifact.path("sizeBytes").asLong()||!digest.equals(artifact.path("sha256").asText()))throw new IllegalStateException("ARTIFACT_DIGEST_MISMATCH");
            if(a.equals(arch))selected=new Binary(bytes,digest,manifestVersion);
        }
        if(seen.size()!=2||selected==null)throw new IllegalStateException("SUPPORTED_ARTIFACTS_REQUIRED");
        return selected;
    }
    private byte[] read(Path path,int max) throws Exception {
        return ProvisionTrustedPaths.read(path,max,false);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
    public static String sha(byte[] bytes) throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
}
