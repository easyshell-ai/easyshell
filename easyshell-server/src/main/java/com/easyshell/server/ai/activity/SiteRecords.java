package com.easyshell.server.ai.activity;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.easyshell.server.ai.activity.SiteReadContext.Origin;

@Service
public class SiteRecords {
    public static final int LABEL_BATCH_SIZE = 200;
    private static final Pattern REF = Pattern.compile("([a-z][a-z0-9_-]{0,31}):([a-zA-Z0-9._~-]{1,128})");
    private static final Duration TTL = Duration.ofMinutes(10);
    private final LiteUserAccess users;
    private final Clock clock;
    private final String siteZone;
    private final TransactionTemplate reads;
    private final Map<String, SiteRecordReader> domains;
    private final Map<String, SiteRecordReader> prefixes;
    private final Cache<String, Cursor> cursors = Caffeine.newBuilder().maximumSize(4096).expireAfterWrite(TTL).build();

    private record Cursor(long actor, Origin origin, SiteQuery query, SiteQuery.Window window, SiteRecordReader.Host host,
                          SiteRecordReader.Position position, Instant expires) {}
    private record Result(SiteRecordReader.Page page, List<SiteRecordReader.Host> hosts, boolean queried) {}

    @Autowired
    public SiteRecords(LiteUserAccess users, PlatformTransactionManager manager, List<SiteRecordReader> readers,
                       ObjectProvider<Clock> clock, @Value("${EASYSHELL_MAINTENANCE_ZONE:UTC}") String siteZone) {
        this(users, manager, readers, clock.getIfAvailable(Clock::systemUTC), siteZone);
    }

    SiteRecords(LiteUserAccess users, PlatformTransactionManager manager, List<SiteRecordReader> readers,
                Clock clock, String siteZone) {
        this.users = users;
        this.clock = clock;
        this.siteZone = siteZone;
        domains = readers.stream().collect(Collectors.toUnmodifiableMap(SiteRecordReader::domain, Function.identity()));
        prefixes = readers.stream().collect(Collectors.toUnmodifiableMap(SiteRecordReader::prefix, Function.identity()));
        reads = new TransactionTemplate(manager);
        reads.setReadOnly(true);
        reads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        reads.setTimeout(8);
    }

    public Map<String, Object> search(Long actor, Map<String, Object> query, String zone) {
        return search(actor, query, zone, Origin.HUMAN_CHAT);
    }

    public List<SiteRecordReader.Domain> domains(Long actor) {
        users.requireActive(actor);
        return domains.keySet().stream().sorted().map(name -> domains.get(name).description()).toList();
    }

    Map<String, Object> search(Long actor, Map<String, Object> input, String zone, Origin origin) {
        return search(actor, input, zone, origin, null);
    }

    /** Freeze relative dates for the turn while continuing to report the actual time of each read. */
    public Map<String, Object> searchForTurn(Long actor, Map<String, Object> input, String zone, Instant anchor) {
        return search(actor, input, zone, Origin.HUMAN_CHAT, Objects.requireNonNull(anchor));
    }

    private Map<String, Object> search(Long actor, Map<String, Object> input, String zone, Origin origin, Instant anchor) {
        users.requireActive(actor);
        var query = SiteQuery.parse(input, zone == null || zone.isBlank() ? siteZone : zone, actor);
        var reader = domains.get(query.domain());
        if (reader == null) throw SiteQuery.invalid("DOMAIN");
        if (!reader.description().bases().contains(query.basis().name())) throw SiteQuery.invalid("BASIS");
        var context = new SiteReadContext(actor, origin, now(), query.host(), null, anchor);
        var cursor = cursor(input.get("cursor"), context, query);
        var reference = anchor == null || anchor.isAfter(context.asOf()) ? context.asOf() : anchor;
        var window = cursor == null ? query.resolve(reference) : cursor.window;
        Result data;
        try {
            data = reads.execute(tx -> {
                var hosts = query.host() == null ? List.<SiteRecordReader.Host>of() : reader.resolveHost(context, query);
                var host = hosts.size() == 1 ? hosts.get(0) : null;
                if (cursor != null && !Objects.equals(cursor.host, host)) throw SiteQuery.invalid("CURSOR");
                if (query.host() != null && host == null) {
                    return unavailable(hosts.isEmpty() ? "HOST_NOT_RESOLVED" : "AMBIGUOUS_HOST", hosts);
                }
                var effective = host == null ? query : query.resolved(host);
                return new Result(reader.search(context, effective, window, cursor == null ? null : cursor.position), hosts, true);
            });
        } catch (QueryTimeoutException | TransactionTimedOutException timeout) {
            data = unavailable("QUERY_TIMEOUT", List.of());
        }
        var page = data.page;
        var host = data.hosts.size() == 1 ? data.hosts.get(0) : null;
        if (page == null || page.items().size() > query.limit()) throw new IllegalStateException("Invalid site page");
        String next = null;
        if (page.next() != null) {
            next = UUID.randomUUID().toString();
            cursors.put(next, new Cursor(actor, origin, query, window, host, page.next(), context.asOf().plus(TTL)));
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("queryRef", "query_" + UUID.randomUUID());
        result.put("asOf", context.asOf().toString());
        result.put("basis", query.basis().name());
        result.put("zone", query.zone().getId());
        result.put("periodKind", window == null ? "CURRENT" : query.period().kind().name());
        if (window != null) {
            result.put("from", window.from().toString());
            result.put("toExclusive", window.toExclusive().toString());
        }
        result.put("scope", context.scope());
        result.put("domain", query.domain());
        // Evidence gaps in a real cohort do not change the operator or filters used to compute it.
        if (data.queried) {
            result.put("operatorFilter", query.operatorFilter() == SiteQuery.Operator.SELF
                    ? "ME" : query.operatorFilter().name());
            if (query.operatorFilter() == SiteQuery.Operator.SPECIFIC) result.put("operatorId", query.operatorId());
            if (query.planId() != null) result.put("planId", query.planId());
            if (query.probeId() != null) result.put("probeId", query.probeId());
            if (query.status() != null) result.put("statusFilter", query.status());
        }
        if (host != null) {
            result.put("host", host.id());
            if (host.generation() != null) result.put("generation", host.generation());
        }
        if (data.hosts.size() > 1) result.put("hostCandidates", data.hosts);
        result.put("counts", page.counts());
        result.put("coverage", page.missing().isEmpty() ? "COMPLETE" : "PARTIAL");
        if (!page.missing().isEmpty()) result.put("missing", page.missing());
        result.put("items", page.items());
        result.put("nextCursor", next);
        return result;
    }

    private static Result unavailable(String reason, List<SiteRecordReader.Host> hosts) {
        return new Result(new SiteRecordReader.Page(Collections.singletonMap("total", null), List.of(), null,
                Map.of("total", reason)), hosts, false);
    }

    private Cursor cursor(Object raw, SiteReadContext context, SiteQuery query) {
        if (raw == null) return null;
        var cursor = cursors.getIfPresent(SiteQuery.text(raw));
        if (cursor == null || cursor.actor != context.actor() || cursor.origin != context.origin()
                || !cursor.expires.isAfter(context.asOf()) || !query.equals(cursor.query)) {
            throw SiteQuery.invalid("CURSOR");
        }
        return cursor;
    }

    public Map<String, Object> read(Long actor, String ref) {
        return read(actor, ref, Origin.HUMAN_CHAT);
    }

    /** Reproject mutable rows as the same recipient. Only local data is eligible for replay. */
    public Map<String, Map<String, Object>> projections(Long actor, String domain, Set<String> refs) {
        users.requireActive(actor);
        var reader = domains.get(domain);
        if (reader == null || refs.isEmpty() || refs.size() > LABEL_BATCH_SIZE) return Map.of();
        var ids = new LinkedHashSet<String>();
        for (String ref : refs) {
            var match = REF.matcher(ref);
            if (!match.matches() || !reader.prefix().equals(match.group(1)) || ref.contains("~")) return Map.of();
            ids.add(match.group(2));
        }
        var context = new SiteReadContext(actor, Origin.HUMAN_CHAT, now(), null, null);
        return reads.execute(tx -> {
            var projections = new LinkedHashMap<String, Map<String, Object>>();
            reader.summaries(context, ids).forEach((id, row) -> projections.put(reader.prefix() + ":" + id, row));
            return projections;
        });
    }

    /** Evidence cards retain their original status and ordinal, but never confer current visibility. */
    public Map<String, String> visibleTitles(Long actor, Set<String> refs) {
        users.requireActive(actor);
        if (refs == null || refs.size() > LABEL_BATCH_SIZE) throw SiteQuery.invalid("REFS");
        var groups = new LinkedHashMap<String, Set<String>>();
        for (var ref : refs) {
            // An opaque continuation is not a durable identity. Never strip it to a base ID.
            if (ref == null || ref.indexOf('~') >= 0) continue;
            var match = REF.matcher(ref);
            if (match.matches() && prefixes.containsKey(match.group(1))) {
                groups.computeIfAbsent(match.group(1), key -> new LinkedHashSet<>()).add(match.group(2));
            }
        }
        var context = new SiteReadContext(actor, Origin.USER_API, now(), null, null);
        var labels = new LinkedHashMap<String, String>();
        groups.forEach((prefix, ids) -> {
            var reader = prefixes.get(prefix);
            try {
                var titles = reads.execute(tx -> reader.visibleTitles(context, Set.copyOf(ids)));
                if (titles == null) return;
                for (String id : ids) {
                    String title = titles.get(id);
                    if (title != null && !title.isBlank() && title.length() <= 320) labels.put(prefix + ":" + id, title);
                }
            } catch (BusinessException denied) {
                if (denied.getCode() >= 500) throw denied;
            }
        });
        return labels;
    }

    Map<String, Object> read(Long actor, String ref, Origin origin) {
        users.requireActive(actor);
        if (ref == null) throw SiteQuery.invalid("REF");
        var match = REF.matcher(ref);
        if (!match.matches()) throw SiteQuery.invalid("REF");
        var reader = prefixes.get(match.group(1));
        if (reader == null) throw SiteQuery.invalid("REF");
        var context = new SiteReadContext(actor, origin, now(), null, ref);
        var detail = reads.execute(tx -> reader.read(context, match.group(2)));
        if (detail == null) throw new BusinessException(404, "SITE_RECORD_UNAVAILABLE");
        var result = new LinkedHashMap<>(detail);
        result.put("asOf", context.asOf().toString());
        result.put("domain", reader.domain());
        result.put("scope", context.scope());
        return result;
    }

    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.MICROS); }
}
