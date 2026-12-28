package com.ycr.framework.core.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * SpringContextHolder 真实容器生命周期与跨线程可见性测试。
 *
 * @author ycr
 */
class SpringContextHolderTest {

    @Test
    @DisplayName("容器绑定与解绑应跨线程可见")
    void shouldBeVisibleAcrossThreads() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (AnnotationConfigApplicationContext context = startContext("alpha")) {
            Future<String> seenName = executor.submit(() -> {
                assertSame(context, SpringContextHolder.getContext());
                return SpringContextHolder.getBean(ContextMarker.class).name();
            });
            assertEquals("alpha", seenName.get(5, TimeUnit.SECONDS));

            context.close();

            Future<ApplicationContext> afterClose = executor.submit(SpringContextHolder::getContext);
            assertNull(afterClose.get(5, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, () -> SpringContextHolder.getBean(ContextMarker.class));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("双容器交错关闭时旧容器关闭不得误清新容器且新容器关闭后不引用旧容器")
    void closingOlderContextShouldNotClearNewerContext() {
        AnnotationConfigApplicationContext first = startContext("first");
        AnnotationConfigApplicationContext second = null;
        try {
            assertSame(first, SpringContextHolder.getContext());
            assertEquals("first", SpringContextHolder.getBean(ContextMarker.class).name());

            second = startContext("second");
            assertSame(second, SpringContextHolder.getContext());
            assertEquals("second", SpringContextHolder.getBean(ContextMarker.class).name());

            // 先关闭旧容器，当前仍应保持指向新容器
            first.close();
            assertSame(second, SpringContextHolder.getContext());
            assertEquals("second", SpringContextHolder.getBean(ContextMarker.class).name());

            // 再关闭新容器，静态引用应清零，不残留已关闭容器
            second.close();
            assertNull(SpringContextHolder.getContext());
            assertThrows(IllegalStateException.class, () -> SpringContextHolder.getBean(ContextMarker.class));
        } finally {
            closeQuietly(second);
            closeQuietly(first);
        }
    }

    @Test
    @DisplayName("双容器先关闭新容器时不得继续引用已关闭容器")
    void closingNewerContextFirstShouldNotExposeClosedContext() {
        AnnotationConfigApplicationContext first = startContext("first");
        AnnotationConfigApplicationContext second = null;
        try {
            second = startContext("second");
            assertSame(second, SpringContextHolder.getContext());

            second.close();
            assertNull(SpringContextHolder.getContext());
            assertThrows(IllegalStateException.class, () -> SpringContextHolder.getBean(ContextMarker.class));

            first.close();
            assertNull(SpringContextHolder.getContext());
        } finally {
            closeQuietly(second);
            closeQuietly(first);
        }
    }

    @Test
    @DisplayName("容器关闭并重启后应重新绑定新容器")
    void shouldBindAgainAfterContainerRestart() {
        try (AnnotationConfigApplicationContext first = startContext("v1")) {
            assertEquals("v1", SpringContextHolder.getBean(ContextMarker.class).name());
        }
        assertNull(SpringContextHolder.getContext());

        try (AnnotationConfigApplicationContext restarted = startContext("v2")) {
            assertSame(restarted, SpringContextHolder.getContext());
            assertEquals("v2", SpringContextHolder.getBean(ContextMarker.class).name());
        }
        assertNull(SpringContextHolder.getContext());
    }

    @Test
    @DisplayName("应兼容手工setApplicationContext置空用法")
    void shouldSupportExplicitNullClear() {
        ApplicationContext mockContext = mock(ApplicationContext.class);
        try {
            new SpringContextHolder().setApplicationContext(mockContext);
            assertSame(mockContext, SpringContextHolder.getContext());

            new SpringContextHolder().setApplicationContext(null);
            assertNull(SpringContextHolder.getContext());
        } finally {
            new SpringContextHolder().setApplicationContext(null);
        }
    }

    private AnnotationConfigApplicationContext startContext(String markerName) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(SpringContextHolder.class);
        context.registerBean(ContextMarker.class, () -> new ContextMarker(markerName));
        context.refresh();
        return context;
    }

    private void closeQuietly(AnnotationConfigApplicationContext context) {
        if (context != null && context.isActive()) {
            context.close();
        }
    }

    record ContextMarker(String name) {
    }
}
