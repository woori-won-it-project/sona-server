package com.sona.api.dispute.search;

import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.client.RestClient;

/**
 * 측정 도구(AnalysisBench)용 판례 검색. 운영과 같은 {@link DisputeSearchConfiguration} 메서드로 만들고,
 * DB 는 로컬 docker Postgres(지식 데이터를 복원한 것)에 직접 붙는다. 운영 코드 경로가 아니다.
 */
public final class BenchDisputeSearch {
    private BenchDisputeSearch() {}

    public static DisputeSearchService create(Environment env) {
        String url = env.getProperty(
                "bench.db.url",
                "jdbc:postgresql://%s:%s/%s"
                        .formatted(
                                env.getProperty("POSTGRES_HOST", "localhost"),
                                env.getProperty("POSTGRES_PORT", "5432"),
                                env.getProperty("POSTGRES_DB", "sona")));
        var dataSource = new DriverManagerDataSource(
                url, env.getProperty("POSTGRES_USER", "sona"), env.getProperty("POSTGRES_PASSWORD", ""));
        var settings = Binder.get(env)
                .bind("sona.dispute-search", DisputeSearchProperties.class)
                .orElseThrow(() -> new IllegalStateException("sona.dispute-search 설정이 없습니다"));
        return new DisputeSearchConfiguration()
                .disputeSearchService(
                        new NamedParameterJdbcTemplate(dataSource),
                        RestClient.builder(),
                        settings,
                        env.getRequiredProperty("sona.embedding.model"),
                        env.getRequiredProperty("sona.embedding.dimensions", Integer.class),
                        env.getProperty("sona.embedding.api-key", ""));
    }

    /** 실행 조건 기록용: DB 주소에서 비밀번호 없이 호스트·포트·DB 이름만 */
    public static String describe(Environment env) {
        return env.getProperty(
                "bench.db.url",
                "%s:%s/%s"
                        .formatted(
                                env.getProperty("POSTGRES_HOST", "localhost"),
                                env.getProperty("POSTGRES_PORT", "5432"),
                                env.getProperty("POSTGRES_DB", "sona")));
    }
}
