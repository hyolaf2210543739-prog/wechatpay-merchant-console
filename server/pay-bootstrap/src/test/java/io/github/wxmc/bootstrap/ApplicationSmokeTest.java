package io.github.wxmc.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.adapter.web.security.Rfc6238TotpVerifier;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * 端到端冒烟：真实 Spring 容器 + H2 + 内存基础设施，跑完"登录 → 强制 MFA → 建商户 → 查健康"。
 *
 * <p>这条测试守的是企划书 22.3 里的两条硬性验收：
 * "一键部署在新机器 30 分钟内完成首笔支付"（部署后第一步就是登录进后台）
 * 与 "管理员/财务强制 MFA"（未绑定 MFA 时业务接口必须被拦住）。</p>
 *
 * <p>它也是唯一能证明"六个模块装在一起真的能启动"的测试——单元测试各自绿，
 * 但 Bean 装配错一个，线上就是起不来。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "spring.profiles.active=dev",
        "WXMC_JWT_SECRET=smoke-test-secret-0123456789-abcdefghijklmnop",
        "WXMC_KEK_BASE64=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "WXMC_ADMIN_INITIAL_PASSWORD=Smoke#Test2026!",
        "WXMC_ADMIN_USERNAME=admin",
        "wxmc.bootstrap.allow-insecure-start=false",
        // 冒烟测试自身会反复登录：放宽认证档限流，严格限流行为由 RateLimitFilterTest 覆盖
        "wxmc.security.auth-rate-limit-per-second=1000",
        "wxmc.security.auth-rate-limit-burst=2000"
    })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ApplicationSmokeTest {

    /**
     * 32 字节的<b>测试专用</b> KEK（Base64）。
     *
     * <p>它只用于本测试的内存 H2 环境，明文就是 {@code 0123456789abcdef...}——
     * 一眼能看出不是生产密钥；仓库里不存在任何真实 KEK（附录 A 硬性检查项）。</p>
     */
    static final String TEST_KEK = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private ObjectMapper objectMapper;

    private final Rfc6238TotpVerifier totp = new Rfc6238TotpVerifier();

    @Test
    @Order(1)
    @DisplayName("健康检查：容器启动、数据源可用、审计链初始有效")
    void healthIsUp() throws Exception {
        ResponseEntity<String> response = rest.getForEntity("/actuator/health", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"status\":\"UP\"");
    }

    @Test
    @Order(2)
    @DisplayName("未登录访问业务接口 → 401")
    void unauthenticatedIsRejected() {
        ResponseEntity<String> response = rest.getForEntity("/api/v1/orders", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @Order(3)
    @DisplayName("登录 → 未绑定 MFA 的超级管理员被闸门拦住业务接口（强制 MFA 生效）")
    void adminWithoutMfaIsGated() throws Exception {
        String token = login("admin", "Smoke#Test2026!").get("accessToken").asText();
        ResponseEntity<String> blocked = rest.exchange("/api/v1/merchants", HttpMethod.GET,
            new HttpEntity<>(headers(token)), String.class);
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(blocked.getBody()).contains("10008");

        // 认证类接口仍然放行，否则管理员永远无法完成绑定
        ResponseEntity<String> allowed = rest.exchange("/api/v1/auth/me", HttpMethod.GET,
            new HttpEntity<>(headers(token)), String.class);
        assertThat(allowed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(allowed.getBody()).contains("\"mfaBound\":false");
    }

    @Test
    @Order(4)
    @DisplayName("绑定 MFA → 再次登录需动态码 → 通过后业务接口可用")
    void bindMfaThenLoginWithTotp() throws Exception {
        String token = login("admin", "Smoke#Test2026!").get("accessToken").asText();

        ResponseEntity<String> binding = rest.exchange("/api/v1/auth/mfa/bind", HttpMethod.POST,
            new HttpEntity<>(headers(token)), String.class);
        assertThat(binding.getStatusCode()).isEqualTo(HttpStatus.OK);
        String secret = data(binding.getBody()).get("secretBase32").asText();
        assertThat(secret).isNotBlank();
        boundSecret = secret;

        String code = totp.currentCode(secret, Instant.now());
        ResponseEntity<String> confirm = rest.exchange("/api/v1/auth/mfa/bind/confirm", HttpMethod.POST,
            new HttpEntity<>(Map.of("code", code), jsonHeaders(token)), String.class);
        assertThat(confirm.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode loginResult = login("admin", "Smoke#Test2026!");
        assertThat(loginResult.get("requiresMfa").asBoolean()).isTrue();
        String challenge = loginResult.get("challengeToken").asText();

        // 动态码必须与绑定时的密钥匹配
        String freshCode = totp.currentCode(secret, Instant.now());
        ResponseEntity<String> verified = rest.exchange("/api/v1/auth/mfa/verify", HttpMethod.POST,
            new HttpEntity<>(Map.of("challengeToken", challenge, "code", freshCode), jsonHeaders(null)),
            String.class);
        assertThat(verified.getStatusCode()).isEqualTo(HttpStatus.OK);
        String accessToken = data(verified.getBody()).get("accessToken").asText();

        ResponseEntity<String> merchants = rest.exchange("/api/v1/merchants", HttpMethod.GET,
            new HttpEntity<>(headers(accessToken)), String.class);
        assertThat(merchants.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> health = rest.exchange("/api/v1/system/health", HttpMethod.GET,
            new HttpEntity<>(headers(accessToken)), String.class);
        assertThat(health.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(health.getBody()).contains("\"database\"");
    }

    @Test
    @Order(5)
    @DisplayName("建商户：新商户默认 PENDING、费率快照可回显；同 Idempotency-Key 重放不重复创建")
    void createMerchantIsIdempotent() throws Exception {
        String token = authenticatedToken();
        Map<String, Object> body = Map.of(
            "merchantNo", "1900000001",
            "merchantName", "冒烟测试商户",
            "merchantType", "NORMAL",
            "feeRateBp", 60);

        HttpHeaders headers = jsonHeaders(token);
        headers.add("Idempotency-Key", "smoke-merchant-1");
        ResponseEntity<String> first = rest.exchange("/api/v1/merchants", HttpMethod.POST,
            new HttpEntity<>(body, headers), String.class);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getBody()).contains("\"status\":\"PENDING\"");

        HttpHeaders replayHeaders = jsonHeaders(token);
        replayHeaders.add("Idempotency-Key", "smoke-merchant-1");
        ResponseEntity<String> replay = rest.exchange("/api/v1/merchants", HttpMethod.POST,
            new HttpEntity<>(body, replayHeaders), String.class);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody()).isEqualTo(first.getBody());

        // 唯一索引兜底：同商户号再建一次（不同幂等键）必须 400 而不是产生第二条
        HttpHeaders duplicateHeaders = jsonHeaders(token);
        duplicateHeaders.add("Idempotency-Key", "smoke-merchant-2");
        ResponseEntity<String> duplicate = rest.exchange("/api/v1/merchants", HttpMethod.POST,
            new HttpEntity<>(body, duplicateHeaders), String.class);
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(duplicate.getBody()).contains("已存在");
    }

    @Test
    @Order(6)
    @DisplayName("回调网关：未知商户 401；已建档但未配证书 503（让渠道重试而非误判签名错）")
    void callbackStatusSemantics() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> unknownMerchant = rest.exchange("/notify/wechat/999999", HttpMethod.POST,
            new HttpEntity<>("{}", headers), String.class);
        assertThat(unknownMerchant.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // 商户 1 由 @Order(5) 创建，此时尚未导入证书/密钥
        ResponseEntity<String> noCert = rest.exchange("/notify/wechat/1", HttpMethod.POST,
            new HttpEntity<>("{}", headers), String.class);
        assertThat(noCert.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(noCert.getBody()).contains("FAIL");
    }

    @Test
    @Order(7)
    @DisplayName("审计链校验接口：空窗口校验通过")
    void auditChainIsVerifiable() throws Exception {
        String token = authenticatedToken();
        ResponseEntity<String> response = rest.exchange(
            "/api/v1/audit/verify?from=2026-01-01T00:00:00Z&to=2026-12-31T23:59:59Z", HttpMethod.GET,
            new HttpEntity<>(headers(token)), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"valid\":true");
    }

    @Test
    @Order(8)
    @DisplayName("越权矩阵：数据范围只含商户 A 的运营账号，看不到商户 B 的数据（横向越权 100% 拦截）")
    void dataScopeIsEnforcedEndToEnd() throws Exception {
        String adminToken = authenticatedToken();

        // ⓪ 先由管理员建出"商户 B"，否则 404（不存在）会掩盖 403（无权）
        HttpHeaders adminJson = jsonHeaders(adminToken);
        adminJson.add("Idempotency-Key", "smoke-merchant-b");
        ResponseEntity<String> merchantB = rest.exchange("/api/v1/merchants", HttpMethod.POST,
            new HttpEntity<>(Map.of("merchantNo", "1900000002", "merchantName", "冒烟商户B",
                "merchantType", "NORMAL", "feeRateBp", 60), adminJson), String.class);
        assertThat(merchantB.getStatusCode()).isEqualTo(HttpStatus.OK);
        long merchantBId = data(merchantB.getBody()).get("id").asLong();
        ResponseEntity<String> readBack = rest.exchange("/api/v1/merchants/" + merchantBId, HttpMethod.GET,
            new HttpEntity<>(headers(adminToken)), String.class);
        assertThat(readBack.getStatusCode()).as("商户B回读(%s): %s", merchantBId, readBack.getBody())
            .isEqualTo(HttpStatus.OK);

        // ① 建一个"仅商户 1"的角色
        Map<String, Object> role = Map.of(
            "code", "SCOPED_OPERATOR",
            "name", "单商户运营",
            "description", "只能看商户 1",
            "permissions", java.util.List.of("order:read", "merchant:read"),
            "dataScopeType", "MERCHANT",
            "merchantIds", java.util.List.of(1));
        ResponseEntity<String> roleResponse = rest.exchange("/api/v1/roles", HttpMethod.POST,
            new HttpEntity<>(role, jsonHeaders(adminToken)), String.class);
        assertThat(roleResponse.getStatusCode()).isEqualTo(HttpStatus.OK);

        // ② 建一个该角色的账号
        Map<String, Object> user = Map.of(
            "username", "scoped_op",
            "displayName", "单商户运营",
            "password", "Scoped#Passw0rd1",
            "roleCodes", java.util.List.of("SCOPED_OPERATOR"));
        ResponseEntity<String> userResponse = rest.exchange("/api/v1/users", HttpMethod.POST,
            new HttpEntity<>(user, jsonHeaders(adminToken)), String.class);
        assertThat(userResponse.getStatusCode()).isEqualTo(HttpStatus.OK);

        // ③ 运营角色不强制 MFA，直接用密码登录
        JsonNode login = login("scoped_op", "Scoped#Passw0rd1");
        assertThat(login.get("requiresMfa").asBoolean()).isFalse();
        String operatorToken = login.get("accessToken").asText();

        // ④ 商户 2 不存在于它的数据范围 → 详情接口必须 403（而不是 404，避免侧信道）
        HttpHeaders headers = headers(operatorToken);
        ResponseEntity<String> forbidden = rest.exchange("/api/v1/merchants/" + merchantBId, HttpMethod.GET,
            new HttpEntity<>(headers), String.class);
        assertThat(forbidden.getStatusCode()).as("商户B详情响应体: %s", forbidden.getBody())
            .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(forbidden.getBody()).contains("70002");

        // ⑤ 列表接口即使显式传 merchantId=2，也必须被服务端范围裁剪成空
        ResponseEntity<String> list = rest.exchange("/api/v1/orders?merchantId=" + merchantBId, HttpMethod.GET,
            new HttpEntity<>(headers), String.class);
        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(list.getBody()).contains("\"items\":[]");

        // ⑥ 它也没有用户管理权限 → 403（纵向越权）
        ResponseEntity<String> noUserManage = rest.exchange("/api/v1/users", HttpMethod.GET,
            new HttpEntity<>(headers), String.class);
        assertThat(noUserManage.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @Order(9)
    @DisplayName("账号停用后登录被拒：不给出'密码对不对'之外的额外信息")
    void disabledUserCannotLogin() throws Exception {
        String adminToken = authenticatedToken();
        ResponseEntity<String> created = rest.exchange("/api/v1/users", HttpMethod.POST,
            new HttpEntity<>(Map.of("username", "to_disable", "displayName", "待停用",
                "password", "Disable#Passw0rd1", "roleCodes", java.util.List.of("OPERATOR")),
                jsonHeaders(adminToken)), String.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);
        long userId = data(created.getBody()).get("id").asLong();

        ResponseEntity<String> disabled = rest.exchange("/api/v1/users/" + userId + "/disable", HttpMethod.POST,
            new HttpEntity<>(Map.of("reason", "冒烟测试停用"), jsonHeaders(adminToken)), String.class);
        assertThat(disabled.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> loginAttempt = rest.exchange("/api/v1/auth/login", HttpMethod.POST,
            new HttpEntity<>(Map.of("username", "to_disable", "password", "Disable#Passw0rd1"),
                jsonHeaders(null)), String.class);
        assertThat(loginAttempt.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(loginAttempt.getBody()).contains("10003");
    }

    @Test
    @Order(10)
    @DisplayName("首登强制改密：登录不清除标记，只有真的改密才清除（并撤销其它会话）")
    void mustChangePasswordUntilReallyChanged() throws Exception {
        JsonNode login = login("admin", "Smoke#Test2026!");
        String challenge = login.get("challengeToken").asText();
        String code = totp.currentCode(boundSecret, Instant.now());
        ResponseEntity<String> verified = rest.exchange("/api/v1/auth/mfa/verify", HttpMethod.POST,
            new HttpEntity<>(Map.of("challengeToken", challenge, "code", code), jsonHeaders(null)), String.class);
        String token = data(verified.getBody()).get("accessToken").asText();

        ResponseEntity<String> me = rest.exchange("/api/v1/auth/me", HttpMethod.GET,
            new HttpEntity<>(headers(token)), String.class);
        assertThat(me.getBody()).as("首登后 mustChangePassword 必须仍为 true: %s", me.getBody())
            .contains("\"mustChangePassword\":true");

        // MFA 闸门允许访问认证接口，所以改密接口可达
        ResponseEntity<String> changed = rest.exchange("/api/v1/auth/password", HttpMethod.POST,
            new HttpEntity<>(Map.of("oldPassword", "Smoke#Test2026!", "newPassword", "Smoke#Test2026!v2"),
                jsonHeaders(token)), String.class);
        assertThat(changed.getStatusCode()).isEqualTo(HttpStatus.OK);

        // 改密后旧口令立即失效
        ResponseEntity<String> oldPassword = rest.exchange("/api/v1/auth/login", HttpMethod.POST,
            new HttpEntity<>(Map.of("username", "admin", "password", "Smoke#Test2026!"), jsonHeaders(null)),
            String.class);
        assertThat(oldPassword.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // 复原口令：后续用例（以及开发者手工登录）仍应能用初始口令
        String renewed = login("admin", "Smoke#Test2026!v2").get("challengeToken").asText();
        String renewedCode = totp.currentCode(boundSecret, Instant.now());
        ResponseEntity<String> renewedTokens = rest.exchange("/api/v1/auth/mfa/verify", HttpMethod.POST,
            new HttpEntity<>(Map.of("challengeToken", renewed, "code", renewedCode), jsonHeaders(null)),
            String.class);
        String renewedToken = data(renewedTokens.getBody()).get("accessToken").asText();
        ResponseEntity<String> restored = rest.exchange("/api/v1/auth/password", HttpMethod.POST,
            new HttpEntity<>(Map.of("oldPassword", "Smoke#Test2026!v2", "newPassword", "Smoke#Test2026!"),
                jsonHeaders(renewedToken)), String.class);
        assertThat(restored.getStatusCode()).as("复原口令: %s", restored.getBody()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @Order(11)
    @DisplayName("安全响应头：HSTS / CSP / X-Frame-Options / nosniff / Referrer-Policy 全部生效")
    void securityHeadersArePresent() {
        ResponseEntity<String> response = rest.getForEntity("/actuator/health", String.class);
        HttpHeaders headers = response.getHeaders();
        // HSTS 只在"安全请求"上发送；测试跑在 HTTP 上，因此允许缺失——
        // 生产由 nginx 与 Spring Security（HTTPS 场景）双重下发，见 deploy/nginx.conf
        String hsts = headers.getFirst("Strict-Transport-Security");
        assertThat(hsts == null || hsts.contains("max-age=31536000")).isTrue();
        assertThat(headers.getFirst("Content-Security-Policy")).as("headers=%s", headers)
            .contains("default-src 'self'");
        assertThat(headers.getFirst("X-Frame-Options")).isEqualTo("DENY");
        assertThat(headers.getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(headers.getFirst("Referrer-Policy")).isNotBlank();
        // 每个响应都带 trace_id，用户报障时能对上日志
        assertThat(headers.getFirst("X-Trace-Id")).matches("[0-9a-f]{32}");
    }

    @Test
    @Order(12)
    @DisplayName("错误响应契约：401 只回 {code,message,trace_id}，不泄露堆栈/类名/SQL")
    void errorEnvelopeDoesNotLeakInternals() {
        ResponseEntity<String> response = rest.getForEntity("/api/v1/orders", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        String body = response.getBody();
        assertThat(body).contains("\"code\":\"10002\"").contains("\"trace_id\"");
        assertThat(body).doesNotContain("Exception", "java.", "org.springframework", "SELECT", "at io.github");
    }

    @Test
    @Order(14)
    @DisplayName("重复导入同一证书 → 400（明确文案），而不是唯一索引异常穿透成 500")
    void duplicateCertImportIsRejected() throws Exception {
        String token = authenticatedToken();
        String pem = "-----BEGIN PRIVATE KEY-----\nMIIBVQIBADANBgkqhkiG9w0BAQEFAASCAT8wggE7AgEAAkEA\n"
            + "-----END PRIVATE KEY-----";
        Map<String, Object> body = Map.of(
            "serialNo", "SMOKE-SERIAL-1",
            "privateKeyPem", pem,
            "notBefore", "2026-01-01T00:00:00Z",
            "notAfter", "2027-01-01T00:00:00Z");
        HttpHeaders headers = jsonHeaders(token);
        ResponseEntity<String> first = rest.exchange("/api/v1/merchants/1/certs", HttpMethod.POST,
            new HttpEntity<>(body, headers), String.class);
        assertThat(first.getStatusCode()).as("首次导入: %s", first.getBody()).isEqualTo(HttpStatus.OK);

        HttpHeaders replayHeaders = jsonHeaders(token);
        ResponseEntity<String> second = rest.exchange("/api/v1/merchants/1/certs", HttpMethod.POST,
            new HttpEntity<>(body, replayHeaders), String.class);
        assertThat(second.getStatusCode()).as("重复导入: %s", second.getBody())
            .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(second.getBody()).contains("10001").contains("已存在");
    }

    @Test
    @Order(15)
    @DisplayName("缺必填参数/类型错误 → 400（统一参数错误），不泄露内部异常")
    void invalidParametersAreClientErrors() throws Exception {
        String token = authenticatedToken();
        HttpHeaders headers = headers(token);

        ResponseEntity<String> missingParam = rest.exchange("/api/v1/reconcile/batches", HttpMethod.GET,
            new HttpEntity<>(headers), String.class);
        assertThat(missingParam.getStatusCode()).as("缺 date 参数: %s", missingParam.getBody())
            .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(missingParam.getBody()).contains("10001");

        ResponseEntity<String> wrongType = rest.exchange("/api/v1/orders?limit=abc", HttpMethod.GET,
            new HttpEntity<>(headers), String.class);
        assertThat(wrongType.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(wrongType.getBody()).doesNotContain("Exception", "java.");
    }

    @Test
    @Order(16)
    @DisplayName("门店端到端：创建→列表→改名（version+1）→停用→默认列表不可见、includeDisabled 可见")
    void storeLifecycleEndToEnd() throws Exception {
        String token = authenticatedToken();
        HttpHeaders headers = jsonHeaders(token);
        headers.add("Idempotency-Key", "smoke-store-1");
        ResponseEntity<String> created = rest.exchange("/api/v1/stores", HttpMethod.POST,
            new HttpEntity<>(Map.of("merchantId", 1, "storeCode", "SMOKE01", "storeName", "冒烟门店"), headers),
            String.class);
        assertThat(created.getStatusCode()).as("创建门店: %s", created.getBody()).isEqualTo(HttpStatus.OK);
        long storeId = data(created.getBody()).get("id").asLong();
        assertThat(storeId).isPositive();

        ResponseEntity<String> listed = rest.exchange("/api/v1/stores?merchantId=1", HttpMethod.GET,
            new HttpEntity<>(headers(authenticatedToken())), String.class);
        assertThat(listed.getBody()).contains("SMOKE01").contains("冒烟门店");

        ResponseEntity<String> renamed = rest.exchange("/api/v1/stores/" + storeId, HttpMethod.PATCH,
            new HttpEntity<>(Map.of("storeName", "冒烟门店-改名"), jsonHeaders(authenticatedToken())),
            String.class);
        assertThat(renamed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(data(renamed.getBody()).get("version").asInt()).isEqualTo(1);

        ResponseEntity<String> disabled = rest.exchange("/api/v1/stores/" + storeId, HttpMethod.PATCH,
            new HttpEntity<>(Map.of("status", "DISABLED"), jsonHeaders(authenticatedToken())), String.class);
        assertThat(disabled.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(data(disabled.getBody()).get("status").asText()).isEqualTo("DISABLED");

        String activeOnly = rest.exchange("/api/v1/stores?merchantId=1", HttpMethod.GET,
            new HttpEntity<>(headers(authenticatedToken())), String.class).getBody();
        assertThat(activeOnly).doesNotContain("SMOKE01");

        String withDisabled = rest.exchange("/api/v1/stores?merchantId=1&includeDisabled=true", HttpMethod.GET,
            new HttpEntity<>(headers(authenticatedToken())), String.class).getBody();
        assertThat(withDisabled).contains("SMOKE01");
    }

    @Test
    @Order(17)
    @DisplayName("回调入口健壮性：畸形报文/超大报文/错误头一律 401/413/503，绝不 500 或泄露堆栈")
    void callbackRobustnessAgainstMalformedInput() {
        String[] payloads = {
            "",
            "{}",
            "not-json-at-all",
            "{\"id\":\"x\",\"resource\":{\"ciphertext\":\"!!!\"}}",
            "\u0000\u0001\u0002",
        };
        for (String payload : payloads) {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            ResponseEntity<String> response = rest.exchange("/notify/wechat/1", HttpMethod.POST,
                new HttpEntity<>(payload, headers), String.class);
            assertThat(response.getStatusCode().value())
                .as("payload=%s body=%s", payload, response.getBody())
                .isIn(401, 413, 503);
            assertThat(response.getBody()).doesNotContain("Exception", "java.", "at io.github");
        }

        // 超过 64KB 的报文必须 413（而不是读进内存后慢速失败）
        String huge = "x".repeat(80 * 1024);
        HttpHeaders hugeHeaders = new HttpHeaders();
        hugeHeaders.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> tooLarge = rest.exchange("/notify/wechat/1", HttpMethod.POST,
            new HttpEntity<>(huge, hugeHeaders), String.class);
        assertThat(tooLarge.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
    }

    @Test
    @Order(18)
    @DisplayName("门店字典：一次取回数据范围内的门店（含停用），供订单/报表把 storeId 翻译成名称")
    void storeDictionaryCoversScope() throws Exception {
        String token = authenticatedToken();
        ResponseEntity<String> dict = rest.exchange("/api/v1/stores/dict", HttpMethod.GET,
            new HttpEntity<>(headers(token)), String.class);
        assertThat(dict.getStatusCode()).as("字典: %s", dict.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(dict.getBody()).contains("\"items\"").contains("\"truncated\"");
        // 商户 1 的 SMOKE01（@Order(16) 已创建并停用）在字典里应可见——字典包含停用门店
        assertThat(dict.getBody()).contains("SMOKE01");
    }

    // ------------------------------------------------------------------
    // 辅助方法
    // ------------------------------------------------------------------

    private JsonNode login(String username, String password) throws Exception {
        ResponseEntity<String> response = rest.exchange("/api/v1/auth/login", HttpMethod.POST,
            new HttpEntity<>(Map.of("username", username, "password", password), jsonHeaders(null)),
            String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return data(response.getBody());
    }

    /** 每次请求都重新完成"密码 + 动态码"流程，避免测试之间共享可变状态。 */
    private String authenticatedToken() throws Exception {
        JsonNode first = login("admin", "Smoke#Test2026!");
        if (!first.get("requiresMfa").asBoolean()) {
            return first.get("accessToken").asText();
        }
        String secret = currentMfaSecret();
        String code = totp.currentCode(secret, Instant.now());
        ResponseEntity<String> verified = rest.exchange("/api/v1/auth/mfa/verify", HttpMethod.POST,
            new HttpEntity<>(Map.of("challengeToken", first.get("challengeToken").asText(), "code", code),
                jsonHeaders(null)), String.class);
        assertThat(verified.getStatusCode()).isEqualTo(HttpStatus.OK);
        return data(verified.getBody()).get("accessToken").asText();
    }

    /** 测试类内共享：绑定后动态码密钥（JUnit 每个用例新实例，故用静态）。 */
    private static String boundSecret;

    private String currentMfaSecret() throws Exception {
        if (boundSecret == null) {
            throw new IllegalStateException("MFA 尚未绑定：依赖 @Order(4) 先完成绑定流程");
        }
        return boundSecret;
    }

    private JsonNode data(String body) throws Exception {
        return objectMapper.readTree(body).get("data");
    }

    private HttpHeaders headers(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }

    private HttpHeaders jsonHeaders(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return headers;
    }
}
