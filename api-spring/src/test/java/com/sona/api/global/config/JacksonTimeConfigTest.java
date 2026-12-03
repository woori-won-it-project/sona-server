package com.sona.api.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.LocalDateTime;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

/** 이슈 #136: 응답 시각에 시간대를 붙인다 */
class JacksonTimeConfigTest {

    record Row(LocalDateTime createdAt) {}

    static final LocalDateTime AT = LocalDateTime.of(2026, 12, 3, 5, 48, 1, 123_456_000);

    @Test
    void 운영_UTC_서버는_Z_를_붙여_보낸다() throws Exception {
        var mapper = mapper(ZoneId.of("UTC"));

        assertThat(mapper.writeValueAsString(new Row(AT))).isEqualTo("{\"createdAt\":\"2026-12-03T05:48:01Z\"}");
    }

    @Test
    void 한국_시간_서버는_09_00_을_붙여_보낸다() throws Exception {
        var mapper = mapper(ZoneId.of("Asia/Seoul"));

        assertThat(mapper.writeValueAsString(new Row(AT))).isEqualTo("{\"createdAt\":\"2026-12-03T05:48:01+09:00\"}");
    }

    @Test
    void 받을_때는_오프셋이_있으면_서버_시간대로_바꾸고_없으면_그대로_읽는다() throws Exception {
        var mapper = mapper(ZoneId.of("UTC"));

        assertThat(mapper.readValue("{\"createdAt\":\"2026-12-03T14:48:01+09:00\"}", Row.class)
                        .createdAt())
                .isEqualTo(LocalDateTime.of(2026, 12, 3, 5, 48, 1));
        assertThat(mapper.readValue("{\"createdAt\":\"2026-12-03T05:48:01\"}", Row.class)
                        .createdAt())
                .isEqualTo(LocalDateTime.of(2026, 12, 3, 5, 48, 1));
    }

    @Test
    void 스프링_ObjectMapper_에_JVM_시간대로_들어간다() throws Exception {
        var builder = new Jackson2ObjectMapperBuilder();
        new JacksonTimeConfig().offsetLocalDateTime().customize(builder);
        ObjectMapper mapper = builder.build();

        String expected = AT.withNano(0).atZone(ZoneId.systemDefault()).format(JacksonTimeConfig.FORMAT);
        assertThat(mapper.writeValueAsString(new Row(AT))).isEqualTo("{\"createdAt\":\"" + expected + "\"}");
    }

    private static ObjectMapper mapper(ZoneId zone) {
        return new ObjectMapper().registerModule(new JavaTimeModule()).registerModule(JacksonTimeConfig.module(zone));
    }
}
