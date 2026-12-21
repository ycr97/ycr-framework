package com.ycr.framework.rpc.error;

import com.ycr.framework.core.exception.BizException;
import com.ycr.framework.core.exception.SysException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;

/**
 * 统一 RPC 响应错误解码器（Jackson 3）。
 *
 * <p>将下游非 2xx 的统一 {@code R{code, msg}} 错误体还原为 {@link BizException}（4xx）
 * 或 {@link SysException}（5xx），避免上游丢失业务错误码和消息。</p>
 *
 * @author ycr
 */
@Slf4j
public class RpcResponseErrorHandler {

    private final ObjectMapper objectMapper;

    public RpcResponseErrorHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public void handleError(HttpRequest request, ClientHttpResponse response) throws IOException {
        HttpStatusCode statusCode = response.getStatusCode();
        int rawStatus = statusCode.value();
        byte[] body = response.getBody().readAllBytes();
        String code = String.valueOf(rawStatus);
        String message = "HTTP " + rawStatus;

        if (body.length > 0) {
            try {
                JsonNode node = objectMapper.readTree(body);
                JsonNode msgNode = node.has("msg") ? node.get("msg") : node.get("message");
                if (msgNode != null && !msgNode.isNull()) {
                    message = msgNode.asString();
                }
                if (node.has("code") && !node.get("code").isNull()) {
                    code = node.get("code").asString();
                }
            } catch (Exception e) {
                log.warn("RPC 错误体非标准 R JSON: {} {} -> status={}",
                        request.getMethod(), request.getURI(), rawStatus);
            }
        }

        if (statusCode.is4xxClientError()) {
            throw new RpcRemoteException(rawStatus, code, "[远程调用] " + message);
        }
        throw new SysException(code, "[远程调用] " + message);
    }
}
