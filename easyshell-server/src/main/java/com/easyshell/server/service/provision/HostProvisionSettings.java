package com.easyshell.server.service.provision;

import com.easyshell.server.repository.SystemConfigRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.net.URI;

@Component
public class HostProvisionSettings {
    private final SystemConfigRepository configs;
    @Value("${easyshell.provision.server-url:}") private String serverUrl;
    @Value("${easyshell.provision.allow-demo-http:false}") private boolean demoHttp;
    @Value("${easyshell.agent.register-secret:}") private String secret;
    @Value("${easyshell.provision.known-hosts:}") private String knownHosts;
    @Value("${easyshell.provision.agent-binary-dir:/opt/easyshell/agent-binaries}") private String artifacts;
    @Value("${easyshell.provision.runtime-dir:}") private String runtime;
    @org.springframework.beans.factory.annotation.Autowired private javax.sql.DataSource dataSource;
    private Path automaticRuntime;
    @Value("${easyshell.provision.expected-manifest-sha256:}") private String manifestSha;
    @Value("${easyshell.provision.expected-source-revision:}") private String sourceRevision;
    @Value("${easyshell.provision.expected-source-tree-sha256:}") private String sourceTree;
    @Value("${easyshell.provision.expected-agent-version:}") private String agentVersion;
    @Value("${easyshell.provision.expected-go-version:}") private String goVersion;
    public HostProvisionSettings(SystemConfigRepository configs) { this.configs=configs; }

    /** Deliberately a class without secret-bearing generated toString. */
    public static final class Snapshot {
        public final String url, bootstrap, knownHosts, artifacts, manifestSha, sourceRevision, sourceTree, version, goVersion;
        private final byte[] trustBytes;
        Snapshot(String url,String bootstrap,String knownHosts,String artifacts,String manifestSha,String sourceRevision,String sourceTree,String version,String goVersion) {
            this(url,bootstrap,knownHosts,artifacts,manifestSha,sourceRevision,sourceTree,version,goVersion,null);
        }
        public Snapshot(String url,String bootstrap,String knownHosts,String artifacts,String manifestSha,String sourceRevision,String sourceTree,String version,String goVersion,byte[] trustBytes) {
            this.url=url; this.bootstrap=bootstrap; this.knownHosts=knownHosts; this.artifacts=artifacts; this.manifestSha=manifestSha;
            this.sourceRevision=sourceRevision; this.sourceTree=sourceTree; this.version=version; this.goVersion=goVersion;
            this.trustBytes=trustBytes==null?null:trustBytes.clone();
        }
        public byte[] trustBytes(){return trustBytes==null?new byte[0]:trustBytes.clone();}
    }
    public Snapshot freeze() {
        // An unset known_hosts file means per-host TOFU pinning. A configured file is the
        // optional strict mode and must be readable/private; never silently fall back.
        byte[] trust = new byte[0];
        if (knownHosts != null && !knownHosts.isBlank()) {
            try { trust=ProvisionTrustedPaths.read(Path.of(knownHosts),1024*1024,true); }
            catch(Exception invalid){throw new com.easyshell.server.common.exception.BusinessException(503,"SSH_TRUST_INVALID");}
        }
        return snapshot(trust);
    }

    /** Artifact-only snapshot for manual bootstrap downloads; SSH trust is not required. */
    public Snapshot artifactsSnapshot() {
        return snapshot(null);
    }

    private Snapshot snapshot(byte[] trust) {
        // No implicit loopback fallback: an unconfigured advertised URL must stay missing.
        String url=configs.findByConfigKey("server.external-url")
                .map(c->c.getConfigValue()).filter(v->v!=null&&!v.isBlank())
                .orElse(serverUrl);
        if(url==null) url="";
        return new Snapshot(url.trim().replaceAll("/+$",""),secret,knownHosts,artifacts,manifestSha,sourceRevision,sourceTree,agentVersion,goVersion,trust);
    }
    public void prepareRuntime() throws Exception {
        try {
            Path path;
            if(runtime!=null&&!runtime.isBlank())path=Path.of(runtime);
            else {
                if(automaticRuntime==null){
                    boolean h2=false;
                    if(dataSource!=null)try(var connection=dataSource.getConnection()){h2=connection.getMetaData().getDatabaseProductName().equals("H2");}
                    automaticRuntime=h2?Files.createTempDirectory("easyshell-provision-h2-")
                            :Path.of(System.getProperty("user.home"),".easyshell","provision","runtime");
                }
                path=automaticRuntime;
            }
            ProvisionTrustedPaths.createPrivateDirectory(path);
        }
        catch(Exception unsafe){throw new IllegalStateException("UNSAFE_RUNTIME_DIRECTORY",unsafe);}
    }
    public static void validate(Snapshot s, boolean installing) throws Exception {
        validate(s, installing, false);
    }

    /** Bound installs do not use the shared registration secret. */
    public static void validate(Snapshot s, boolean installing, boolean bound) throws Exception {
        // Empty trust bytes select per-host TOFU pinning in JschHostProvisionTransport.
        if(!installing) return;
        if(s.url==null || s.url.isBlank()) throw new IllegalStateException("SERVER_URL_NOT_CONFIGURED");
        URI url=URI.create(s.url);
        if(url.getHost()==null || url.getUserInfo()!=null || url.getQuery()!=null || url.getFragment()!=null
                || (url.getPath()!=null&&!url.getPath().isEmpty()) || !SetHolder.SCHEMES.contains(url.getScheme())) throw new IllegalStateException("INVALID_AGENT_BASE_URL");
        if(!bound && (s.bootstrap==null || s.bootstrap.isBlank())) throw new IllegalStateException("BOOTSTRAP_REQUIRED");
    }
    public void validateHttp(Snapshot s) {
        if(s.url.startsWith("http://")&&!demoHttp) throw new IllegalStateException("HTTPS_REQUIRED_OR_EXPLICIT_DEMO_ALLOWANCE");
    }
    private static class SetHolder { static final java.util.Set<String> SCHEMES=java.util.Set.of("http","https"); }
}
