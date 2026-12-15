package com.easyshell.server.common.time;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.config.WebMvcConfig;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StorageTimeTest {
    @Test void wireMapperPreservesMicrosecondsAndBothSidesOfTheFold() throws Exception {
        var converters = new ArrayList<HttpMessageConverter<?>>();
        new WebMvcConfig(null).extendMessageConverters(converters);
        var mapper = ((MappingJackson2HttpMessageConverter) converters.get(0)).getObjectMapper();
        for (var text : new String[]{"2027-11-07T01:30:00.123456-04:00", "2027-11-07T01:30:00.123456-05:00",
                "2027-01-01T00:00:00+05:45"}) {
            var parsed = mapper.readValue("\"" + text + "\"", LocalDateTime.class);
            var expected = Instant.parse(text);
            assertThat(parsed).isEqualTo(StorageTime.parse(text));
            assertThat(mapper.writeValueAsString(parsed)).isEqualTo("\"" + expected + "\"");
            assertThat(mapper.writeValueAsString(expected)).isEqualTo("\"" + expected + "\"");
        }
        assertThatThrownBy(() -> mapper.readValue("\"2027-11-07T01:30:00\"", LocalDateTime.class))
                .isInstanceOf(com.fasterxml.jackson.databind.JsonMappingException.class);
        assertThatThrownBy(() -> StorageTime.parse("2027-03-14T02:30:00")).isInstanceOf(BusinessException.class);
    }

    @Test void localMidnightsAreNotNecessarilyTwentyFourHoursApart() {
        var ny = ZoneId.of("America/New_York");
        var spring = StorageTime.day(Instant.parse("2027-03-14T08:00:00Z"), ny);
        var fall = StorageTime.day(Instant.parse("2027-11-07T09:00:00Z"), ny);
        assertThat(Duration.between(spring.start(), spring.end())).isEqualTo(Duration.ofHours(23));
        assertThat(Duration.between(fall.start(), fall.end())).isEqualTo(Duration.ofHours(25));
        var nepal = StorageTime.day(Instant.parse("2027-01-01T20:00:00Z"), ZoneId.of("Asia/Kathmandu"));
        assertThat(StorageTime.instant(nepal.start())).isEqualTo("2027-01-01T18:15:00Z");
    }
}
