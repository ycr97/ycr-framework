package com.ycr.framework.idempotent.aop;

import com.ycr.framework.context.constant.YcrAspectOrder;
import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.TenantContext;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.core.exception.BizException;
import com.ycr.framework.idempotent.annotation.Idempotent;
import com.ycr.framework.idempotent.autoconfigure.IdempotentProperties;
import com.ycr.framework.idempotent.exception.IdempotentException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.HeuristicCompletionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * IdempotentAspect 真实织入行为单元测试（覆盖 V1.1.1 §2.2 与 §2.3）
 *
 * @author ycr
 */
class IdempotentAspectTest {

    @AfterEach
    void cleanUpThreadLocals() {
        UserContextHolder.clear();
        TenantContextHolder.clear();
        RequestContextHolder.resetRequestAttributes();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    private DemoService weave(RedissonClient client) {
        return weave(new IdempotentAspect(new IdempotentProperties(), client));
    }

    private DemoService weave(IdempotentAspect aspect) {
        AspectJProxyFactory factory = new AspectJProxyFactory(new DemoService());
        factory.addAspect(aspect);
        return factory.getProxy();
    }

    @SuppressWarnings("unchecked")
    private MockRedis mockRedisAllowingSet() {
        RedissonClient client = mock(RedissonClient.class);
        RBucket<Object> bucket = mock(RBucket.class);
        when(client.getBucket(anyString())).thenReturn((RBucket) bucket);
        when(bucket.trySet(any(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        return new MockRedis(client, bucket);
    }

    private void bindHttpRequest(String method, String uri, String idempotencyKey) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        if (idempotencyKey != null) {
            request.addHeader("Idempotency-Key", idempotencyKey);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private void bindTrustedContext(Long tenantId, Long userId) {
        TenantContextHolder.clear();
        UserContextHolder.clear();
        if (tenantId != null) {
            TenantContext tenant = new TenantContext();
            tenant.setTenantId(tenantId);
            TenantContextHolder.set(tenant);
        }
        if (userId != null) {
            UserContext user = new UserContext();
            user.setUserId(userId);
            user.setTenantId(tenantId);
            UserContextHolder.set(user);
        }
    }

    @Test
    @DisplayName("首次提交应放行并占位")
    void shouldMatchExpectedBehavior001() {
        MockRedis redis = mockRedisAllowingSet();
        DemoService proxy = weave(redis.client());

        assertEquals("ok", proxy.submit());
        verify(redis.bucket()).trySet(any(), eq(1L), eq(TimeUnit.SECONDS));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("重复提交应抛幂等异常且为业务码409")
    void shouldMatchExpectedBehavior002() {
        RedissonClient client = mock(RedissonClient.class);
        RBucket<Object> bucket = mock(RBucket.class);
        when(client.getBucket(anyString())).thenReturn((RBucket) bucket);
        when(bucket.trySet(any(), anyLong(), any(TimeUnit.class))).thenReturn(false);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        DemoService proxy = weave(new IdempotentAspect(new IdempotentProperties(), client, meterRegistry));

        IdempotentException ex = assertThrows(IdempotentException.class, proxy::submit);
        assertEquals("409", ex.getCode());
        assertEquals(409, ex.getHttpStatus());
        assertInstanceOf(BizException.class, ex);
        assertEquals(1.0, meterRegistry.counter("ycr.idempotent.rejected").count());
    }

    @Test
    @DisplayName("业务异常应释放键允许重试")
    void shouldMatchExpectedBehavior003() {
        MockRedis redis = mockRedisAllowingSet();
        DemoService proxy = weave(redis.client());

        assertThrows(IllegalStateException.class, proxy::boom);
        ArgumentCaptor<Object> token = ArgumentCaptor.forClass(Object.class);
        verify(redis.bucket()).trySet(token.capture(), eq(1L), eq(TimeUnit.SECONDS));
        verify(redis.bucket()).compareAndSet(token.getValue(), null);
    }

    @Test
    @DisplayName("SpEL键应参与幂等键隔离且不暴露明文")
    void shouldMatchExpectedBehavior004() {
        MockRedis redis = mockRedisAllowingSet();
        DemoService proxy = weave(redis.client());

        proxy.submitOrder("secret-order-o1");
        proxy.submitOrder("secret-order-o1");
        proxy.submitOrder("secret-order-o2");

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(redis.client(), times(3)).getBucket(keyCaptor.capture());
        List<String> keys = keyCaptor.getAllValues();
        assertTrue(keys.get(0).contains(":spel:"));
        assertEquals(keys.get(0), keys.get(1), "相同 SpEL 求值应生成一致的幂等键");
        assertNotEquals(keys.get(0), keys.get(2), "不同 SpEL 求值应生成不同的幂等键");
        assertFalse(keys.get(0).contains("secret-order-o1"), "幂等键不得暴露 SpEL 明文");
    }

    @Test
    @DisplayName("未显式配置请求键且有入参时应自动按参数摘要生成幂等键")
    void shouldFallbackToArgsFingerprintWhenKeyOmitted() {
        MockRedis redis = mockRedisAllowingSet();
        DemoService proxy = weave(redis.client());

        assertEquals("auto:order-99", proxy.autoSubmit("order-99"));

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(redis.client()).getBucket(keyCaptor.capture());
        assertTrue(keyCaptor.getValue().contains(":fp:"));
        assertFalse(keyCaptor.getValue().contains("order-99"), "自动指纹不得暴露参数明文");
    }

    @Test
    @DisplayName("未显式配置请求键且无入参无主体时应拒绝执行")
    void shouldRejectAnnotationWithoutExplicitKey() {
        RedissonClient client = mock(RedissonClient.class);
        DemoService proxy = weave(client);

        IllegalStateException exception = assertThrows(IllegalStateException.class, proxy::unsafeSubmit);

        assertEquals("@Idempotent.key 必须显式配置，避免同一方法的不同请求共用全局键", exception.getMessage());
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("SpEL优先于Idempotency-Key，且失败或为空时不得回退")
    void spelShouldTakePriorityAndNeverFallbackOnFailureOrBlank() {
        MockRedis redis = mockRedisAllowingSet();
        DemoService proxy = weave(redis.client());

        bindHttpRequest("POST", "/api/orders", "hdr-key-1");
        proxy.submitOrder("ORD-1");
        bindHttpRequest("POST", "/api/orders", "hdr-key-2");
        proxy.submitOrder("ORD-1");

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(redis.client(), times(2)).getBucket(keyCaptor.capture());
        assertEquals(keyCaptor.getAllValues().get(0), keyCaptor.getAllValues().get(1),
                "存在 SpEL 时应忽略 Idempotency-Key");
        assertTrue(keyCaptor.getAllValues().get(0).contains(":spel:"));

        // SpEL 求值为空/空白：即使有合法 Idempotency-Key 也不得回退
        RedissonClient untouchedClient = mock(RedissonClient.class);
        DemoService untouchedProxy = weave(untouchedClient);
        bindHttpRequest("POST", "/api/orders", "valid-header-key");

        IllegalStateException nullEx = assertThrows(IllegalStateException.class, () -> untouchedProxy.submitOrder(null));
        assertEquals("@Idempotent.key 求值结果不能为空", nullEx.getMessage());
        IllegalStateException blankEx = assertThrows(IllegalStateException.class, () -> untouchedProxy.submitOrder("   "));
        assertEquals("@Idempotent.key 求值结果不能为空", blankEx.getMessage());
        // SpEL 语法错误与求值异常均不得回退
        assertThrows(IllegalStateException.class, () -> untouchedProxy.invalidSpelSyntax("ORD-1"));
        assertThrows(IllegalStateException.class, () -> untouchedProxy.nestedSpelEval(null));
        // SpEL 返回任意 DTO 也不得回退或调用任意 DTO toString
        assertThrows(IllegalStateException.class, () -> untouchedProxy.spelReturningDto(new PlainDto("x")));
        verifyNoInteractions(untouchedClient);
    }

    @Test
    @DisplayName("Idempotency-Key应按摘要隔离、允许128字符上限并拒绝超长及控制字符")
    void idempotencyHeaderShouldRespectMaxLengthAndRejectInvalidValues() {
        MockRedis redis = mockRedisAllowingSet();
        DemoService proxy = weave(redis.client());

        String exact128 = "k".repeat(128);
        bindHttpRequest("POST", "/api/orders", exact128);
        assertEquals("unsafe", proxy.unsafeSubmit());

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(redis.client()).getBucket(keyCaptor.capture());
        assertTrue(keyCaptor.getValue().contains(":hdr:"));
        assertFalse(keyCaptor.getValue().contains(exact128), "请求头幂等键不得包含明文");

        // 超过 128 字符拒绝，不访问 Redis
        RedissonClient untouchedClient = mock(RedissonClient.class);
        DemoService untouchedProxy = weave(untouchedClient);
        bindHttpRequest("POST", "/api/orders", "k".repeat(129));
        BizException overlongEx = assertThrows(BizException.class, untouchedProxy::unsafeSubmit);
        assertEquals("400", overlongEx.getCode());
        assertEquals(400, overlongEx.getHttpStatus());

        // 含控制字符拒绝
        bindHttpRequest("POST", "/api/orders", "key\r\ninjected");
        BizException ctrlEx = assertThrows(BizException.class, untouchedProxy::unsafeSubmit);
        assertEquals("400", ctrlEx.getCode());
        verifyNoInteractions(untouchedClient);
    }

    @Test
    @DisplayName("三种键来源全部按应用名、可信租户、可信主体与操作隔离且忽略伪造裸头")
    void allThreeSourcesShouldIsolateByAppTenantPrincipalAndOperation() {
        // 1. SpEL：应用名 / 租户 / 主体 / 操作隔离
        String spelBase = captureKey("app-a", 10L, 1001L, null, p -> p.submitOrder("ORD-1"));
        String spelDiffApp = captureKey("app-b", 10L, 1001L, null, p -> p.submitOrder("ORD-1"));
        String spelDiffTenant = captureKey("app-a", 20L, 1001L, null, p -> p.submitOrder("ORD-1"));
        String spelDiffUser = captureKey("app-a", 10L, 1002L, null, p -> p.submitOrder("ORD-1"));
        String spelDiffOp = captureKey("app-a", 10L, 1001L, null, p -> p.submitOrderOtherOp("ORD-1"));

        assertNotEquals(spelBase, spelDiffApp);
        assertNotEquals(spelBase, spelDiffTenant);
        assertNotEquals(spelBase, spelDiffUser);
        assertNotEquals(spelBase, spelDiffOp);

        // 2. Idempotency-Key：四维隔离
        String hdrBase = captureKey("app-a", 10L, 1001L, "idem-1", DemoService::unsafeSubmit);
        String hdrDiffApp = captureKey("app-b", 10L, 1001L, "idem-1", DemoService::unsafeSubmit);
        String hdrDiffTenant = captureKey("app-a", 20L, 1001L, "idem-1", DemoService::unsafeSubmit);
        String hdrDiffUser = captureKey("app-a", 10L, 1002L, "idem-1", DemoService::unsafeSubmit);
        String hdrDiffOp = captureKey("app-a", 10L, 1001L, "idem-1", p -> p.autoSubmit("x"));

        assertNotEquals(hdrBase, hdrDiffApp);
        assertNotEquals(hdrBase, hdrDiffTenant);
        assertNotEquals(hdrBase, hdrDiffUser);
        assertNotEquals(hdrBase, hdrDiffOp);

        // 3. 自动指纹：四维隔离
        String fpBase = captureKey("app-a", 10L, 1001L, null, p -> p.autoSubmit("ORD-1"));
        String fpDiffApp = captureKey("app-b", 10L, 1001L, null, p -> p.autoSubmit("ORD-1"));
        String fpDiffTenant = captureKey("app-a", 20L, 1001L, null, p -> p.autoSubmit("ORD-1"));
        String fpDiffUser = captureKey("app-a", 10L, 1002L, null, p -> p.autoSubmit("ORD-1"));
        String fpDiffOp = captureKey("app-a", 10L, 1001L, null, p -> p.autoSubmitOther("ORD-1"));

        assertNotEquals(fpBase, fpDiffApp);
        assertNotEquals(fpBase, fpDiffTenant);
        assertNotEquals(fpBase, fpDiffUser);
        assertNotEquals(fpBase, fpDiffOp);

        // 4. 伪造 X-User-Id / X-Tenant-Id 裸头不得影响幂等键
        MockHttpServletRequest spoofReq = new MockHttpServletRequest("POST", "/api/orders");
        spoofReq.addHeader("X-User-Id", "9999");
        spoofReq.addHeader("X-Tenant-Id", "8888");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(spoofReq));
        bindTrustedContext(10L, 1001L);
        MockRedis r1 = mockRedisAllowingSet();
        weave(new IdempotentAspect(new IdempotentProperties(), r1.client(), null, "app-a")).submitOrder("ORD-1");

        MockHttpServletRequest cleanReq = new MockHttpServletRequest("POST", "/api/orders");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(cleanReq));
        bindTrustedContext(10L, 1001L);
        MockRedis r2 = mockRedisAllowingSet();
        weave(new IdempotentAspect(new IdempotentProperties(), r2.client(), null, "app-a")).submitOrder("ORD-1");

        ArgumentCaptor<String> c1 = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> c2 = ArgumentCaptor.forClass(String.class);
        verify(r1.client()).getBucket(c1.capture());
        verify(r2.client()).getBucket(c2.capture());
        assertEquals(c1.getValue(), c2.getValue(), "未验证的 X-User-Id/X-Tenant-Id 裸头不得参与隔离");
    }

    @Test
    @DisplayName("定长规范编码应防止跨字段与跨参数的分隔符拼接碰撞")
    void splicingCollisionShouldBePreventedAcrossFieldsAndArgs() {
        String pair1 = captureKey("app:a", 10L, 1001L, null, p -> p.twoStrings("a|b", "c"));
        String pair2 = captureKey("app:a", 10L, 1001L, null, p -> p.twoStrings("a", "b|c"));
        assertNotEquals(pair1, pair2, "不同切分位置的参数不得碰撞");

        String named1 = captureKey("a:b", 10L, 1001L, null, p -> p.namedOpA("c"));
        String named2 = captureKey("a", 10L, 1001L, null, p -> p.namedOpB("b:c"));
        assertNotEquals(named1, named2, "应用名、操作名与 SpEL 值之间不得发生拼接碰撞");
    }

    @Test
    @DisplayName("自动指纹应支持白名单标量、枚举、明确时间类型、简单Record并排除Servlet请求响应")
    void autoFingerprintShouldSupportWhitelistAndExcludeServletTypes() {
        UUID uuid = UUID.fromString("11111111-2222-3333-4444-555555555555");
        LocalDate date = LocalDate.of(2026, 12, 27);
        LocalDateTime dateTime = LocalDateTime.of(2026, 12, 27, 10, 30, 0);
        Instant instant = Instant.parse("2026-12-27T02:30:00Z");
        OffsetDateTime offsetDateTime = OffsetDateTime.of(dateTime, ZoneOffset.ofHours(8));
        ZonedDateTime zonedDateTime = offsetDateTime.toZonedDateTime();

        SimpleOrderRecord rec1 = new SimpleOrderRecord("ORD-1", new BigDecimal("10.0"), SampleStatus.PAID, date);
        SimpleOrderRecord rec2 = new SimpleOrderRecord("ORD-1", new BigDecimal("10.00"), SampleStatus.PAID, date);
        SimpleOrderRecord recDiff = new SimpleOrderRecord("ORD-2", new BigDecimal("10.00"), SampleStatus.PAID, date);

        MockHttpServletRequest req1 = new MockHttpServletRequest("POST", "/api/pay");
        req1.addHeader("X-Noise", "1");
        MockHttpServletRequest req2 = new MockHttpServletRequest("POST", "/api/pay");
        req2.addHeader("X-Noise", "2");

        String k1 = captureKey("app-a", null, null, null, p -> p.whitelistFingerprint(
                req1, new MockHttpServletResponse(), uuid, instant, dateTime, offsetDateTime, zonedDateTime, rec1));
        String k2 = captureKey("app-a", null, null, null, p -> p.whitelistFingerprint(
                req2, new MockHttpServletResponse(), uuid, instant, dateTime, offsetDateTime, zonedDateTime, rec2));
        String k3 = captureKey("app-a", null, null, null, p -> p.whitelistFingerprint(
                req1, new MockHttpServletResponse(), uuid, instant, dateTime, offsetDateTime, zonedDateTime, recDiff));

        assertTrue(k1.contains(":fp:"));
        assertEquals(k1, k2, "排除 Servlet 请求响应且 BigDecimal(10.0 与 10.00) 规范化等价");
        assertNotEquals(k1, k3, "即使 Record 重写固定 toString，不同字段值仍必须产生不同指纹");
    }

    @Test
    @DisplayName("文件、流、集合、数组与任意DTO无显式键时必须拒绝，提供显式键时放行")
    void complexArgsWithoutExplicitKeyShouldBeRejected() {
        RedissonClient untouchedClient = mock(RedissonClient.class);
        DemoService proxy = weave(untouchedClient);
        bindTrustedContext(10L, 1001L);

        assertThrows(IllegalStateException.class, () -> proxy.withDto(new PlainDto("o1")));
        assertThrows(IllegalStateException.class, () -> proxy.withCollection(List.of("a", "b")));
        assertThrows(IllegalStateException.class, () -> proxy.withMap(Map.of("k", "v")));
        assertThrows(IllegalStateException.class, () -> proxy.withBytes("abc".getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalStateException.class,
                () -> proxy.withStream(new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8))));
        assertThrows(IllegalStateException.class, () -> proxy.withFile(new File("demo.txt")));
        assertThrows(IllegalStateException.class,
                () -> proxy.withMultipart(new MockMultipartFile("file", "a.txt", "text/plain", new byte[]{1})));
        assertThrows(IllegalStateException.class,
                () -> proxy.withNestedComplexRecord(new ComplexRecord("n", List.of("a"))));
        verifyNoInteractions(untouchedClient);

        // 提供 Idempotency-Key 时允许携带复杂 DTO
        MockRedis redis = mockRedisAllowingSet();
        DemoService allowedProxy = weave(redis.client());
        bindHttpRequest("POST", "/api/dto", "hdr-allow-dto");
        assertEquals("dto:o1", allowedProxy.withDto(new PlainDto("o1")));
        verify(redis.bucket()).trySet(any(), eq(1L), eq(TimeUnit.SECONDS));

        // 提供显式 SpEL 时允许携带复杂 DTO
        assertEquals("spel-dto:o2", allowedProxy.withDtoAndSpel(new PlainDto("o2")));
    }

    @Test
    @DisplayName("匿名请求仅有Servlet对象或空参数时应拒绝，存在可信主体无参数时允许")
    void anonymousWithoutStableBasisShouldBeRejectedWhileTrustedPrincipalAllowed() {
        RedissonClient untouchedClient = mock(RedissonClient.class);
        DemoService proxy = weave(untouchedClient);

        assertThrows(IllegalStateException.class,
                () -> proxy.onlyServletArgs(new MockHttpServletRequest(), new MockHttpServletResponse()));
        assertThrows(IllegalStateException.class, () -> proxy.autoSubmit(null));
        verifyNoInteractions(untouchedClient);

        // 有可信主体（无参数）允许自动指纹
        bindTrustedContext(10L, 1001L);
        MockRedis redis = mockRedisAllowingSet();
        DemoService authedProxy = weave(redis.client());
        assertEquals("unsafe", authedProxy.unsafeSubmit());
        verify(redis.bucket()).trySet(any(), eq(1L), eq(TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("切面顺序应固定为500且位于Spring事务外层")
    void aspectOrderShouldBeOutsideSpringTransaction() {
        Order order = IdempotentAspect.class.getAnnotation(Order.class);
        assertNotNull(order);
        assertEquals(YcrAspectOrder.IDEMPOTENT, order.value());
        assertEquals(500, order.value());
        assertTrue(order.value() < Ordered.LOWEST_PRECEDENCE);
    }

    @Test
    @DisplayName("已存在外层事务时仅afterCompletion确认回滚才按ownerToken释放，提交/UNKNOWN/无法登记均保留")
    void outerTransactionSynchronizationShouldHandleRollbackCommitUnknownAndMissingSync() {
        // 1. 外层事务回滚（含内层成功或内层抛异常）：仅在 afterCompletion(ROLLED_BACK) 才释放
        MockRedis rollbackRedis = mockRedisAllowingSet();
        DemoService rollbackProxy = weave(rollbackRedis.client());
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();

        assertEquals("ok", rollbackProxy.submit());
        ArgumentCaptor<Object> rollbackToken = ArgumentCaptor.forClass(Object.class);
        verify(rollbackRedis.bucket()).trySet(rollbackToken.capture(), eq(1L), eq(TimeUnit.SECONDS));
        verify(rollbackRedis.bucket(), never()).compareAndSet(any(), any());

        List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
        assertEquals(1, syncs.size());
        syncs.get(0).afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        verify(rollbackRedis.bucket()).compareAndSet(rollbackToken.getValue(), null);
        cleanUpThreadLocals();

        // 2. 外层事务内抛异常但外层最终提交：catch 阶段不得释放，afterCompletion(COMMITTED) 保留
        MockRedis commitRedis = mockRedisAllowingSet();
        DemoService commitProxy = weave(commitRedis.client());
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();

        assertThrows(IllegalStateException.class, commitProxy::boom);
        verify(commitRedis.bucket(), never()).compareAndSet(any(), any());
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
        verify(commitRedis.bucket(), never()).compareAndSet(any(), any());
        cleanUpThreadLocals();

        // 3. 外层事务结束状态 STATUS_UNKNOWN：保留至 TTL 不释放
        MockRedis unknownRedis = mockRedisAllowingSet();
        DemoService unknownProxy = weave(unknownRedis.client());
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();

        assertEquals("ok", unknownProxy.submit());
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_UNKNOWN));
        verify(unknownRedis.bucket(), never()).compareAndSet(any(), any());
        cleanUpThreadLocals();

        // 4. 已存在外层事务但未开启同步回调（无法登记）：保守保留至 TTL 不释放
        MockRedis noSyncRedis = mockRedisAllowingSet();
        DemoService noSyncProxy = weave(noSyncRedis.client());
        TransactionSynchronizationManager.setActualTransactionActive(true);
        assertFalse(TransactionSynchronizationManager.isSynchronizationActive());

        assertThrows(IllegalStateException.class, noSyncProxy::boom);
        verify(noSyncRedis.bucket(), never()).compareAndSet(any(), any());
    }

    @Test
    @DisplayName("同代理内部新开事务提交失败、不回滚异常及跨代理提交异常均不得当确认回滚")
    void innerCommitFailureAndCrossProxyCommitExceptionShouldNotReleaseKey() {
        // 1. 同代理 @Transactional 提交失败（TransactionSystemException）-> 保留不释放
        MockRedis sameProxyCommitFail = mockRedisAllowingSet();
        DemoService p1 = weave(sameProxyCommitFail.client());
        assertThrows(TransactionSystemException.class, p1::transactionalCommitFailure);
        verify(sameProxyCommitFail.bucket(), never()).compareAndSet(any(), any());

        // 2. 同代理 @Transactional 抛出受检异常（默认配置不回滚即提交）-> 保留不释放
        MockRedis checkedExRedis = mockRedisAllowingSet();
        DemoService p2 = weave(checkedExRedis.client());
        assertThrows(IOException.class, p2::transactionalCheckedException);
        verify(checkedExRedis.bucket(), never()).compareAndSet(any(), any());

        // 3. 同代理 @Transactional 配置 noRollbackFor -> 保留不释放
        MockRedis noRollbackRedis = mockRedisAllowingSet();
        DemoService p3 = weave(noRollbackRedis.client());
        assertThrows(BizException.class, p3::transactionalNoRollbackBizException);
        verify(noRollbackRedis.bucket(), never()).compareAndSet(any(), any());

        // 4. 跨代理提交异常（直接抛出或被业务异常包装）-> 保留不释放
        MockRedis crossProxyDirect = mockRedisAllowingSet();
        DemoService p4 = weave(crossProxyDirect.client());
        assertThrows(HeuristicCompletionException.class, p4::crossProxyHeuristicCommitFailure);
        verify(crossProxyDirect.bucket(), never()).compareAndSet(any(), any());

        MockRedis crossProxyWrapped = mockRedisAllowingSet();
        DemoService p5 = weave(crossProxyWrapped.client());
        assertThrows(BizException.class, p5::crossProxyWrappedCommitFailure);
        verify(crossProxyWrapped.bucket(), never()).compareAndSet(any(), any());

        // 5. 同代理 @Transactional 普通 RuntimeException（确认回滚）-> 正常按 ownerToken 释放
        MockRedis txRollback = mockRedisAllowingSet();
        DemoService p6 = weave(txRollback.client());
        assertThrows(IllegalStateException.class, p6::transactionalBusinessFailure);
        ArgumentCaptor<Object> token = ArgumentCaptor.forClass(Object.class);
        verify(txRollback.bucket()).trySet(token.capture(), eq(1L), eq(TimeUnit.SECONDS));
        verify(txRollback.bucket()).compareAndSet(token.getValue(), null);
    }

    private String captureKey(String appName,
                              Long tenantId,
                              Long userId,
                              String idempotencyHeader,
                              java.util.function.Consumer<DemoService> invocation) {
        cleanUpThreadLocals();
        bindTrustedContext(tenantId, userId);
        if (idempotencyHeader != null) {
            bindHttpRequest("POST", "/api/test", idempotencyHeader);
        }
        MockRedis redis = mockRedisAllowingSet();
        DemoService proxy = weave(new IdempotentAspect(new IdempotentProperties(), redis.client(), null, appName));
        invocation.accept(proxy);
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(redis.client()).getBucket(captor.capture());
        return captor.getValue();
    }

    private record MockRedis(RedissonClient client, RBucket<Object> bucket) {
    }

    enum SampleStatus {
        CREATED, PAID
    }

    record SimpleOrderRecord(String orderNo, BigDecimal amount, SampleStatus status, LocalDate bizDate) {
        @Override
        public String toString() {
            // 故意返回固定字符串，验证指纹不会依赖 Record.toString()
            return "CONSTANT_TO_STRING";
        }
    }

    record ComplexRecord(String name, List<String> tags) {
    }

    static class PlainDto {
        private final String code;

        PlainDto(String code) {
            this.code = code;
        }

        public String getCode() {
            return code;
        }
    }

    /** 测试目标 */
    public static class DemoService {

        @Idempotent(key = "'global-submit'")
        public String submit() {
            return "ok";
        }

        @Idempotent(key = "'global-boom'")
        public void boom() {
            throw new IllegalStateException("炸了");
        }

        @Idempotent(key = "#orderId")
        public String submitOrder(String orderId) {
            return "ok:" + orderId;
        }

        @Idempotent(key = "#orderId")
        public String submitOrderOtherOp(String orderId) {
            return "other:" + orderId;
        }

        @Idempotent(name = "op", key = "#value")
        public String namedOpA(String value) {
            return value;
        }

        @Idempotent(name = "op:x", key = "#value")
        public String namedOpB(String value) {
            return value;
        }

        @Idempotent(key = "#broken + ")
        public String invalidSpelSyntax(String orderId) {
            return orderId;
        }

        @Idempotent(key = "#dto.code")
        public String nestedSpelEval(PlainDto dto) {
            return dto.getCode();
        }

        @Idempotent(key = "#dto")
        public String spelReturningDto(PlainDto dto) {
            return dto.getCode();
        }

        @Idempotent
        public String autoSubmit(String orderId) {
            return "auto:" + orderId;
        }

        @Idempotent
        public String autoSubmitOther(String orderId) {
            return "auto-other:" + orderId;
        }

        @Idempotent
        public String twoStrings(String a, String b) {
            return a + b;
        }

        @Idempotent
        public String unsafeSubmit() {
            return "unsafe";
        }

        @Idempotent
        public String onlyServletArgs(HttpServletRequest req, HttpServletResponse resp) {
            return "servlet";
        }

        @Idempotent
        public String whitelistFingerprint(HttpServletRequest req,
                                           HttpServletResponse resp,
                                           UUID uuid,
                                           Instant instant,
                                           LocalDateTime dateTime,
                                           OffsetDateTime offsetDateTime,
                                           ZonedDateTime zonedDateTime,
                                           SimpleOrderRecord record) {
            return record.orderNo();
        }

        @Idempotent
        public String withDto(PlainDto dto) {
            return "dto:" + dto.getCode();
        }

        @Idempotent(key = "#dto.code")
        public String withDtoAndSpel(PlainDto dto) {
            return "spel-dto:" + dto.getCode();
        }

        @Idempotent
        public String withCollection(List<String> items) {
            return "list";
        }

        @Idempotent
        public String withMap(Map<String, String> map) {
            return "map";
        }

        @Idempotent
        public String withBytes(byte[] bytes) {
            return "bytes";
        }

        @Idempotent
        public String withStream(InputStream in) {
            return "stream";
        }

        @Idempotent
        public String withFile(File file) {
            return "file";
        }

        @Idempotent
        public String withMultipart(MultipartFile file) {
            return "multipart";
        }

        @Idempotent
        public String withNestedComplexRecord(ComplexRecord rec) {
            return rec.name();
        }

        @Idempotent(key = "'same-proxy-commit-fail'")
        @Transactional
        public void transactionalCommitFailure() {
            throw new TransactionSystemException("simulated commit failure");
        }

        @Idempotent(key = "'same-proxy-checked'")
        @Transactional
        public void transactionalCheckedException() throws IOException {
            throw new IOException("checked exception does not rollback by default");
        }

        @Idempotent(key = "'same-proxy-no-rollback'")
        @Transactional(noRollbackFor = BizException.class)
        public void transactionalNoRollbackBizException() {
            throw new BizException("400", "do not rollback");
        }

        @Idempotent(key = "'same-proxy-biz-fail'")
        @Transactional
        public void transactionalBusinessFailure() {
            throw new IllegalStateException("business failure triggers rollback");
        }

        @Idempotent(key = "'cross-proxy-heuristic'")
        public void crossProxyHeuristicCommitFailure() {
            throw new HeuristicCompletionException(
                    HeuristicCompletionException.STATE_UNKNOWN, new RuntimeException("heuristic"));
        }

        @Idempotent(key = "'cross-proxy-wrapped'")
        public void crossProxyWrappedCommitFailure() {
            throw new BizException("500", "wrapper", new TransactionSystemException("inner commit error"));
        }
    }
}
