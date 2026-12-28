package com.ycr.framework.idempotent.integration;

import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.TenantContext;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.core.exception.BizException;
import com.ycr.framework.idempotent.annotation.Idempotent;
import com.ycr.framework.idempotent.aop.IdempotentAspect;
import com.ycr.framework.idempotent.autoconfigure.IdempotentAutoConfiguration;
import com.ycr.framework.idempotent.exception.IdempotentException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.api.RedissonClient;
import org.springframework.test.util.AopTestUtils;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 幂等能力端到端集成测试：真实 Boot 自动装配 + 真实 Spring 代理 + 真实 Redis 7.4。
 *
 * @author ycr
 */
@EnabledIfEnvironmentVariable(named = "YCR_REDIS_INTEGRATION_TESTS", matches = "true")
@SpringBootTest(
        classes = IdempotentRedisIntegrationTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE
)
class IdempotentRedisIntegrationTest {

    private static final String KEY_PREFIX = "ycr:test:idempotent:" + UUID.randomUUID();
    private static final String PRIMARY_APP_NAME = "ycr-idempotent-app-a";

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private RedissonClient redissonClient;

    @Autowired
    private ControllableTransactionManager transactionManager;

    @Autowired
    private IdempotentProbeService probeService;

    @Autowired
    private BlockingService blockingService;

    @Autowired
    private OuterTransactionService outerTransactionService;

    @Autowired
    private CrossProxyFacadeService crossProxyFacadeService;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        var uri = java.net.URI.create(requiredEnvironmentVariable("YCR_TEST_REDIS_ADDRESS"));
        registry.add("spring.data.redis.host", uri::getHost);
        registry.add("spring.data.redis.port", () -> uri.getPort() > 0 ? uri.getPort() : 6379);
        registry.add("spring.data.redis.ssl.enabled", () -> "rediss".equalsIgnoreCase(uri.getScheme()));
        registry.add("spring.data.redis.password", () -> System.getenv("YCR_TEST_REDIS_PASSWORD"));
        registry.add("spring.application.name", () -> PRIMARY_APP_NAME);
        registry.add("ycr.idempotent.key-prefix", () -> KEY_PREFIX);
        registry.add("ycr.idempotent.enabled", () -> "true");
    }

    @BeforeEach
    void setUp() {
        transactionManager.reset();
        clearThreadLocals();
        redissonClient.getKeys().deleteByPattern(KEY_PREFIX + ":*");
    }

    @AfterEach
    void tearDown() {
        transactionManager.reset();
        clearThreadLocals();
        redissonClient.getKeys().deleteByPattern(KEY_PREFIX + ":*");
    }

    @Test
    @DisplayName("真实Boot自动装配与Spring代理应将Idempotent切面置于事务外层")
    void bootAutoConfigurationShouldWireRealSpringProxyAndOrder() {
        assertThat(applicationContext.getBeansOfType(IdempotentAspect.class)).hasSize(1);
        assertThat(AopUtils.isAopProxy(probeService)).isTrue();
        assertThat(AopUtils.isAopProxy(blockingService)).isTrue();
        assertThat(AopUtils.isAopProxy(outerTransactionService)).isTrue();
        assertThat(AopUtils.isAopProxy(crossProxyFacadeService)).isTrue();

        String orderId = "ord-order-check-" + UUID.randomUUID();
        AtomicBoolean txActiveInsideMethod = new AtomicBoolean(false);
        AtomicBoolean keyAlreadyInRedisInsideMethod = new AtomicBoolean(false);

        probeService.sameProxyTransactionalProbe(orderId, () -> {
            txActiveInsideMethod.set(TransactionSynchronizationManager.isActualTransactionActive());
            keyAlreadyInRedisInsideMethod.set(!listKeysUnderPrefix().isEmpty());
        });

        assertThat(txActiveInsideMethod.get()).isTrue();
        assertThat(keyAlreadyInRedisInsideMethod.get()).isTrue();
    }

    @Test
    @DisplayName("A6三种来源在真实Redis上应满足应用/租户/主体/操作隔离、防明文与TTL过期放行")
    void a6ThreeSourcesShouldEnforceIsolationNoPlaintextAndTtlOnRealRedis() throws Exception {
        // 1. SpEL 来源：同请求拦截、TTL 过期后放行、不落明文
        String spelSecret = "spel-secret-" + UUID.randomUUID();
        bindTrustedContext(10L, 1001L);
        assertThat(probeService.submitBySpel(spelSecret)).isEqualTo("spel:" + spelSecret);
        assertThatThrownBy(() -> probeService.submitBySpel(spelSecret))
                .isInstanceOf(IdempotentException.class);

        // 租户/主体/操作隔离
        bindTrustedContext(20L, 1001L);
        assertThat(probeService.submitBySpel(spelSecret)).isEqualTo("spel:" + spelSecret);
        bindTrustedContext(10L, 1002L);
        assertThat(probeService.submitBySpel(spelSecret)).isEqualTo("spel:" + spelSecret);
        bindTrustedContext(10L, 1001L);
        assertThat(probeService.submitBySpelOtherOp(spelSecret)).isEqualTo("spel-other:" + spelSecret);

        // 跨应用 spring.application.name 隔离（共享同一真实 Redis 7.4 与相同 keyPrefix）
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(IdempotentAutoConfiguration.class))
                .withUserConfiguration(SecondaryProxyConfig.class)
                .withBean(RedissonClient.class, () -> redissonClient, bd -> bd.setDestroyMethodName(""))
                .withPropertyValues(
                        "spring.application.name=ycr-idempotent-app-b",
                        "ycr.idempotent.key-prefix=" + KEY_PREFIX)
                .run(secondaryContext -> {
                    IdempotentProbeService appBProxy = secondaryContext.getBean(IdempotentProbeService.class);
                    assertThat(AopUtils.isAopProxy(appBProxy)).isTrue();
                    assertThat(appBProxy.submitBySpel(spelSecret)).isEqualTo("spel:" + spelSecret);
                    assertThatThrownBy(() -> appBProxy.submitBySpel(spelSecret))
                            .isInstanceOf(IdempotentException.class);
                });

        // 2. Idempotency-Key 请求头来源：去重、隔离、超长 128 拒绝
        assertThat(redissonClient.isShutdown()).isFalse();
        String headerSecret = "hdr-secret-" + UUID.randomUUID();
        bindTrustedContext(10L, 1001L);
        bindHttpRequest("POST", "/api/v1/orders", headerSecret);
        assertThat(probeService.submitWithoutExplicitKey()).isEqualTo("no-arg-ok");
        assertThatThrownBy(() -> probeService.submitWithoutExplicitKey())
                .isInstanceOf(IdempotentException.class);

        bindTrustedContext(20L, 1001L);
        assertThat(probeService.submitWithoutExplicitKey()).isEqualTo("no-arg-ok");
        bindTrustedContext(10L, 1002L);
        assertThat(probeService.submitWithoutExplicitKey()).isEqualTo("no-arg-ok");

        bindHttpRequest("POST", "/api/v1/orders", "x".repeat(129));
        assertThatThrownBy(() -> probeService.submitWithoutExplicitKey())
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).getCode())
                .isEqualTo("400");
        RequestContextHolder.resetRequestAttributes();

        // 3. 自动指纹来源：白名单标量/枚举/时间/简单 Record + 排除 Servlet 请求响应
        String fpSecret = "fp-secret-" + UUID.randomUUID();
        bindTrustedContext(10L, 1001L);
        OrderRecord rec1 = new OrderRecord(fpSecret, new BigDecimal("99.0"), OrderStatus.PAID, LocalDate.of(2026, 12, 27));
        OrderRecord rec2 = new OrderRecord(fpSecret, new BigDecimal("99.00"), OrderStatus.PAID, LocalDate.of(2026, 12, 27));
        assertThat(probeService.submitByAutoFingerprint(
                new MockHttpServletRequest("POST", "/api/fp"), new MockHttpServletResponse(), rec1))
                .isEqualTo("fp:" + fpSecret);
        assertThatThrownBy(() -> probeService.submitByAutoFingerprint(
                new MockHttpServletRequest("POST", "/api/fp"), new MockHttpServletResponse(), rec2))
                .isInstanceOf(IdempotentException.class);

        bindTrustedContext(20L, 1001L);
        assertThat(probeService.submitByAutoFingerprint(
                new MockHttpServletRequest(), new MockHttpServletResponse(), rec1)).isEqualTo("fp:" + fpSecret);
        bindTrustedContext(10L, 1002L);
        assertThat(probeService.submitByAutoFingerprint(
                new MockHttpServletRequest(), new MockHttpServletResponse(), rec1)).isEqualTo("fp:" + fpSecret);

        // 验证 Redis 中真实键不含任何业务明文
        List<String> keys = listKeysUnderPrefix();
        assertThat(keys).isNotEmpty();
        assertThat(keys).allSatisfy(key -> {
            assertThat(key).doesNotContain(spelSecret);
            assertThat(key).doesNotContain(headerSecret);
            assertThat(key).doesNotContain(fpSecret);
            assertThat(key).doesNotContain(PRIMARY_APP_NAME);
        });

        // TTL=1s 过期后再次提交应放行
        Thread.sleep(1_200);
        bindTrustedContext(10L, 1001L);
        assertThat(probeService.submitBySpel(spelSecret)).isEqualTo("spel:" + spelSecret);
    }

    @Test
    @DisplayName("旧请求异常不得删除超时后新请求持有的幂等键")
    void expiredOwnerFailureShouldNotDeleteReplacementOwner() throws Exception {
        // 仅从目标实例读取同步信号，所有业务调用仍必须经过 Spring 代理。
        BlockingService target = AopTestUtils.getTargetObject(blockingService);
        target.reset();
        String requestId = UUID.randomUUID().toString();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> expiredOwner = executor.submit(() -> blockingService.submit(requestId));
            assertThat(target.firstEntered.await(5, TimeUnit.SECONDS)).isTrue();

            Thread.sleep(1_200);
            Future<String> replacementOwner = executor.submit(() -> blockingService.submit(requestId));
            assertThat(target.secondEntered.await(5, TimeUnit.SECONDS)).isTrue();

            target.releaseFirst.countDown();
            assertThatThrownBy(() -> get(expiredOwner))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("first request failed");

            assertThatThrownBy(() -> blockingService.submit(requestId))
                    .isInstanceOf(IdempotentException.class);

            target.releaseSecond.countDown();
            assertThat(replacementOwner.get(5, TimeUnit.SECONDS)).isEqualTo("ok");
        } finally {
            target.releaseFirst.countDown();
            target.releaseSecond.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("SpEL失败与无显式键的复杂参数应在写Redis前拒绝且不回退")
    void spelFailureAndComplexArgsWithoutExplicitKeyShouldRejectWithoutWritingRedis() {
        bindTrustedContext(10L, 1001L);
        bindHttpRequest("POST", "/api/reject", "fallback-must-not-be-used");

        assertThatThrownBy(() -> probeService.submitBySpel(null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> probeService.submitBySpel("   "))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> probeService.submitWithBrokenSpel("x"))
                .isInstanceOf(IllegalStateException.class);

        RequestContextHolder.resetRequestAttributes();
        assertThatThrownBy(() -> probeService.submitComplexDto(new ComplexDto("d1")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> probeService.submitCollection(List.of("a", "b")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> probeService.submitStream(
                new ByteArrayInputStream("data".getBytes(StandardCharsets.UTF_8))))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> probeService.submitMultipart(
                new MockMultipartFile("f", "a.txt", "text/plain", new byte[]{1})))
                .isInstanceOf(IllegalStateException.class);

        // 匿名无稳定依据拒绝
        clearThreadLocals();
        assertThatThrownBy(() -> probeService.submitWithoutExplicitKey())
                .isInstanceOf(IllegalStateException.class);

        assertThat(listKeysUnderPrefix()).isEmpty();

        // 提供 Idempotency-Key 后允许复杂 DTO 正常执行并占位
        bindTrustedContext(10L, 1001L);
        bindHttpRequest("POST", "/api/dto", "explicit-hdr-" + UUID.randomUUID());
        assertThat(probeService.submitComplexDto(new ComplexDto("d1"))).isEqualTo("dto:d1");
        assertThat(listKeysUnderPrefix()).hasSize(1);
    }

    @Test
    @DisplayName("外层事务回滚释放、提交保留、UNKNOWN或无同步保留，同代理与跨代理提交异常不得当回滚")
    void outerTransactionAndInnerCommitFailureSemanticsShouldHoldOnRealSpringProxy() {
        bindTrustedContext(10L, 1001L);

        // 1. 外层事务回滚：内层成功占位后外层抛异常 -> afterCompletion(ROLLED_BACK) 条件释放 -> 立即重试成功
        String rollbackKey = "tx-outer-rb-" + UUID.randomUUID();
        assertThatThrownBy(() -> outerTransactionService.callIdempotentThenRollback(rollbackKey))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("outer rollback");
        assertThat(probeService.submitLongTtl(rollbackKey)).isEqualTo("long:" + rollbackKey);

        // 2. 外层事务提交：保留幂等键 -> 立即重试被拦截
        String commitKey = "tx-outer-commit-" + UUID.randomUUID();
        assertThat(outerTransactionService.callIdempotentAndCommit(commitKey)).isEqualTo("long:" + commitKey);
        assertThatThrownBy(() -> probeService.submitLongTtl(commitKey))
                .isInstanceOf(IdempotentException.class);

        // 3. 外层事务提交失败（STATUS_UNKNOWN）：保留幂等键 -> 立即重试被拦截
        String unknownKey = "tx-outer-unknown-" + UUID.randomUUID();
        transactionManager.setFailOnCommit(true);
        assertThatThrownBy(() -> outerTransactionService.callIdempotentAndCommit(unknownKey))
                .isInstanceOf(TransactionSystemException.class);
        transactionManager.reset();
        assertThatThrownBy(() -> probeService.submitLongTtl(unknownKey))
                .isInstanceOf(IdempotentException.class);

        // 4. 外层事务未启用同步回调（无法登记）：即使外层回滚也保守保留至 TTL
        String noSyncKey = "tx-outer-nosync-" + UUID.randomUUID();
        transactionManager.setDisableSynchronizationOnly(true);
        assertThatThrownBy(() -> outerTransactionService.callIdempotentThenRollback(noSyncKey))
                .isInstanceOf(IllegalStateException.class);
        transactionManager.reset();
        assertThatThrownBy(() -> probeService.submitLongTtl(noSyncKey))
                .isInstanceOf(IdempotentException.class);

        // 5. 同代理内部新开事务提交失败：不得当作确认回滚，保守保留至 TTL
        String sameProxyCommitFailKey = "tx-same-commit-fail-" + UUID.randomUUID();
        transactionManager.setFailOnCommit(true);
        assertThatThrownBy(() -> probeService.sameProxyTransactionalLongTtl(sameProxyCommitFailKey, false))
                .isInstanceOf(TransactionSystemException.class);
        transactionManager.reset();
        assertThatThrownBy(() -> probeService.sameProxyTransactionalLongTtl(sameProxyCommitFailKey, false))
                .isInstanceOf(IdempotentException.class);

        // 6. 同代理内部新开事务业务异常回滚：正常按 ownerToken 释放，立即重试成功
        String sameProxyBizRollbackKey = "tx-same-biz-rb-" + UUID.randomUUID();
        assertThatThrownBy(() -> probeService.sameProxyTransactionalLongTtl(sameProxyBizRollbackKey, true))
                .isInstanceOf(IllegalStateException.class);
        assertThat(probeService.sameProxyTransactionalLongTtl(sameProxyBizRollbackKey, false))
                .isEqualTo("tx-ok:" + sameProxyBizRollbackKey);

        // 7. 跨代理提交异常：不得当作确认回滚，保守保留至 TTL
        String crossProxyCommitFailKey = "tx-cross-commit-fail-" + UUID.randomUUID();
        transactionManager.setFailOnCommit(true);
        assertThatThrownBy(() -> crossProxyFacadeService.submitViaInnerTxProxy(crossProxyCommitFailKey))
                .isInstanceOf(TransactionSystemException.class);
        transactionManager.reset();
        assertThatThrownBy(() -> crossProxyFacadeService.submitViaInnerTxProxy(crossProxyCommitFailKey))
                .isInstanceOf(IdempotentException.class);
    }

    private List<String> listKeysUnderPrefix() {
        List<String> matched = new ArrayList<>();
        String prefixWithColon = KEY_PREFIX + ":";
        for (String key : redissonClient.getKeys().getKeys()) {
            if (key.startsWith(prefixWithColon)) {
                matched.add(key);
            }
        }
        return matched;
    }

    private void bindTrustedContext(Long tenantId, Long userId) {
        TenantContextHolder.clear();
        UserContextHolder.clear();
        TenantContext tenant = new TenantContext();
        tenant.setTenantId(tenantId);
        TenantContextHolder.set(tenant);

        UserContext user = new UserContext();
        user.setUserId(userId);
        user.setTenantId(tenantId);
        UserContextHolder.set(user);
    }

    private void bindHttpRequest(String method, String uri, String idempotencyKey) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        if (idempotencyKey != null) {
            request.addHeader("Idempotency-Key", idempotencyKey);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private void clearThreadLocals() {
        UserContextHolder.clear();
        TenantContextHolder.clear();
        RequestContextHolder.resetRequestAttributes();
    }

    private static String get(Future<String> future) throws Exception {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw exception;
        }
    }

    private static String requiredEnvironmentVariable(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " must be configured when Redis integration tests are enabled");
        }
        return value;
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EnableTransactionManagement
    @Import(IntegrationConfig.class)
    static class TestApplication {
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class IntegrationConfig {

        @Bean
        ControllableTransactionManager transactionManager(
                List<org.springframework.transaction.TransactionExecutionListener> listeners) {
            var manager = new ControllableTransactionManager();
            listeners.forEach(manager::addListener);
            return manager;
        }

        @Bean
        IdempotentProbeService idempotentProbeService() {
            return new IdempotentProbeService();
        }

        @Bean
        BlockingService blockingService() {
            return new BlockingService();
        }

        @Bean
        OuterTransactionService outerTransactionService(IdempotentProbeService probeService) {
            return new OuterTransactionService(probeService);
        }

        @Bean
        InnerTransactionalWorker innerTransactionalWorker() {
            return new InnerTransactionalWorker();
        }

        @Bean
        CrossProxyFacadeService crossProxyFacadeService(InnerTransactionalWorker worker) {
            return new CrossProxyFacadeService(worker);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAspectJAutoProxy
    static class SecondaryProxyConfig {

        @Bean
        IdempotentProbeService secondaryProbeService() {
            return new IdempotentProbeService();
        }
    }

    static class ControllableTransactionManager extends AbstractPlatformTransactionManager {

        private volatile boolean failOnCommit;
        private volatile boolean disableSynchronizationOnly;

        void reset() {
            this.failOnCommit = false;
            this.disableSynchronizationOnly = false;
            setTransactionSynchronization(SYNCHRONIZATION_ALWAYS);
        }

        void setFailOnCommit(boolean failOnCommit) {
            this.failOnCommit = failOnCommit;
        }

        void setDisableSynchronizationOnly(boolean disableSynchronizationOnly) {
            this.disableSynchronizationOnly = disableSynchronizationOnly;
            setTransactionSynchronization(disableSynchronizationOnly ? SYNCHRONIZATION_NEVER : SYNCHRONIZATION_ALWAYS);
        }

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected boolean isExistingTransaction(Object transaction) {
            return TransactionSynchronizationManager.hasResource(this);
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            TransactionSynchronizationManager.bindResource(this, transaction);
            if (disableSynchronizationOnly) {
                TransactionSynchronizationManager.setActualTransactionActive(true);
            }
        }

        @Override
        protected Object doSuspend(Object transaction) {
            return TransactionSynchronizationManager.unbindResource(this);
        }

        @Override
        protected void doResume(Object transaction, Object suspendedResources) {
            TransactionSynchronizationManager.bindResource(this, suspendedResources);
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            if (failOnCommit) {
                throw new TransactionSystemException("simulated commit failure");
            }
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            // 确认回滚
        }

        @Override
        protected void doCleanupAfterCompletion(Object transaction) {
            if (TransactionSynchronizationManager.hasResource(this)) {
                TransactionSynchronizationManager.unbindResource(this);
            }
            if (disableSynchronizationOnly) {
                TransactionSynchronizationManager.setActualTransactionActive(false);
            }
        }
    }

    enum OrderStatus {
        PAID
    }

    record OrderRecord(String orderNo, BigDecimal amount, OrderStatus status, LocalDate bizDate) {
    }

    static class ComplexDto {
        private final String code;

        ComplexDto(String code) {
            this.code = code;
        }

        public String getCode() {
            return code;
        }
    }

    public static class IdempotentProbeService {

        @Idempotent(key = "#orderId", timeout = 1, unit = TimeUnit.SECONDS)
        public String submitBySpel(String orderId) {
            return "spel:" + orderId;
        }

        @Idempotent(key = "#orderId", timeout = 1, unit = TimeUnit.SECONDS)
        public String submitBySpelOtherOp(String orderId) {
            return "spel-other:" + orderId;
        }

        @Idempotent(key = "#broken + ", timeout = 1, unit = TimeUnit.SECONDS)
        public String submitWithBrokenSpel(String orderId) {
            return orderId;
        }

        @Idempotent(timeout = 2, unit = TimeUnit.SECONDS)
        public String submitWithoutExplicitKey() {
            return "no-arg-ok";
        }

        @Idempotent(timeout = 2, unit = TimeUnit.SECONDS)
        public String submitByAutoFingerprint(HttpServletRequest req, HttpServletResponse resp, OrderRecord record) {
            return "fp:" + record.orderNo();
        }

        @Idempotent(timeout = 2, unit = TimeUnit.SECONDS)
        public String submitComplexDto(ComplexDto dto) {
            return "dto:" + dto.getCode();
        }

        @Idempotent(timeout = 2, unit = TimeUnit.SECONDS)
        public String submitCollection(List<String> items) {
            return "list";
        }

        @Idempotent(timeout = 2, unit = TimeUnit.SECONDS)
        public String submitStream(InputStream in) {
            return "stream";
        }

        @Idempotent(timeout = 2, unit = TimeUnit.SECONDS)
        public String submitMultipart(MultipartFile file) {
            return "multipart";
        }

        @Idempotent(key = "#key", timeout = 10, unit = TimeUnit.SECONDS)
        public String submitLongTtl(String key) {
            return "long:" + key;
        }

        @Idempotent(key = "#orderId", timeout = 10, unit = TimeUnit.SECONDS)
        @Transactional
        public void sameProxyTransactionalProbe(String orderId, Runnable callback) {
            callback.run();
        }

        @Idempotent(key = "#orderId", timeout = 10, unit = TimeUnit.SECONDS)
        @Transactional
        public String sameProxyTransactionalLongTtl(String orderId, boolean failInBusiness) {
            if (failInBusiness) {
                throw new IllegalStateException("business failed");
            }
            return "tx-ok:" + orderId;
        }
    }

    public static class OuterTransactionService {

        private final IdempotentProbeService probeService;

        public OuterTransactionService(IdempotentProbeService probeService) {
            this.probeService = probeService;
        }

        @Transactional
        public String callIdempotentAndCommit(String key) {
            return probeService.submitLongTtl(key);
        }

        @Transactional
        public String callIdempotentThenRollback(String key) {
            probeService.submitLongTtl(key);
            throw new IllegalStateException("outer rollback");
        }
    }

    public static class InnerTransactionalWorker {

        @Transactional
        public String persist(String key) {
            return "persisted:" + key;
        }
    }

    public static class CrossProxyFacadeService {

        private final InnerTransactionalWorker worker;

        public CrossProxyFacadeService(InnerTransactionalWorker worker) {
            this.worker = worker;
        }

        @Idempotent(key = "#key", timeout = 10, unit = TimeUnit.SECONDS)
        public String submitViaInnerTxProxy(String key) {
            return worker.persist(key);
        }
    }

    public static class BlockingService {

        private volatile CountDownLatch firstEntered;
        private volatile CountDownLatch secondEntered;
        private volatile CountDownLatch releaseFirst;
        private volatile CountDownLatch releaseSecond;

        public BlockingService() {
            reset();
        }

        void reset() {
            this.firstEntered = new CountDownLatch(1);
            this.secondEntered = new CountDownLatch(1);
            this.releaseFirst = new CountDownLatch(1);
            this.releaseSecond = new CountDownLatch(1);
        }

        @Idempotent(key = "#requestId", timeout = 1, unit = TimeUnit.SECONDS)
        public String submit(String requestId) throws InterruptedException {
            if (firstEntered.getCount() > 0) {
                firstEntered.countDown();
                releaseFirst.await();
                throw new IllegalStateException("first request failed");
            }
            secondEntered.countDown();
            releaseSecond.await();
            return "ok";
        }
    }
}
