package com.easyshell.server.model.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

/** Bounded wire types. Secret-bearing types deliberately have no generated toString. */
public final class AgentIdentityRequests {
    private AgentIdentityRequests() { }
    public static class Enrollment {
        @Positive public long generation;
        @AssertTrue public boolean confirm;
    }
    public static class Recovery {
        @AssertTrue public boolean confirm;
    }
    public static class Target {
        @NotNull @Pattern(regexp = "[A-Za-z0-9_.:-]{1,64}") public String agentId;
        @Positive public long generation;
    }
    public static class Bind extends Target {
        @NotNull @Pattern(regexp = "[A-Za-z0-9_-]{43}") public String enrollmentToken;
        @NotNull @Pattern(regexp = "[A-Za-z0-9+/]{59}=") public String publicKey;
        @NotNull @Pattern(regexp = "[A-Za-z0-9+/]{86}==") public String signature;
    }
    public static class Proof extends Target {
        @NotNull @Pattern(regexp = "[A-Za-z0-9_-]{43}") public String challenge;
        @NotNull @Pattern(regexp = "[A-Za-z0-9+/]{86}==") public String signature;
        @Valid public Metadata metadata;
    }
    public static class Metadata {
        @NotBlank @Size(max = 128) public String hostname;
        @NotBlank @Size(max = 64) public String ip;
        @Size(max = 64) public String os;
        @Size(max = 32) public String arch;
        @Size(max = 128) public String kernel;
        @Size(max = 128) public String cpuModel;
        @Min(1) @Max(1048576) public Integer cpuCores;
        @PositiveOrZero public Long memTotal;
        @Size(max = 32) public String agentVersion;
        // Optional. Missing/empty is valid for manual and legacy Bound Agents; only a
        // 64-hex value is used by the post-authentication outbox.
        @Size(max = 64) public String installationProof;
        @Size(max = 64) public String reconnectProof;
    }
}
