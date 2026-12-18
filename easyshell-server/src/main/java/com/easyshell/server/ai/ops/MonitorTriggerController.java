package com.easyshell.server.ai.ops;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@PreAuthorize("hasRole('USER')")
@RequestMapping("/api/v1/monitor")
public class MonitorTriggerController {
    private final MonitorTriggerCommands commands;
    private final MonitorProbeAccess access;

    record Toggle(long version, @JsonProperty(required = true) @JsonSetter(nulls = Nulls.FAIL) boolean enabled,
                  Boolean includeExclusive) {
        Toggle(long version, boolean enabled) { this(version, enabled, null); }
    }
    record Detach(long version) {}
    record Condition(long version, MonitorTriggerCommands.Input condition) {}
    record Confirmation(String token) {}

    @PostMapping("/probes/{id}/triggers")
    public R<Long> create(@PathVariable long id, @RequestBody MonitorTriggerCommands.Input input,
                          @CurrentUser ActiveUser actor) {
        return R.ok(commands.create(actor.id(), id, input));
    }

    @PutMapping("/triggers/{id}")
    public R<Long> update(@PathVariable long id, @RequestBody MonitorTriggerCommands.Input input,
                          @CurrentUser ActiveUser actor) {
        return R.ok(commands.update(actor.id(), id, input));
    }

    @PostMapping("/triggers/{id}/enabled")
    public R<Void> enabled(@PathVariable long id, @RequestBody Toggle input, @CurrentUser ActiveUser actor) {
        commands.enabled(actor.id(), id, input.version(), input.enabled());
        return R.ok(null);
    }

    @PostMapping("/subscriptions/{id}/enabled")
    public R<Void> subscriptionEnabled(@PathVariable long id, @RequestBody Toggle input, @CurrentUser ActiveUser actor) {
        commands.subscriptionEnabled(actor.id(), id, input.version(), input.enabled());
        return R.ok(null);
    }

    @PostMapping("/plans/{id}/wake")
    public R<Void> wake(@PathVariable long id, @RequestBody Toggle input, @CurrentUser ActiveUser actor) {
        commands.wake(actor.id(), id, input.version(), input.enabled(), Boolean.TRUE.equals(input.includeExclusive()));
        return R.ok(null);
    }

    @PostMapping("/subscriptions/{id}/detach")
    public R<Void> detach(@PathVariable long id, @RequestBody Detach input, @CurrentUser ActiveUser actor) {
        commands.detach(actor.id(), id, input.version());
        return R.ok(null);
    }

    @PostMapping("/subscriptions/{id}/condition")
    public R<Long> condition(@PathVariable long id, @RequestBody Condition input, @CurrentUser ActiveUser actor) {
        return R.ok(commands.condition(actor.id(), id, input.version(), input.condition()));
    }

    @DeleteMapping("/triggers/{id}")
    public R<Void> delete(@PathVariable long id, @RequestParam long version, @CurrentUser ActiveUser actor) {
        commands.delete(actor.id(), id, version);
        return R.ok(null);
    }

    @DeleteMapping("/probes/{id}/shell-consent")
    public R<Void> withdrawShell(@PathVariable long id, @RequestParam long probeVersion, @CurrentUser ActiveUser actor) {
        commands.withdrawShell(actor.id(), id, probeVersion);
        return R.ok(null);
    }

    @GetMapping("/probes/{id}/impact")
    public R<MonitorProbeAccess.Impact> impact(@PathVariable long id, @CurrentUser ActiveUser actor) {
        return R.ok(access.impact(actor.id(), id));
    }

    @PostMapping("/probes/{id}/retire")
    public R<Void> retire(@PathVariable long id, @RequestBody Confirmation input, @CurrentUser ActiveUser actor) {
        access.retire(actor.id(), id, input.token());
        return R.ok(null);
    }
}
