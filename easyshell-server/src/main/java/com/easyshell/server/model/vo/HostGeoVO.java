package com.easyshell.server.model.vo;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;

/** Display facts only; no raw address, account, credential, or provider diagnostics. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record HostGeoVO(String agentId, String addressSource, String addressScope,
                        String countryCode, String region, String city, String source,
                        String databaseVersion, Instant lookedUpAt, String unknownReason) { }
