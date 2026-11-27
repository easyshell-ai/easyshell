package com.easyshell.server.model.vo;

/**
 * Public (authenticated-user) deployment address facts used by the UI transport warning.
 * Never contains registration secrets, agent tokens or certificate material.
 */
public record ServerInfoVO(String configuredUrl, String effectiveUrl, String source,
                           boolean effectiveUrlSecure, boolean localOnly) {
}
