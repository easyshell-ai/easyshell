package com.easyshell.server.monitor.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.service.MonitorProbeService;
import com.easyshell.server.monitor.service.MonitorRetentionService;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;

@RestController
@RequestMapping("/api/v1/monitor")
@PreAuthorize("hasRole('USER')")
public class MonitorController {
    private final MonitorProbeService service;
    private final MonitorRetentionService retention;

    public MonitorController(MonitorProbeService service, MonitorRetentionService retention) {
        this.service = service;
        this.retention = retention;
    }

    @GetMapping("/summary")
    public R<MonitorProbeService.Summary> summary(@CurrentUser ActiveUser actor) {
        return R.ok(service.summary());
    }

    @GetMapping("/probes")
    public R<List<MonitorProbe>> probes(@CurrentUser ActiveUser actor) {
        return R.ok(service.list());
    }

    @PostMapping("/probes")
    public R<MonitorProbe> create(@RequestBody MonitorProbeService.ProbeInput input,
                                  @CurrentUser ActiveUser actor) {
        return R.ok(service.create(actor.id(), input));
    }

    @PutMapping("/probes/{id}")
    public R<MonitorProbe> update(@PathVariable Long id,
                                  @RequestBody MonitorProbeService.ProbeInput input,
                                  @CurrentUser ActiveUser actor) {
        return R.ok(service.update(id, input));
    }

    @DeleteMapping("/probes/{id}")
    public R<Void> delete(@PathVariable Long id, @CurrentUser ActiveUser actor) {
        service.delete(id);
        return R.ok(null);
    }

    @PutMapping("/probes/{id}/retention")
    public R<MonitorProbe> updateProbeRetention(@PathVariable Long id,
                                                @RequestBody MonitorProbeService.RetentionInput input,
                                                @CurrentUser ActiveUser actor) {
        return R.ok(service.updateRetention(id, input));
    }

    @PostMapping("/probes/{id}/run")
    public R<Void> run(@PathVariable Long id, @CurrentUser ActiveUser actor) {
        service.runNow(id);
        return R.ok(null);
    }

    @GetMapping("/probes/{id}/runs")
    public R<List<MonitorProbeService.RunView>> runs(@PathVariable Long id,
                                                     @RequestParam(defaultValue = "50") int limit,
                                                     @CurrentUser ActiveUser actor) {
        return R.ok(service.runs(id, limit));
    }

    @GetMapping("/probes/{id}/series")
    public R<List<MonitorProbeService.PointView>> series(@PathVariable Long id,
                                                         @RequestParam(required = false) String metric,
                                                         @RequestParam(required = false) String from,
                                                         @RequestParam(required = false) String to,
                                                         @CurrentUser ActiveUser actor) {
        LocalDateTime end = parse(to, LocalDateTime.now());
        LocalDateTime start = parse(from, end.minusHours(24));
        return R.ok(service.series(id, metric, start, end));
    }

    @GetMapping("/probes/{id}/trends")
    public R<List<MonitorProbeService.TrendView>> trends(@PathVariable Long id,
                                                         @RequestParam(required = false) String metric,
                                                         @RequestParam(required = false) String from,
                                                         @RequestParam(required = false) String to,
                                                         @CurrentUser ActiveUser actor) {
        LocalDateTime end = parse(to, LocalDateTime.now());
        return R.ok(service.trends(id, metric, parse(from, end.minusDays(7)), end));
    }

    @GetMapping("/settings/retention")
    public R<MonitorRetentionService.Settings> retention(@CurrentUser ActiveUser actor) {
        return R.ok(retention.settings());
    }

    @PutMapping("/settings/retention")
    public R<MonitorRetentionService.Settings> updateRetention(@RequestBody MonitorRetentionService.SettingsInput input,
                                                                @CurrentUser ActiveUser actor) {
        return R.ok(retention.update(input));
    }

    private static LocalDateTime parse(String value, LocalDateTime fallback) {
        if (value == null || value.isBlank()) return fallback;
        try {
            // Stored samples use server-local timestamps. Preserve the requested instant.
            return java.time.OffsetDateTime.parse(value)
                    .atZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDateTime();
        } catch (RuntimeException invalid) {
            try {
                return LocalDateTime.parse(value);
            } catch (RuntimeException ignored) {
                return fallback;
            }
        }
    }
}
