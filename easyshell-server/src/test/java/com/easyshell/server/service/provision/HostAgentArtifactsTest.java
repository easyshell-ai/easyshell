package com.easyshell.server.service.provision;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class HostAgentArtifactsTest {
    @TempDir Path directory;
    @Test void missingCatalogReportsAnArtifactError() {
        var settings = new HostProvisionSettings.Snapshot("https://example.test", "synthetic", "unused",
                directory.toString(), "", "", "", "", "");
        assertThatThrownBy(() -> new HostAgentArtifacts(new ObjectMapper()).load(settings, "amd64"))
                .isInstanceOf(ProvisionFailure.class).hasMessage("AGENT_ARTIFACT_MISSING");
    }
    @ParameterizedTest
    @ValueSource(strings = {"go1.26.11", "go1.27.4"})
    void validatedBytesRemainImmutableAndProvenanceMismatchFails(String goVersion) throws Exception {
        var json=new ObjectMapper();
        var entries=new ArrayList<Map<String,Object>>();
        for(String arch:List.of("amd64","arm64")){
            byte[] bytes=("synthetic-"+arch).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Files.write(directory.resolve("easyshell-agent-linux-"+arch),bytes);
            entries.add(Map.of("file","easyshell-agent-linux-"+arch,"goos","linux","goarch",arch,"cgoEnabled",false,"sizeBytes",bytes.length,"sha256",HostAgentArtifacts.sha(bytes)));
        }
        byte[] manifest=json.writeValueAsBytes(Map.of("schemaVersion",1,"sourceRevision","a".repeat(40),"sourceTreeSha256","b".repeat(64),"agentVersion","synthetic","goVersion",goVersion,"artifacts",entries));
        Files.write(directory.resolve("manifest.json"),manifest);
        var settings=new HostProvisionSettings.Snapshot("https://example.test","synthetic","unused",directory.toString(),HostAgentArtifacts.sha(manifest),"a".repeat(40),"b".repeat(64),"synthetic",goVersion);
        var catalog=new HostAgentArtifacts(json);
        var binary=catalog.load(settings,"amd64");
        Files.writeString(directory.resolve("easyshell-agent-linux-amd64"),"tampered!-amd64");
        assertThat(new String(binary.bytes(),java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("synthetic-amd64");
        byte[] exposed=binary.bytes();exposed[0]=0;
        assertThat(binary.bytes()[0]).isEqualTo((byte)'s');
        assertThatThrownBy(()->catalog.load(settings,"amd64")).hasMessage("ARTIFACT_DIGEST_MISMATCH");
        // A self-hosted build may publish a self-describing manifest without deployment pins;
        // binary hashes are still verified and the manifest version is surfaced.
        Files.write(directory.resolve("easyshell-agent-linux-amd64"),("synthetic-amd64").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var unpinned=new HostProvisionSettings.Snapshot("https://example.test","synthetic","unused",directory.toString(),"","","","","");
        assertThat(catalog.load(unpinned,"amd64").version()).isEqualTo("synthetic");
        assertThat(catalog.load(unpinned,"arm64").sha256()).isEqualTo(entries.get(1).get("sha256"));

        var wrongGoPin = new HostProvisionSettings.Snapshot("https://example.test", "synthetic", "unused",
                directory.toString(), HostAgentArtifacts.sha(manifest), "a".repeat(40), "b".repeat(64),
                "synthetic", goVersion.equals("go1.27.4") ? "go1.26.11" : "go1.27.4");
        assertThatThrownBy(() -> catalog.load(wrongGoPin, "amd64")).hasMessage("MANIFEST_PROVENANCE_MISMATCH");
    }
    @Test void guardRejectsUntrustedMarkerAndRequiresRootPrivateProof() {
        assertThatThrownBy(()->JschHostProvisionTransport.guard("'shell-input")).isInstanceOf(IllegalArgumentException.class);
        assertThat(JschHostProvisionTransport.guard("a".repeat(64))).contains("0:700","0:600","test ! -L");
    }
}
