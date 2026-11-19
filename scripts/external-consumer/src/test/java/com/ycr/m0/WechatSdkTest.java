package com.ycr.m0;

import cn.binarywang.wx.miniapp.api.impl.WxMaServiceImpl;
import cn.binarywang.wx.miniapp.api.impl.WxMaServiceOkHttpImpl;
import cn.binarywang.wx.miniapp.config.impl.WxMaDefaultConfigImpl;
import com.sun.net.httpserver.HttpServer;
import com.wechat.pay.java.core.exception.ValidationException;
import com.wechat.pay.java.core.http.HttpClient;
import com.wechat.pay.java.core.http.HttpRequest;
import com.wechat.pay.java.core.http.HttpResponse;
import com.wechat.pay.java.core.http.OriginalResponse;
import com.wechat.pay.java.core.http.JsonRequestBody;
import com.ycr.framework.core.exception.BizException;
import com.wechat.pay.java.core.notification.NotificationParser;
import com.wechat.pay.java.core.notification.RSAPublicKeyNotificationConfig;
import com.wechat.pay.java.core.notification.RequestParam;
import com.wechat.pay.java.service.payments.jsapi.JsapiService;
import com.wechat.pay.java.service.payments.jsapi.model.PrepayRequest;
import com.wechat.pay.java.service.payments.model.Transaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;


import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class WechatSdkTest {

    private static final KeyPair PLATFORM_KEY = createKey();
    private static final String SERIAL = "PUB_KEY_ID_M0_FIXTURE";
    private static final String API_KEY = "m0-fixture-key-not-for-prod-0001";

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void miniAppExchangesCodeThroughSdkHttpClient(boolean useOkHttp) throws Exception {
        var query = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sns/jscode2session", exchange -> {
            try (exchange) {
                query.set(exchange.getRequestURI().getRawQuery());
                byte[] body = "{\"openid\":\"mock-openid\",\"session_key\":\"mock-session\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var config = new WxMaDefaultConfigImpl();
            config.setAppid("mock-app");
            config.setSecret("mock-secret");
            config.updateAccessToken("mock-access-token", 7200);
            config.setApiHostUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var service = useOkHttp ? new WxMaServiceOkHttpImpl() : new WxMaServiceImpl();
            service.setWxMaConfig(config);
            assertThat(service.jsCode2SessionInfo("one-time-code").getOpenid()).isEqualTo("mock-openid");
            assertThat(query.get()).contains("js_code=one-time-code", "grant_type=authorization_code");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void paySdkBuildsJsapiRequestAndParsesResponse() {
        var client = new HttpClient() {
            @Override
            public <T> HttpResponse<T> execute(HttpRequest request, Class<T> responseClass) {
                assertThat(request.getUrl().getPath()).isEqualTo("/v3/pay/transactions/jsapi");
                assertThat(((JsonRequestBody) request.getBody()).getBody()).contains("\"appid\":\"mock-app\"");
                var response = new OriginalResponse.Builder().request(request).statusCode(200)
                        .contentType("application/json").body("{\"prepay_id\":\"mock-prepay\"}").build();
                return new HttpResponse.Builder<T>().originalResponse(response).serviceResponseType(responseClass).build();
            }

            @Override
            public InputStream download(String url) {
                throw new UnsupportedOperationException("Not used by JSAPI prepay");
            }
        };
        var request = new PrepayRequest();
        request.setAppid("mock-app");
        assertThat(new JsapiService.Builder().httpClient(client).build().prepay(request).getPrepayId())
                .isEqualTo("mock-prepay");
    }

    static Notification signedNotification() throws Exception {
        String nonce = "m0nonce12345";
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(API_KEY.getBytes(StandardCharsets.UTF_8), "AES"),
                new GCMParameterSpec(128, nonce.getBytes(StandardCharsets.UTF_8)));
        cipher.updateAAD("transaction".getBytes(StandardCharsets.UTF_8));
        byte[] encrypted = cipher.doFinal("{\"out_trade_no\":\"m0-order\"}".getBytes(StandardCharsets.UTF_8));
        String body = """
                {"resource":{"algorithm":"AEAD_AES_256_GCM","associated_data":"transaction","nonce":"%s","ciphertext":"%s"}}
                """.formatted(nonce, Base64.getEncoder().encodeToString(encrypted));
        var signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(PLATFORM_KEY.getPrivate());
        signer.update((timestamp + "\n" + nonce + "\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
        return new Notification(timestamp, nonce, Base64.getEncoder().encodeToString(signer.sign()), body);
    }

    static String verify(String serial, String timestamp, String nonce, String signature, String body) {
        var config = new RSAPublicKeyNotificationConfig.Builder()
                .publicKey(PLATFORM_KEY.getPublic()).publicKeyId(SERIAL).apiV3Key(API_KEY).build();
        var request = new RequestParam.Builder().serialNumber(serial).timestamp(timestamp)
                .nonce(nonce).signature(signature).body(body).build();
        try {
            var transaction = new NotificationParser(config).parse(request, Transaction.class);
            if (!"m0-order".equals(transaction.getOutTradeNo())) {
                throw new BizException("400", "Unknown fixture order");
            }
            return "SUCCESS";
        } catch (ValidationException ex) {
            throw new BizException("400", "Invalid fixture signature", ex);
        }
    }

    record Notification(String timestamp, String nonce, String signature, String body) {

        java.net.http.HttpRequest.Builder request(int port, boolean tamperBody) {
            return java.net.http.HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/api/payment/wechat/notify/probe"))
                    .header("Content-Type", "application/json")
                    .header("Wechatpay-Serial", SERIAL)
                    .header("Wechatpay-Timestamp", timestamp)
                    .header("Wechatpay-Nonce", nonce)
                    .header("Wechatpay-Signature", signature)
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(tamperBody ? body + " " : body));
        }
    }

    private static KeyPair createKey() {
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
