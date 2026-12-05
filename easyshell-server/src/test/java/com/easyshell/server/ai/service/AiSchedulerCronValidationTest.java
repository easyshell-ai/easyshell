package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;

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
}
