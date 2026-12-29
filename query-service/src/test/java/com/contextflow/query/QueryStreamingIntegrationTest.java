package com.contextflow.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.contextflow.query.event.QueryExecutedEvent;
import com.contextflow.query.service.AnswerCacheService;
import com.contextflow.query.service.EmbeddingClient;
import com.contextflow.query.service.LlmStreamingService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * Asks questions over HTTP against real Postgres (with the real migrations) and real Redis.
 * Only the embedding worker, Kafka and the model provider are stand-ins.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@AutoConfigureObservability // tests disable metrics export by default
@SuppressWarnings("resource")
class QueryStreamingIntegrationTest {

    private static final String SECRET = "integration-test-secret-not-used-anywhere-else";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** How the fake provider behaves for the next call. */
    enum Provider { ANSWERS, REJECTS, DROPS_MID_ANSWER, HANGS_MID_ANSWER, HITS_LENGTH_LIMIT }

    static volatile Provider provider = Provider.ANSWERS;
    static final List<String> promptsReceived = new CopyOnWriteArrayList<>();
    static final HttpServer PROVIDER = startProvider();

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:0.8.7-pg16");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", redis::getFirstMappedPort);
        registry.add("query.jwt-secret", () -> SECRET);
        registry.add("query.llm-mode", () -> "openai");
        registry.add("query.openai-api-key", () -> "fake");
        registry.add("query.openai-model", () -> "fake-model");
        registry.add("query.openai-base-url",
                () -> "http://127.0.0.1:" + PROVIDER.getAddress().getPort() + "/v1");
        registry.add("query.answer-timeout-seconds", () -> 3);
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @MockBean
    private EmbeddingClient embeddingClient;

    @MockBean
    private KafkaTemplate<String, QueryExecutedEvent> kafkaTemplate;

    @SpyBean
    private AnswerCacheService cacheService;

    @Autowired
    private LlmStreamingService llmService;

    private final UUID tenant = UUID.randomUUID();

    @BeforeEach
    void setUp() throws Exception {
        if (Boolean.FALSE.equals(jdbc.queryForObject(
                "SELECT to_regclass('ingestion.document_chunks') IS NOT NULL", Boolean.class))) {
            jdbc.execute("CREATE EXTENSION IF NOT EXISTS vector; CREATE SCHEMA ingestion");
            Path migrations = Path.of("../ingestion-service/src/main/resources/db/migration");
            try (Stream<Path> files = Files.list(migrations)) {
                for (Path file : files.sorted().toList()) { // V1 to V9; V10 would need a numeric sort
                    jdbc.execute(Files.readString(file));
                }
            }
        }
        when(embeddingClient.embedQuery(anyString())).thenReturn(vector(1.0f));
        provider = Provider.ANSWERS;
        promptsReceived.clear();
    }

    @AfterAll
    static void stopProvider() {
        PROVIDER.stop(0);
    }

    // ── Streaming ─────────────────────────────────────────────────────────────

    @Test
    void answer_streamsSourcesTokensAndDone_andTheResponseEndsCleanly() throws Exception {
        addDocument(tenant, "refunds.txt", "Refunds take 5 days.");

        List<Event> events = ask(tenant, "How long do refunds take?");

        assertThat(events).extracting(Event::name).startsWith("sources").endsWith("token", "done");
        JsonNode sources = events.get(0).data();
        assertThat(sources.get("model").asText()).isEqualTo("fake-model");
        assertThat(sources.get("cached").asBoolean()).isFalse();
        assertThat(sources.at("/chunks/0/filename").asText()).isEqualTo("refunds.txt");
        assertThat(text(events)).isEqualTo("answer 1");
    }

    @Test
    void providerRejects_userGetsAnErrorWithoutInternalDetails() throws Exception {
        addDocument(tenant, "a.txt", "text");
        provider = Provider.REJECTS;

        List<Event> events = ask(tenant, "q");

        assertThat(events).extracting(Event::name).containsExactly("sources", "error");
        assertThat(events.get(1).data().get("message").asText()).doesNotContain("provider-internal-detail");
    }

    @Test
    void providerDropsMidAnswer_userGetsAnError_andThePartIsNotCached() throws Exception {
        addDocument(tenant, "a.txt", "text");
        provider = Provider.DROPS_MID_ANSWER;
        assertThat(ask(tenant, "q")).last().extracting(Event::name).isEqualTo("error");

        provider = Provider.ANSWERS;
        assertThat(isCached(ask(tenant, "q"))).isFalse();
    }

    @Test
    void providerHangsMidAnswer_userGetsAnErrorAtTheTimeLimit() throws Exception {
        addDocument(tenant, "a.txt", "text");
        provider = Provider.HANGS_MID_ANSWER;

        assertThat(ask(tenant, "q")).last().extracting(Event::name).isEqualTo("error");
    }

    @Test
    void answerCutAtLengthLimit_isShownButNotCached() throws Exception {
        addDocument(tenant, "a.txt", "text");
        provider = Provider.HITS_LENGTH_LIMIT;
        assertThat(ask(tenant, "q")).last().extracting(Event::name).isEqualTo("done");

        assertThat(isCached(ask(tenant, "q"))).isFalse();
    }

    @Test
    void timeLimit_includesTheWaitForAFreeWorker_andEndedQuestionsAreSkipped() throws Exception {
        addDocument(tenant, "a.txt", "text");
        when(embeddingClient.embedQuery(anyString())).thenAnswer(call -> {
            Thread.sleep(4000); // longer than the limit of 3 seconds
            return vector(1.0f);
        });

        // Two more than the 10 worker threads
        ExecutorService clients = Executors.newFixedThreadPool(12);
        List<CompletableFuture<Long>> questions = IntStream.range(0, 12).mapToObj(i -> CompletableFuture.supplyAsync(() -> {
            long start = System.nanoTime();
            try {
                assertThat(ask(tenant, "q")).extracting(Event::name).containsExactly("error");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return (System.nanoTime() - start) / 1_000_000;
        }, clients)).toList();

        assertThat(questions.stream().map(CompletableFuture::join)).allMatch(ms -> ms < 5000);
        Thread.sleep(2000); // the first ten finish and the workers reach the other two
        verify(embeddingClient, times(10)).embedQuery(anyString());
        assertThat(promptsReceived).isEmpty();
        clients.shutdown();
    }

    // ── Search ────────────────────────────────────────────────────────────────

    @Test
    void largeTenantCloserToTheQuestion_doesNotHideASmallTenantsDocuments() throws Exception {
        addChunks(UUID.randomUUID(), 6000, 0.1);
        addChunks(tenant, 3000, 5); // with fewer, PostgreSQL would not have used the old vector index
        jdbc.execute("ANALYZE ingestion.document_chunks, ingestion.documents");

        List<Event> events = ask(tenant, "q");

        assertThat(events.get(0).data().get("chunks")).hasSize(5);
    }

    // ── Cache ─────────────────────────────────────────────────────────────────

    @Test
    void sameQuestionAgain_isServedFromCacheWithTheSameSources() throws Exception {
        addDocument(tenant, "refunds.txt", "Refunds take 5 days.");
        List<Event> first = ask(tenant, "q");
        List<Event> second = ask(tenant, "q");

        assertThat(isCached(second)).isTrue();
        assertThat(text(second)).isEqualTo(text(first));
        assertThat(second.get(0).data().get("chunks")).isEqualTo(first.get(0).data().get("chunks"));
        assertThat(promptsReceived).hasSize(1);
    }

    @Test
    void newDocument_isUsedInsteadOfTheCachedAnswer() throws Exception {
        addDocument(tenant, "old.txt", "Refunds take 5 days.");
        ask(tenant, "q");
        addDocument(tenant, "new.txt", "Refunds now take 9 days.");

        List<Event> after = ask(tenant, "q");

        assertThat(isCached(after)).isFalse();
        assertThat(after.get(0).data().get("chunks")).hasSize(2);
        assertThat(promptsReceived.get(1)).contains("Refunds now take 9 days.");
    }

    @Test
    void deletedDocument_isNotServedFromTheCache() throws Exception {
        UUID document = addDocument(tenant, "secret.txt", "The code is 1234.");
        ask(tenant, "q");
        jdbc.update("DELETE FROM ingestion.document_chunks WHERE document_id = ?", document);

        List<Event> after = ask(tenant, "q");

        assertThat(after.get(0).data().get("chunks")).isEmpty();
        assertThat(text(after)).startsWith("I couldn't find relevant information");
    }

    @Test
    void cacheKey_includesTheModelSettings() throws Exception {
        addDocument(tenant, "a.txt", "text");
        ask(tenant, "q");

        assertThat(llmService.settingsId()).contains("fake-model", "http://127.0.0.1:");
        verify(cacheService).key(eq(tenant), eq(llmService.settingsId()), any(), anyString(), eq("q"));
    }

    // ── Isolation ─────────────────────────────────────────────────────────────

    @Test
    void anotherTenant_seesNeitherTheDocumentNorTheCachedAnswer() throws Exception {
        addDocument(tenant, "private.txt", "Tenant A only.");
        ask(tenant, "q");

        List<Event> other = ask(UUID.randomUUID(), "q");

        assertThat(other.get(0).data().get("chunks")).isEmpty();
        assertThat(isCached(other)).isFalse();
    }

    @Test
    void noToken_returns401() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(url())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"question\":\"q\"}")).build();

        assertThat(HTTP.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
    }

    @Test
    void prometheus_canReadMetricsWithoutAToken() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/actuator/prometheus")).build();

        assertThat(HTTP.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    record Event(String name, JsonNode data) {}

    /** Throws if the response is cut off before its proper end. */
    private List<Event> ask(UUID tenantId, String question) throws Exception {
        String token = Jwts.builder().subject(UUID.randomUUID().toString())
                .claim("tenantId", tenantId.toString()).claim("role", "VIEWER")
                .expiration(Date.from(Instant.now().plus(5, ChronoUnit.MINUTES)))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(url())
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        java.util.Map.of("question", question)))).build(), HttpResponse.BodyHandlers.ofString());

        List<Event> events = new ArrayList<>();
        for (String block : response.body().split("\n\n")) {
            String name = null;
            JsonNode data = null;
            for (String line : block.split("\n")) {
                if (line.startsWith("event:")) name = line.substring(6).trim();
                if (line.startsWith("data:")) data = JSON.readTree(line.substring(5));
            }
            if (name != null) events.add(new Event(name, data));
        }
        return events;
    }

    private URI url() {
        return URI.create("http://127.0.0.1:" + port + "/api/v1/query");
    }

    private static boolean isCached(List<Event> events) {
        return events.get(0).data().get("cached").asBoolean();
    }

    private static String text(List<Event> events) {
        StringBuilder text = new StringBuilder();
        events.stream().filter(e -> e.name().equals("token"))
                .forEach(e -> text.append(e.data().get("text").asText()));
        return text.toString();
    }

    private UUID addDocument(UUID tenantId, String filename, String content) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO ingestion.documents (id, tenant_id, uploaded_by, original_filename, s3_key, status) "
                + "VALUES (?, ?, ?, ?, 'key', 'COMPLETED')", id, tenantId, UUID.randomUUID(), filename);
        jdbc.update("INSERT INTO ingestion.document_chunks (document_id, tenant_id, chunk_index, content, embedding, page_number) "
                + "VALUES (?, ?, 0, ?, CAST(? AS vector), 1)",
                id, tenantId, content, java.util.Arrays.toString(vector(1.0f)));
        return id;
    }

    /** One document whose chunks lie around the question's vector; a larger spread is further away. */
    private void addChunks(UUID tenantId, int count, double spread) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO ingestion.documents (id, tenant_id, uploaded_by, original_filename, s3_key, status) "
                + "VALUES (?, ?, ?, 'many.txt', 'key', 'COMPLETED')", id, tenantId, UUID.randomUUID());
        jdbc.update("INSERT INTO ingestion.document_chunks (document_id, tenant_id, chunk_index, content, embedding) "
                + "SELECT ?, ?, n, 'text', (SELECT array_agg(CASE WHEN k = 1 THEN 1 ELSE random() * ? + n * 0 END) "
                + "FROM generate_series(1, 384) k)::vector FROM generate_series(1, ?) n", id, tenantId, spread, count);
    }

    private static float[] vector(float first) {
        float[] v = new float[384];
        v[0] = first;
        return v;
    }

    private static HttpServer startProvider() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r);
                t.setDaemon(true);
                return t;
            }));
            server.createContext("/v1/chat/completions", QueryStreamingIntegrationTest::provide);
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void provide(HttpExchange exchange) throws IOException {
        promptsReceived.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        Provider mode = provider;
        if (mode == Provider.REJECTS) {
            byte[] body = "{\"error\":\"provider-internal-detail\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
            return;
        }
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        write(out, "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"answer \"}}]}");
        if (mode == Provider.DROPS_MID_ANSWER) {
            exchange.close();
            return;
        }
        if (mode == Provider.HANGS_MID_ANSWER) {
            try {
                Thread.sleep(6000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
            return;
        }
        write(out, "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + promptsReceived.size() + "\"}}]}");
        write(out, "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\""
                + (mode == Provider.HITS_LENGTH_LIMIT ? "length" : "stop") + "\"}]}");
        write(out, "[DONE]");
        exchange.close();
    }

    private static void write(OutputStream out, String data) throws IOException {
        out.write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
