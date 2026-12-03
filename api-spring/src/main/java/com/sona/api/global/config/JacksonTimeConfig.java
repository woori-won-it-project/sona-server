package com.sona.api.global.config;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * API 응답 시각에 시간대를 붙인다 (이슈 #136).
 *
 * <p>엔티티 시각({@link LocalDateTime})은 JVM 시간대의 벽시계 시각이다 (Hibernate·PostgreSQL 세션이 JVM 시간대를 쓴다). 운영 컨테이너는 UTC 라
 * 시간대 없이 보내면 화면이 한국 시간으로 읽어 9시간 이르게 보였다. 그래서 모든 {@code LocalDateTime} 을 JVM 시간대 오프셋을 붙여 초 단위로
 * 보낸다: 운영 {@code 2026-12-03T05:48:01Z}, 한국 시간 PC {@code 2026-12-03T14:48:01+09:00}. 받을 때는 오프셋이 있으면 JVM 시간대로
 * 바꾸고, 없으면 예전처럼 그대로 읽는다.
 */
@Configuration(proxyBeanMethods = false)
public class JacksonTimeConfig {

    static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");

    @Bean
    Jackson2ObjectMapperBuilderCustomizer offsetLocalDateTime() {
        // 빌더가 타입별 직렬화기를 마지막 모듈로 넣어 기본 JavaTimeModule 보다 먼저 쓰인다
        ZoneId zone = ZoneId.systemDefault();
        return builder -> builder.serializerByType(LocalDateTime.class, new Serializer(zone))
                .deserializerByType(LocalDateTime.class, new Deserializer(zone));
    }

    /** 테스트용: 시간대를 정해 같은 규칙의 모듈을 만든다 */
    static SimpleModule module(ZoneId zone) {
        var module = new SimpleModule("sona-offset-local-date-time");
        module.addSerializer(LocalDateTime.class, new Serializer(zone));
        module.addDeserializer(LocalDateTime.class, new Deserializer(zone));
        return module;
    }

    static final class Serializer extends JsonSerializer<LocalDateTime> {
        private final ZoneId zone;

        Serializer(ZoneId zone) {
            this.zone = zone;
        }

        @Override
        public void serialize(LocalDateTime value, JsonGenerator out, SerializerProvider serializers)
                throws IOException {
            out.writeString(value.truncatedTo(ChronoUnit.SECONDS).atZone(zone).format(FORMAT));
        }

        @Override
        public Class<LocalDateTime> handledType() {
            return LocalDateTime.class;
        }
    }

    static final class Deserializer extends JsonDeserializer<LocalDateTime> {
        private final ZoneId zone;

        Deserializer(ZoneId zone) {
            this.zone = zone;
        }

        @Override
        public LocalDateTime deserialize(JsonParser in, DeserializationContext context) throws IOException {
            String text = in.getValueAsString();
            if (text == null || text.isBlank()) {
                return null;
            }
            try {
                return OffsetDateTime.parse(text.strip())
                        .atZoneSameInstant(zone)
                        .toLocalDateTime();
            } catch (DateTimeParseException withoutOffset) {
                try {
                    return LocalDateTime.parse(text.strip());
                } catch (DateTimeParseException failure) {
                    return (LocalDateTime)
                            context.handleWeirdStringValue(LocalDateTime.class, text, failure.getMessage());
                }
            }
        }
    }
}
