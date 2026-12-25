package com.ycr.framework.security.properties;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecurityPropertiesTest {

    @Test
    @DisplayName("默认应开启注解鉴权切面且关闭全局路由保护并保留error白名单")
    void shouldMatchDefaultSecurityProperties() {
        SecurityProperties properties = new SecurityProperties();
        assertTrue(properties.isEnabled());
        assertFalse(properties.isRouteProtectionEnabled());
        assertEquals(List.of("/error"), properties.getPermitPaths());
    }
}
