package com.ycr.framework.context.autoconfigure;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * YCR Framework 启动期一行状态诊断监听器。
 *
 * <p>在应用就绪后输出当前已启用与仍处于默认关闭（Opt-in）状态的全局能力清单，
 * 避免“引入了 Starter 却未打开全局开关”时的黑盒排查成本。</p>
 *
 * @author ycr
 */
@Slf4j
public class YcrStartupDiagnostics implements ApplicationListener<ApplicationReadyEvent> {

    private static final Map<String, String> OPT_IN_TOGGLES = new LinkedHashMap<>();

    static {
        OPT_IN_TOGGLES.put("web.response", "ycr.web.response.enabled");
        OPT_IN_TOGGLES.put("web.cors", "ycr.web.cors.enabled");
        OPT_IN_TOGGLES.put("web.xss", "ycr.protect.xss.enabled");
        OPT_IN_TOGGLES.put("data.tenant", "ycr.tenant.enabled");
        OPT_IN_TOGGLES.put("data.permission", "ycr.data.permission.enabled");
        OPT_IN_TOGGLES.put("data.id-generate", "ycr.id.enabled");
        OPT_IN_TOGGLES.put("encrypt", "ycr.encrypt.enabled");
        OPT_IN_TOGGLES.put("security.route-protection", "ycr.security.route-protection-enabled");
        OPT_IN_TOGGLES.put("auth.satoken", "ycr.auth.satoken.enabled");
        OPT_IN_TOGGLES.put("storage", "ycr.storage.enabled");
        OPT_IN_TOGGLES.put("rpc.context-pass", "ycr.rpc.context-pass-enabled");
    }

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        Environment env = event.getApplicationContext().getEnvironment();
        List<String> enabledOptIn = new ArrayList<>();
        List<String> disabledOptIn = new ArrayList<>();
        for (Map.Entry<String, String> entry : OPT_IN_TOGGLES.entrySet()) {
            if (Boolean.TRUE.equals(env.getProperty(entry.getValue(), Boolean.class, Boolean.FALSE))) {
                enabledOptIn.add(entry.getKey());
            } else {
                disabledOptIn.add(entry.getKey());
            }
        }
        String securityMode = env.getProperty("ycr.context.security-mode", "token-verify");
        log.info("[YCR] securityMode={} | opt-in enabled=[{}] | opt-in disabled=[{}]",
                securityMode,
                String.join(", ", enabledOptIn),
                String.join(", ", disabledOptIn));
    }
}
