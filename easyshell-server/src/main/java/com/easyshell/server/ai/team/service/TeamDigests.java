package com.easyshell.server.ai.team.service;

import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.HexFormat;
import java.util.Map;

/** A single deployment-frozen lookup namespace; key material is never generated or logged. */
@Component
public class TeamDigests {
    public static final int LOOKUP_VERSION = 1;
    public static final int REQUEST_VERSION = 1;
    private final String keyFile;
    private final int configuredVersion;
    private final ObjectMapper canonical;
    private byte[] deploymentKey;

    public TeamDigests(ObjectMapper mapper,
                       @Value("${easyshell.ai.team.lookup-key-file:}") String keyFile,
                       @Value("${easyshell.ai.team.lookup-version:1}") int version) {
        this.keyFile = keyFile;
        this.configuredVersion = version;
        this.canonical = mapper.copy().configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true)
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    }

    public String lookup(String key) {
        if (key == null || key.isEmpty() || key.length() > 256
                || key.codePoints().anyMatch(Character::isISOControl)) {
            throw new TeamFailure(400, "INVALID_IDEMPOTENCY_KEY");
        }
        return digest("lookup-v1", key.getBytes(StandardCharsets.UTF_8));
    }

    public String request(String operation, String scope, Object fields, int version) {
        if (version != REQUEST_VERSION) throw new TeamFailure(503, "DIGEST_VERSION_UNAVAILABLE");
        try {
            return digest("request-v1", canonical.writeValueAsBytes(
                    Map.of("operationType", operation, "scope", scope, "fields", fields)));
        } catch (TeamFailure e) {
            throw e;
        } catch (Exception e) {
            throw new TeamFailure(400, "INVALID_REQUEST");
        }
    }

    private String digest(String domain, byte[] bytes) {
        byte[] secret = null;
        try {
            secret = key();
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update(domain.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 0);
            return HexFormat.of().formatHex(mac.doFinal(bytes));
        } catch (Exception e) {
            throw new TeamFailure(503, "IDEMPOTENCY_CONFIGURATION_UNAVAILABLE");
        } finally {
            if (secret != null) java.util.Arrays.fill(secret, (byte) 0);
        }
    }

    private synchronized byte[] key() throws Exception {
        if (deploymentKey == null) {
            if (configuredVersion != LOOKUP_VERSION || keyFile.isBlank()) throw new IllegalStateException();
            Path path = Path.of(keyFile);
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path)
                    || Files.size(path) < 32 || Files.size(path) > 4096) throw new IllegalStateException();
            var permissions = Files.getPosixFilePermissions(path);
            if (permissions.stream().anyMatch(p -> p == PosixFilePermission.GROUP_READ
                    || p == PosixFilePermission.GROUP_WRITE || p == PosixFilePermission.GROUP_EXECUTE
                    || p == PosixFilePermission.OTHERS_READ || p == PosixFilePermission.OTHERS_WRITE
                    || p == PosixFilePermission.OTHERS_EXECUTE)) throw new IllegalStateException();
            deploymentKey = Files.readAllBytes(path);
            if (deploymentKey.length < 32 || deploymentKey.length > 4096) {
                java.util.Arrays.fill(deploymentKey, (byte) 0); deploymentKey = null;
                throw new IllegalStateException();
            }
        }
        return deploymentKey.clone();
    }
}
