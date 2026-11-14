package com.easyshell.server.ai.team.model;

/** Opaque server-issued identity/version. Contains neither credential material nor its hash. */
public record CredentialReference(String opaqueReference, String version) {
    public CredentialReference {
        if (opaqueReference == null || opaqueReference.isBlank() || opaqueReference.length() > 128
                || version == null || version.isBlank() || version.length() > 128) {
            throw new IllegalArgumentException("Invalid credential reference");
        }
    }
}
