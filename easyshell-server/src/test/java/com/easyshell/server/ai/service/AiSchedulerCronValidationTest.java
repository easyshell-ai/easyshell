package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.ScheduleCalendar;
import com.easyshell.server.service.classification.RuleModels;
import com.easyshell.server.service.classification.RuleSchedule;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.support.SimpleTriggerContext;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiSchedulerCronValidationTest {
    @Test
    void acceptsSixFieldCronAndNormalizesQuartzQuestionMark() {
        assertThat(AiSchedulerService.normalizeCronExpression("*/10 * * * * *"))
                .isEqualTo("*/10 * * * * *");
        assertThat(AiSchedulerService.normalizeCronExpression("0 0 4 ? * MON"))
                .isEqualTo("0 0 4 * * MON");
    }

    @Test
    void rejectsFiveFieldAndMalformedCron() {
        for (String expression : new String[]{"0 0 1 1 *", "not-a-cron", ""}) {
            assertThatThrownBy(() -> AiSchedulerService.normalizeCronExpression(expression))
                    .isInstanceOfSatisfying(BusinessException.class,
                            failure -> assertThat(failure.getCode()).isEqualTo(400));
        }
    }

    @Test void bothOffsetsInTheFallOverlapAreRealSlots() {
        var task = new AiScheduledTask();
        task.setOverlapPolicy(ScheduleCalendar.Overlap.BOTH);
        task.setTimeZone("America/New_York");
        task.setCronExpression("0 30 1 * * *");
        var calendar = ScheduledScriptCron.calendar(task);
        Instant first = calendar.next(Instant.parse("2026-11-01T04:00:00Z"));
        Instant second = calendar.next(first);
        assertThat(first).isEqualTo(Instant.parse("2026-11-01T05:30:00Z"));
        assertThat(second).isEqualTo(Instant.parse("2026-11-01T06:30:00Z"));
    }

    @Test void nonexistentSpringWallTimeIsSkippedRatherThanShifted() {
        var task = new AiScheduledTask();
        task.setTimeZone("America/New_York");
        task.setCronExpression("0 30 2 * * *");
        ScheduledScriptCron.reset(task, Instant.parse("2026-03-08T05:00:00Z"));
        assertThat(task.getScriptDueEpoch()).isEqualTo(Instant.parse("2026-03-09T06:30:00Z").getEpochSecond());
        assertThat(ScheduledScriptCron.snapshot(task, Instant.ofEpochSecond(task.getScriptDueEpoch())).local())
                .isEqualTo("2026-03-09T02:30");
    }

    @Test void previewAndClaimsShareFutureGapsFoldsAndNonIntegralOffsets() {
        var start = Instant.parse("2027-11-07T04:00:00Z");
        var task = new AiScheduledTask();
        task.setTimeZone("America/New_York");
        task.setCronExpression("0 30 1 * * *");
        var first = ScheduledScriptCron.calendar(task).preview(start);
        assertThat(first).extracting(ScheduleCalendar.Moment::instant).containsExactly(
                Instant.parse("2027-11-07T05:30:00Z"), Instant.parse("2027-11-08T06:30:00Z"),
                Instant.parse("2027-11-09T06:30:00Z"));
        ScheduledScriptCron.reset(task, Instant.parse("2027-11-07T06:10:00Z"));
        assertThat(task.getScriptDueEpoch()).isEqualTo(first.get(1).instant().getEpochSecond());
        task.setOverlapPolicy(ScheduleCalendar.Overlap.BOTH);
        var both = ScheduledScriptCron.calendar(task).preview(start);
        assertThat(both.get(1).instant()).isEqualTo(Instant.parse("2027-11-07T06:30:00Z"));
        assertThat(both.get(1).local()).isEqualTo(both.get(0).local());
        assertThat(both.get(1).offset()).isNotEqualTo(both.get(0).offset());
        var spring = ScheduleCalendar.parse("0 30 2 * * *", task.getTimeZone(), null);
        assertThat(spring.next(Instant.parse("2027-03-14T05:00:00Z"))).isEqualTo("2027-03-15T06:30:00Z");
        var lordHowe = ScheduleCalendar.parse("* * * * * *", "Australia/Lord_Howe", null);
        assertThat(lordHowe.next(Instant.parse("2027-04-03T14:59:59Z"))).isEqualTo("2027-04-03T15:30:00Z");
        assertThat(ScheduleCalendar.parse("0 0 9 * * *", "Asia/Kathmandu", null).next(start))
                .isEqualTo("2027-11-08T03:15:00Z");
    }

    @Test void nonHourlyTransitionsKeepBothPassesInInstantOrderAndDoNotDropValidMinutes() {
        var howe = ScheduleCalendar.parse("0 30,45 1 * * *", "Australia/Lord_Howe", ScheduleCalendar.Overlap.BOTH);
        assertThat(howe.preview(Instant.parse("2027-04-03T14:30:00Z")))
                .extracting(ScheduleCalendar.Moment::instant).containsExactly(
                        Instant.parse("2027-04-03T14:45:00Z"),
                        Instant.parse("2027-04-03T15:00:00Z"),
                        Instant.parse("2027-04-03T15:15:00Z"));
        assertThat(howe.next(Instant.parse("2027-04-03T14:59:59Z"))).isEqualTo("2027-04-03T15:00:00Z");
        var chatham = ScheduleCalendar.parse("0 15 3 * * *", "Pacific/Chatham", ScheduleCalendar.Overlap.FIRST);
        assertThat(chatham.next(Instant.parse("2027-04-03T11:00:00Z"))).isEqualTo("2027-04-03T13:30:00Z");
        var spring = ScheduleCalendar.parse("0 15 2 * * *", "Pacific/Chatham", ScheduleCalendar.Overlap.FIRST);
        assertThat(spring.next(Instant.parse("2027-09-25T11:00:00Z"))).isEqualTo("2027-09-25T13:30:00Z");
    }

    @Test void everyNamedZoneRetainsItsLocalTimeAcrossPreviewScriptsSecurityAndClusterRules() {
        var day = LocalDate.of(2027, 1, 12);
        var task = new AiScheduledTask();
        task.setCronExpression("0 0 9 * * *");
        assertThat(ScheduleCalendar.regions()).containsExactlyInAnyOrderElementsOf(ZoneId.getAvailableZoneIds());
        for (String id : ZoneId.getAvailableZoneIds()) {
            var zone = ZoneId.of(id);
            var start = day.atStartOfDay(zone).toInstant();
            var expected = day.atTime(9, 0).atZone(zone).toInstant();
            task.setTimeZone(id);
            ScheduledScriptCron.reset(task, start);
            assertThat(task.getScriptDueEpoch()).as("script %s", id).isEqualTo(expected.getEpochSecond());
            var calendar = ScheduledScriptCron.calendar(task);
            assertThat(calendar.preview(start).get(0).instant()).as("preview %s", id).isEqualTo(expected);
            var trigger = new AiSchedulerService.SecurityTrigger(calendar);
            assertThat(trigger.nextExecution(new SimpleTriggerContext(Clock.fixed(start, ZoneOffset.UTC))))
                    .as("security %s", id).isEqualTo(expected);
            var rule = new RuleModels.Schedule(RuleModels.Frequency.DAILY, "09:00", null, id);
            assertThat(RuleSchedule.nextAfter(rule, start)).as("cluster %s", id).isEqualTo(expected);
        }
    }

    @Test void legacyOffsetDefinitionsRetainTheirOriginalRules() {
        var task = new AiScheduledTask();
        task.setTimeZone("UTC+05:45");
        task.setCronExpression("0 0 9 * * *");
        var next = ScheduledScriptCron.calendar(task).next(Instant.EPOCH);
        assertThat(next).isEqualTo("1970-01-01T03:15:00Z");
        assertThat(ScheduledScriptCron.snapshot(task, next).local()).isEqualTo("1970-01-01T09:00");
    }

    @Test void invalidZonesAndNoFutureOccurrenceDoNotFallBackToNow() {
        var task = new AiScheduledTask();
        task.setTimeZone("Invalid/Zone");
        task.setCronExpression("* * * * * *");
        assertThatThrownBy(() -> ScheduledScriptCron.reset(task, Instant.EPOCH))
                .isInstanceOf(BusinessException.class).hasMessage("SCHEDULE_TIME_ZONE_INVALID");
        task.setTimeZone("UTC");
        task.setCronExpression("0 0 1 31 2 *");
        assertThatThrownBy(() -> ScheduledScriptCron.reset(task, Instant.EPOCH))
                .isInstanceOf(BusinessException.class).hasMessage("CRON_EXPRESSION_INVALID");
    }
}
