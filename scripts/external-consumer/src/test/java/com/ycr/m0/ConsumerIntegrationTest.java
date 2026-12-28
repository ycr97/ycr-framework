package com.ycr.m0;

import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.stp.StpLogic;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ycr.framework.auth.resolver.SaTokenUserContextResolver;
import com.ycr.framework.auth.session.SaTokenSessionManager;
import com.ycr.framework.context.enums.UserContextSource;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.context.resolver.UserContextResolveRequest;
import com.ycr.framework.core.model.R;
import com.ycr.framework.data.model.BaseDO;
import com.ycr.framework.log.util.LogJsonSupport;
import com.ycr.framework.security.annotation.RequireLogin;
import com.ycr.framework.security.annotation.RequirePermission;
import com.ycr.framework.storage.autoconfigure.StorageProperties;
import com.ycr.framework.storage.service.FileStorageService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.mybatis.spring.annotation.MapperScan;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ConsumerIntegrationTest.ProbeConfiguration.class)
@TestMethodOrder(OrderAnnotation.class)
class ConsumerIntegrationTest {

    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort
    int port;
    @Autowired
    ObjectMapper json;
    @Autowired
    RedissonClient redis;
    @Autowired
    ProbeMapper mapper;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    TransactionTemplate transactions;
    @Autowired
    Flyway flyway;
    @Autowired
    S3Client s3;
    @Autowired
    FileStorageService storage;
    @Autowired
    StorageProperties storageProperties;
    @Autowired
    LogJsonSupport logJson;
    @Autowired
    Environment env;

    @Test
    void healthJsonValidationAndLogMaskingWorkTogether() throws Exception {
        var health = request("GET", "/actuator/health", null, null);
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(json.readTree(health.body()).get("status").stringValue()).isEqualTo("UP");

        var response = request("GET", "/probe/json", null, null);
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode result = json.readTree(response.body());
        assertThat(result.get("code").asInt()).isEqualTo(200);
        assertThat(result.get("data").get("large").stringValue()).isEqualTo("9007199254740992");
        assertThat(result.get("data").get("time").stringValue()).isEqualTo("2026-11-19 01:02:03");
        assertThat(response.headers().firstValue("X-Trace-Id")).isPresent();

        var invalid = request("POST", "/probe/validation", null, "{\"name\":\"\"}");
        assertThat(invalid.statusCode()).isEqualTo(400);
        assertThat(json.readTree(invalid.body()).get("code").asInt()).isEqualTo(400);
        assertThat(logJson.serialize(Map.of("password", "fixture-secret"), 500))
                .contains("password").doesNotContain("fixture-secret");
    }

    @Test
    void mysqlMigrationPaginationAuditFillAndRollbackWork() {
        assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).startsWith("8.4.");
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("1");
        assertThat(flyway.migrate().migrationsExecuted).isZero();

        UserContextHolder.set(identity("audit-user", Set.of()));
        try {
            transactions.executeWithoutResult(transaction -> {
                mapper.insert(new ProbeRecord(1L));
                mapper.insert(new ProbeRecord(2L));
                var page = mapper.selectPage(new Page<ProbeRecord>(1, 1), null);
                assertThat(page.getTotal()).isEqualTo(2);
                assertThat(page.getRecords()).hasSize(1);
                ProbeRecord stored = mapper.selectById(1L);
                assertThat(stored.getCreateUser()).isEqualTo(7L);
                assertThat(stored.getUpdateUser()).isEqualTo(7L);
                assertThat(stored.getCreateTime()).isNotNull();
                transaction.setRollbackOnly();
            });
            assertThat(mapper.selectCount(null)).isZero();
        } finally {
            UserContextHolder.clear();
        }
    }

    @Test
    void redisSessionsIsolateSameIdAndRevokeOnlyTheirOwnDomain() throws Exception {
        String staff = data(request("POST", "/api/admin/login", null, null)).get("token").stringValue();
        String customer = data(request("POST", "/api/app/login", null, null)).get("token").stringValue();

        assertThat(staff).isNotEqualTo(customer);
        assertThat(data(request("GET", "/api/admin/me", staff, null)).stringValue()).isEqualTo("employee");
        assertThat(data(request("GET", "/api/app/me", customer, null)).stringValue()).isEqualTo("customer");
        assertThat(request("GET", "/api/admin/me", customer, null).statusCode()).isEqualTo(401);
        assertThat(request("GET", "/api/app/me", staff, null).statusCode()).isEqualTo(401);
        assertThat(request("GET", "/api/admin/me", null, null).statusCode()).isEqualTo(401);
        assertThat(request("GET", "/api/admin/extra-permission", staff, null).statusCode()).isEqualTo(403);

        assertThat(request("POST", "/api/admin/logout", staff, null).statusCode()).isEqualTo(200);
        assertThat(request("GET", "/api/admin/me", staff, null).statusCode()).isEqualTo(401);
        assertThat(request("GET", "/api/app/me", customer, null).statusCode()).isEqualTo(200);
        assertThat(request("POST", "/api/app/logout", customer, null).statusCode()).isEqualTo(200);
        assertThat(request("GET", "/api/app/me", customer, null).statusCode()).isEqualTo(401);
    }

    @Test
    void s3PrivateObjectRoundTrip() throws Exception {
        var config = storageProperties.getS3();
        boolean local = env.getProperty("M0_CREATE_S3_BUCKET", Boolean.class, false);
        if (local) {
            s3.createBucket(request -> request.bucket(config.getBucket()));
        }
        byte[] content = "m0-probe".getBytes(StandardCharsets.UTF_8);
        var file = storage.upload(new ByteArrayInputStream(content), content.length, "probe.txt");
        try {
            assertThat(file.getUrl()).isBlank();
            assertThat(storage.exists(file.getPath())).isTrue();
            try (var downloaded = storage.download(file.getPath())) {
                assertThat(downloaded.readAllBytes()).isEqualTo(content);
            }
            if (!local) {
                try (var anonymous = S3Client.builder().endpointOverride(URI.create(config.getEndpoint()))
                        .region(Region.of(config.getRegion())).forcePathStyle(config.isPathStyleAccess())
                        .credentialsProvider(AnonymousCredentialsProvider.create()).build()) {
                    assertThatThrownBy(() -> anonymous.getObject(request -> request
                            .bucket(config.getBucket()).key(file.getPath())))
                            .isInstanceOfSatisfying(S3Exception.class,
                                    error -> assertThat(error.statusCode()).isIn(403, 404));
                }
            }
        } finally {
            assertThat(storage.delete(file.getPath())).isTrue();
        }
        assertThat(storage.exists(file.getPath())).isFalse();
    }

    @Test
    void validWechatNotificationIsVerifiedAndRetainsRawResponse() throws Exception {
        var notification = WechatSdkTest.signedNotification();
        var valid = send(notification.request(port, false));
        assertThat(valid.statusCode()).isEqualTo(200);
        assertThat(valid.body()).isEqualTo("SUCCESS");
        assertThat(send(notification.request(port, true)).statusCode()).isEqualTo(400);
    }

    @Test
    @Order(Integer.MAX_VALUE)
    void unavailableRedisClientDoesNotAuthorizeAnExistingToken() throws Exception {
        String staff = data(request("POST", "/api/admin/login", null, null)).get("token").stringValue();
        assertThat(request("GET", "/api/admin/me", staff, null).statusCode()).isEqualTo(200);
        redis.shutdown();
        assertThat(request("GET", "/api/admin/me", staff, null).statusCode()).isBetween(400, 599);
    }

    private JsonNode data(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body()).get("data");
    }

    private HttpResponse<String> request(String method, String path, String token, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        return send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.timeout(Duration.ofSeconds(15)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static UserContext identity(String name, Set<String> permissions) {
        var user = new UserContext();
        user.setUserId(7L);
        user.setUsername(name);
        user.setPermissions(permissions);
        return user;
    }

    @TestConfiguration(proxyBeanMethods = false)
    @MapperScan(basePackageClasses = ProbeMapper.class)
    static class ProbeConfiguration {

        private final StpLogic customers = new StpLogic("m0-customer");

        @Bean
        SaTokenUserContextResolver probeContextResolver(SaTokenSessionManager sessions, SaTokenConfig config) {
            return new SaTokenUserContextResolver(sessions, config) {
                @Override
                public UserContext resolve(UserContextResolveRequest request) {
                    if (!request.getRequest().getRequestURI().startsWith("/api/app/")) {
                        return super.resolve(request);
                    }
                    String bearer = request.getRequest().getHeader("Authorization");
                    if (bearer == null || !bearer.startsWith("Bearer ")) {
                        return null;
                    }
                    String token = bearer.substring("Bearer ".length());
                    if (customers.getLoginIdByToken(token) == null) {
                        return null;
                    }
                    var session = customers.getTokenSessionByToken(token, false);
                    UserContext user = session == null ? null
                            : session.getModel(SaTokenSessionManager.SESSION_KEY_USER_CONTEXT, UserContext.class);
                    if (user != null) {
                        user.setSource(UserContextSource.TOKEN.name());
                    }
                    return user;
                }
            };
        }

        @Bean
        ProbeController probeController(SaTokenSessionManager sessions) {
            return new ProbeController(sessions, customers);
        }
    }

    @RestController
    static class ProbeController {

        private final SaTokenSessionManager staff;
        private final StpLogic customers;

        ProbeController(SaTokenSessionManager staff, StpLogic customers) {
            this.staff = staff;
            this.customers = customers;
        }

        @GetMapping("/probe/json")
        public R<Map<String, ?>> json() {
            return R.ok(Map.of("large", 9007199254740992L, "time", LocalDateTime.of(2026, 11, 19, 1, 2, 3)));
        }

        @PostMapping("/probe/validation")
        public R<Input> validate(@RequestBody @Valid Input input) {
            return R.ok(input);
        }

        @PostMapping("/api/admin/login")
        public R<Map<String, String>> staffLogin() {
            return R.ok(Map.of("token", staff.login(identity("employee", Set.of("probe:read"))).getTokenValue()));
        }

        @PostMapping("/api/app/login")
        public R<Map<String, String>> customerLogin() {
            String token = customers.createLoginSession(7L);
            customers.getTokenSessionByToken(token, true)
                    .set(SaTokenSessionManager.SESSION_KEY_USER_CONTEXT, identity("customer", Set.of()));
            return R.ok(Map.of("token", token));
        }

        @GetMapping("/api/admin/me")
        @RequirePermission("probe:read")
        public R<String> staffMe() {
            return R.ok(UserContextHolder.get().getUsername());
        }

        @GetMapping("/api/admin/extra-permission")
        @RequirePermission("probe:extra")
        public R<String> extraPermission() {
            return R.ok("unreachable");
        }

        @GetMapping("/api/app/me")
        @RequireLogin
        public R<String> customerMe() {
            return R.ok(UserContextHolder.get().getUsername());
        }

        @PostMapping("/api/admin/logout")
        @RequireLogin
        public R<Void> staffLogout() {
            staff.logout();
            return R.ok();
        }

        @PostMapping("/api/app/logout")
        @RequireLogin
        public R<Void> customerLogout(@RequestHeader("Authorization") String bearer) {
            customers.logoutByTokenValue(bearer.substring("Bearer ".length()));
            return R.ok();
        }

        @PostMapping("/api/payment/wechat/notify/probe")
        public String notify(@RequestHeader("Wechatpay-Serial") String serial,
                             @RequestHeader("Wechatpay-Timestamp") String timestamp,
                             @RequestHeader("Wechatpay-Nonce") String nonce,
                             @RequestHeader("Wechatpay-Signature") String signature,
                             @RequestBody String rawBody) {
            return WechatSdkTest.verify(serial, timestamp, nonce, signature, rawBody);
        }
    }

    record Input(@NotBlank String name) {
    }
}

interface ProbeMapper extends BaseMapper<ProbeRecord> {
}

@TableName("probe_record")
class ProbeRecord extends BaseDO {
    @TableId
    private final Long id;

    ProbeRecord(Long id) {
        this.id = id;
    }

    public Long getId() {
        return id;
    }
}
