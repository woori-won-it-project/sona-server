package com.sona.api.dispute.search;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DisputeSearchProperties.class)
class DisputeSearchConfiguration {
    @Bean
    @Profile("!mock")
    DisputeSearchService disputeSearchService(
            NamedParameterJdbcTemplate jdbc,
            RestClient.Builder builder,
            DisputeSearchProperties settings,
            @Value("${sona.embedding.model}") String model,
            @Value("${sona.embedding.dimensions}") int dimensions,
            @Value("${sona.embedding.api-key:}") String apiKey) {
        var transport =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        var requestFactory = new JdkClientHttpRequestFactory(transport);
        requestFactory.setReadTimeout(Duration.ofSeconds(20));
        var client = builder.baseUrl("https://api.openai.com")
                .requestFactory(requestFactory)
                .build();
        var embeddings = new OpenAiDisputeEmbeddings(client, model, dimensions, apiKey);
        var repository = new DisputeSearchRepository(jdbc, settings);
        return new DefaultDisputeSearchService(
                query -> DisputeRanking.select(repository.rank(query, embeddings.embed(query)), settings));
    }

    @Bean
    @Profile("mock")
    DisputeSearchService mockDisputeSearchService() {
        var fixture = new DisputeHit(
                1L,
                "Cmock",
                DocKind.CASE,
                "모의 분쟁 자료",
                "https://example.invalid/mock-dispute",
                1,
                1L,
                "로컬 모의 근거",
                null,
                "모의 민원",
                null,
                null,
                null);
        return new DefaultDisputeSearchService(query -> List.of(fixture));
    }
}
