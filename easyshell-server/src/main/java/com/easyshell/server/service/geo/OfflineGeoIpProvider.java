package com.easyshell.server.service.geo;

import java.time.Instant;

/** Optional local database adapter. Implementations must never download data or use HTTP/DNS. */
public interface OfflineGeoIpProvider {
    boolean available();

    /** Future callers must establish address trust and public-literal eligibility before calling. */
    Lookup lookup(String publicIpLiteral);

    record Lookup(String countryCode, String region, String city, String databaseVersion, Instant lookedUpAt) { }
}
