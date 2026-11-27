package com.guyi.access;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guyi.access.service.MaintenanceService;
import com.guyi.access.util.AesUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.RestTemplate;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end API test: boots the real application context (filters, security chain, JPA, scheduler)
 * against an in-memory database and drives the actual HTTP endpoints.
 *
 * <p>It exists because the previous verification stopped at "compiles + unit tests": nothing proved
 * that the Spring context starts, that the JPQL is valid, or that the security chain behaves. Each
 * step below pins down a defect found during review, so a regression fails the build.
 *
 * <p>Rate limits are raised here so they do not mask the lockout behaviour under test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.jwt.secret=0123456789abcdef0123456789abcdef",
        "app.api-token=test-api-token-0123456789",
        "app.rate-limit.login-max-requests=100",
        "app.rate-limit.max-requests=1000",
        "app.login.max-failed-attempts=5",
        "app.login.lock-minutes=15",
        // NON_KEYWORDS=VALUE: H2 reserves VALUE, but "value" is a legitimate MySQL column name (and
        // part of the schema inherited from the PHP version), so the test database relaxes it instead
        // of the production code being renamed.
        "spring.datasource.url=jdbc:h2:mem:guyi;MODE=MySQL;DB_CLOSE_DELAY=-1;NON_KEYWORDS=VALUE",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class EndToEndApiTest {

    @LocalServerPort
    private int port;

    /** Called directly to exercise the scheduled housekeeping without waiting for its cron. */
    @Autowired
    private MaintenanceService maintenanceService;

    private RestTemplate rest;
    private String baseUrl;

    private final ObjectMapper mapper = new ObjectMapper();

    private static String token;
    private static String appKey;
    private static Integer appId;
    private static String cardCode;

    @BeforeEach
    void setUp() {
        // Streaming must be off: the JDK client cannot read the body of a 401 response to a POST with
        // a streamed body ("cannot retry due to server authentication, in streaming mode"), and this
        // suite deliberately asserts on 401/403 bodies.
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setOutputStreaming(false);
        this.rest = new RestTemplate(factory);
        // 4xx/5xx are part of what this suite asserts on, so they must come back as responses rather
        // than exceptions
        this.rest.setErrorHandler(new ResponseErrorHandler() {
            @Override
            public boolean hasError(ClientHttpResponse response) {
                return false;
            }

            @Override
            public void handleError(ClientHttpResponse response) {
                // never called: hasError always returns false
            }
        });
        this.baseUrl = "http://localhost:" + port;
    }

    // ---------------------------------------------------------------- helpers

    private HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private HttpHeaders authHeaders() {
        HttpHeaders headers = jsonHeaders();
        headers.setBearerAuth(token);
        return headers;
    }

    private JsonNode post(String path, String body, HttpHeaders headers) throws Exception {
        ResponseEntity<String> response = rest.exchange(baseUrl + path, HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
        assertTrue(response.getStatusCode().is2xxSuccessful(),
                "POST " + path + " returned " + response.getStatusCode() + ": " + response.getBody());
        return mapper.readTree(response.getBody());
    }

    private JsonNode get(String path, HttpHeaders headers) throws Exception {
        ResponseEntity<String> response = rest.exchange(baseUrl + path, HttpMethod.GET,
                new HttpEntity<>(headers), String.class);
        assertTrue(response.getStatusCode().is2xxSuccessful(),
                "GET " + path + " returned " + response.getStatusCode() + ": " + response.getBody());
        return mapper.readTree(response.getBody());
    }

    // ---------------------------------------------------------------- steps

    @Test
    @Order(1)
    void healthReportsUpAndNotInstalled() throws Exception {
        JsonNode body = get("/api/health", jsonHeaders());

        assertEquals("UP", body.path("data").path("status").asText(), "database must be reachable");
        assertFalse(body.path("data").path("installed").asBoolean(),
                "a fresh database must report installed=false so the UI can route to the wizard");
    }

    @Test
    @Order(2)
    void installCreatesAdministrator() throws Exception {
        JsonNode body = post("/api/admin/install",
                "{\"admin_password\":\"secret123456\"}", jsonHeaders());

        assertEquals(200, body.path("code").asInt(), body.toString());
        token = body.path("data").path("token").asText();
        assertFalse(token.isEmpty(), "install must return a JWT");
    }

    @Test
    @Order(3)
    void protectedEndpointAnswers401WithoutToken() {
        ResponseEntity<String> response = rest.exchange(baseUrl + "/api/admin/dashboard", HttpMethod.GET,
                new HttpEntity<>(jsonHeaders()), String.class);

        // Was 403 before, which the admin frontend never mapped to a logout
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
    }

    @Test
    @Order(4)
    void createsAppAndGeneratesStandardCardType() throws Exception {
        JsonNode app = post("/api/admin/apps",
                "{\"app_name\":\"E2E App\",\"app_version\":\"1.0\",\"app_notes\":\"\"}", authHeaders());
        appKey = app.path("data").path("app_key").asText();
        assertEquals(64, appKey.length(), "app_key must be 64 hex chars (it is the AES key)");

        JsonNode apps = get("/api/admin/apps", authHeaders());
        appId = apps.path("data").get(0).path("id").asInt();
        assertTrue(appId > 0);

        // type=day without custom_hours: this used to fail with 400 on every standard card type
        JsonNode generated = post("/api/admin/cards/generate",
                "{\"app_id\":" + appId + ",\"type\":\"day\",\"num\":3,\"pre\":\"E2E\",\"note\":\"e2e\"}",
                authHeaders());
        assertEquals(200, generated.path("code").asInt(), generated.toString());
        assertEquals(3, generated.path("data").path("cards").size());
        cardCode = generated.path("data").path("cards").get(0).asText();
        assertTrue(cardCode.startsWith("E2E"));
    }

    @Test
    @Order(5)
    void verifyActivatesCardAndAnswersPhpCompatiblePayload() throws Exception {
        JsonNode response = post("/api/verify",
                "{\"app_key\":\"" + appKey + "\",\"card_code\":\"" + cardCode + "\",\"device_hash\":\"device-abc\"}",
                jsonHeaders());

        // api_encrypt defaults to on and app_key is 64 chars, so the body must be encrypted
        String encrypted = response.path("encrypted_data").asText();
        assertFalse(encrypted.isEmpty(), "encrypted response expected, got: " + response);

        String plaintext = AesUtil.decrypt(encrypted, appKey);
        JsonNode payload = mapper.readTree(plaintext);
        assertEquals(200, payload.path("code").asInt(), plaintext);
        String expireTime = payload.path("data").path("expire_time").asText();
        assertFalse(expireTime.isEmpty(), "activation must return an expiry time: " + plaintext);
        // The PHP backend returned MySQL DATETIME strings and the README example documents that
        // format; LocalDateTime.toString()'s ISO 'T' separator would break every existing SDK.
        assertTrue(expireTime.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"),
                "expire_time must be 'yyyy-MM-dd HH:mm:ss' (space separator, always 2-digit seconds), got: "
                        + expireTime);
    }

    @Test
    @Order(6)
    void dashboardReportsConsistentMetrics() throws Exception {
        JsonNode stats = get("/api/admin/dashboard", authHeaders()).path("data").path("stats");

        assertEquals(3, stats.path("total").asInt());
        assertEquals(2, stats.path("unused").asInt(), "one of the three cards is now activated");
        assertEquals(1, stats.path("used").asInt());
        assertEquals(0, stats.path("banned").asInt());
        assertEquals(0, stats.path("expired").asInt());
        assertEquals(1, stats.path("apps").asInt());
        assertTrue(stats.path("active").asInt() >= 1, "the activated device session must be counted");
    }

    @Test
    @Order(7)
    void cardSearchAppliesFiltersAndSort() throws Exception {
        // Exercises the sentinel-based JPQL (status/appId/type + keyword) that is only validated at runtime
        JsonNode result = get("/api/admin/cards?q=E2E&status=1&type=day&sort=expire_asc&page=0&limit=10",
                authHeaders());

        assertEquals(1, result.path("data").path("total").asInt(), result.toString());
    }

    @Test
    @Order(8)
    void exportOmitsAdministratorCredentialsByDefault() throws Exception {
        ResponseEntity<String> response = rest.exchange(baseUrl + "/api/admin/system/export", HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        JsonNode exported = mapper.readTree(response.getBody());
        assertTrue(exported.has("applications"), "applications must be exported");
        assertFalse(exported.has("admin"), "password hashes must not be exported by default");
    }

    @Test
    @Order(9)
    void blacklistActionRequiresAppKeyAndOwnedDevice() throws Exception {
        // No app_key: anonymous callers must not be able to blacklist arbitrary devices
        ResponseEntity<String> anonymous = rest.exchange(baseUrl + "/api/verify", HttpMethod.POST,
                new HttpEntity<>("{\"action\":\"ban_machine\",\"device_hash\":\"victim-device\"}", jsonHeaders()),
                String.class);
        JsonNode body = mapper.readTree(anonymous.getBody());
        assertEquals(403, body.path("code").asInt(), anonymous.getBody());

        // With a valid app_key but a device that does not belong to it, still refused
        ResponseEntity<String> foreign = rest.exchange(baseUrl + "/api/verify", HttpMethod.POST,
                new HttpEntity<>("{\"action\":\"ban_machine\",\"app_key\":\"" + appKey
                        + "\",\"device_hash\":\"some-other-device\"}", jsonHeaders()), String.class);
        assertEquals(403, mapper.readTree(foreign.getBody()).path("code").asInt(), foreign.getBody());

        // A card bound to the device proves ownership. The action must succeed for the device but
        // must not write a global IP blacklist row (that would hit everyone behind the same NAT).
        JsonNode banned = post("/api/verify",
                "{\"action\":\"ban_machine\",\"app_key\":\"" + appKey + "\",\"card_code\":\"" + cardCode
                        + "\",\"device_hash\":\"device-abc\"}", jsonHeaders());
        assertEquals(200, banned.path("code").asInt(), banned.toString());

        JsonNode blacklist = get("/api/admin/blacklist", authHeaders());
        boolean deviceBanned = false;
        boolean ipBanned = false;
        for (JsonNode row : blacklist.path("data")) {
            if ("device".equals(row.path("type").asText())
                    && "device-abc".equals(row.path("value").asText())) {
                deviceBanned = true;
                assertEquals(appId.intValue(), row.path("appId").asInt(),
                        "ban_machine must scope the row to its application: " + row);
            }
            if ("ip".equals(row.path("type").asText())) {
                ipBanned = true;
            }
        }
        assertTrue(deviceBanned, "the bound device must be blacklisted: " + blacklist);
        assertFalse(ipBanned, "client ban_machine must not blacklist the caller IP: " + blacklist);

        // Admin manual add can target one application; app_id=0 remains global.
        JsonNode adminScoped = post("/api/admin/blacklist",
                "{\"type\":\"device\",\"value\":\"admin-scoped-device\",\"reason\":\"manual\","
                        + "\"app_id\":" + appId + "}", authHeaders());
        assertEquals(200, adminScoped.path("code").asInt(), adminScoped.toString());

        JsonNode afterManual = get("/api/admin/blacklist", authHeaders());
        boolean scopedRow = false;
        for (JsonNode row : afterManual.path("data")) {
            if ("admin-scoped-device".equals(row.path("value").asText())) {
                scopedRow = true;
                assertEquals(appId.intValue(), row.path("appId").asInt(),
                        "admin manual blacklist must keep the selected app id: " + row);
            }
        }
        assertTrue(scopedRow, "admin manual app-scoped blacklist row missing: " + afterManual);
    }

    @Test
    @Order(44)
    void repeatedLoginFailuresLockTheAccount() throws Exception {
        for (int attempt = 1; attempt <= 5; attempt++) {
            ResponseEntity<String> response = rest.exchange(baseUrl + "/api/auth/login", HttpMethod.POST,
                    new HttpEntity<>("{\"username\":\"GuYi\",\"password\":\"wrong\"}", jsonHeaders()),
                    String.class);
            JsonNode body = mapper.readTree(response.getBody());
            assertEquals(401, body.path("code").asInt(), "attempt " + attempt + ": " + response.getBody());
        }

        // Even the correct password is refused while the lock is active
        ResponseEntity<String> locked = rest.exchange(baseUrl + "/api/auth/login", HttpMethod.POST,
                new HttpEntity<>("{\"username\":\"GuYi\",\"password\":\"secret123456\"}", jsonHeaders()),
                String.class);
        JsonNode lockedBody = mapper.readTree(locked.getBody());
        assertEquals(429, lockedBody.path("code").asInt(), locked.getBody());
    }

    @Test
    @Order(45)
    void logoutRevokesPreviouslyIssuedTokens() throws Exception {
        JsonNode logout = post("/api/auth/logout", "{}", authHeaders());
        assertEquals(200, logout.path("code").asInt());

        // The very token used above must now be rejected
        ResponseEntity<String> afterLogout = rest.exchange(baseUrl + "/api/admin/dashboard", HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class);
        assertEquals(HttpStatus.UNAUTHORIZED, afterLogout.getStatusCode(),
                "a revoked token must no longer authenticate");
    }

    @Test
    @Order(10)
    void batchTimeAdjustmentsApplyAndMaintenanceDeactivatesExpiredSessions() throws Exception {
        int cardId = get("/api/admin/cards?q=" + cardCode + "&page=0&limit=5", authHeaders())
                .path("data").path("cards").get(0).path("id").asInt();

        // +12h then -48h: covers the batch add/sub queries (previously MySQL-only native SQL that
        // could not be executed by this test at all)
        assertEquals(200, post("/api/admin/cards/batch-add-time",
                "{\"ids\":[" + cardId + "],\"hours\":12}", authHeaders()).path("code").asInt());
        assertEquals(200, post("/api/admin/cards/batch-sub-time",
                "{\"ids\":[" + cardId + "],\"hours\":48}", authHeaders()).path("code").asInt());

        // The card is past its expiry now, so the housekeeping pass must deactivate its device session
        maintenanceService.deactivateExpiredDevices();

        JsonNode stats = get("/api/admin/dashboard", authHeaders()).path("data").path("stats");
        assertEquals(1, stats.path("expired").asInt(), "the card must now count as expired");
        assertEquals(0, stats.path("active").asInt(), "its device session must have been deactivated");
    }

    @Test
    @Order(11)
    void expiredCardsArePurgedOnlyWhenTheSettingIsEnabled() throws Exception {
        // Default is off: an expired card must survive the purge pass
        maintenanceService.purgeExpiredCardsIfEnabled();
        assertEquals(3, get("/api/admin/dashboard", authHeaders())
                .path("data").path("stats").path("total").asInt(), "purge is off by default");

        // Enabled explicitly through the settings endpoint, the expired card is removed
        assertEquals(200, post("/api/admin/settings",
                "{\"auto_clean_expired_cards\":\"1\"}", authHeaders()).path("code").asInt());
        maintenanceService.purgeExpiredCardsIfEnabled();

        assertEquals(2, get("/api/admin/dashboard", authHeaders())
                .path("data").path("stats").path("total").asInt(), "the expired card must be gone");
    }

    @Test
    @Order(12)
    void apiTokenProtectsAdministrativeVerifyActions() throws Exception {
        // The admin actions inside /api/verify must still demand the configured api_token
        ResponseEntity<String> response = rest.exchange(baseUrl + "/api/verify", HttpMethod.POST,
                new HttpEntity<>("{\"action\":\"generate\",\"app_id\":" + appId + ",\"type\":\"day\",\"num\":1}",
                        jsonHeaders()), String.class);
        JsonNode body = mapper.readTree(response.getBody());
        assertEquals(403, body.path("code").asInt(), response.getBody());

        JsonNode withToken = post("/api/verify",
                "{\"action\":\"generate\",\"app_id\":" + appId + ",\"type\":\"day\",\"num\":1,"
                        + "\"api_token\":\"test-api-token-0123456789\"}", jsonHeaders());
        assertEquals(200, withToken.path("code").asInt(), withToken.toString());
    }

    @Test
    @Order(13)
    void installIsClosedOnceAnAdministratorExists() throws Exception {
        JsonNode body = post("/api/admin/install", "{\"admin_password\":\"another-pass\"}", jsonHeaders());
        assertEquals(400, body.path("code").asInt(), body.toString());
        assertTrue(body.path("msg").asText().contains("已安装"), body.toString());
    }

    @Test
    @Order(14)
    void unknownApiPathAnswersJsonWithoutLeakingInternals() throws Exception {
        ResponseEntity<String> response = rest.exchange(baseUrl + "/api/admin/does-not-exist", HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class);

        // Must not be the HTML whitelabel page: the API answers with its own envelope
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode(),
                "status=" + response.getStatusCode()
                        + " contentType=" + response.getHeaders().getContentType()
                        + " body=" + response.getBody());
        JsonNode body = mapper.readTree(response.getBody());
        assertEquals(404, body.path("code").asInt(), response.getBody());
        assertFalse(body.toString().contains("Exception"), "error bodies must not leak internals");
    }

    /**
     * An unmapped /api/** path has to reach the DispatcherServlet (so it can answer 404) even without
     * a token. Authorizing first would answer 401 for a path that does not exist, which contradicts
     * the documented status codes and hides the real cause from clients.
     */
    @Test
    @Order(20)
    void unknownApiPathAnswers404EvenWithoutToken() throws Exception {
        ResponseEntity<String> response = rest.exchange(baseUrl + "/api/admin/does-not-exist", HttpMethod.GET,
                new HttpEntity<>(jsonHeaders()), String.class);

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode(),
                "an unmapped API path must 404, not 401: body=" + response.getBody());
        JsonNode body = mapper.readTree(response.getBody());
        assertEquals(404, body.path("code").asInt(), response.getBody());
    }

    /**
     * A device ban in app A must not block the same device in app B.
     */
    @Test
    @Order(40)
    void deviceBlacklistIsScopedToItsApplication() throws Exception {
        JsonNode created = post("/api/admin/apps",
                "{\"app_name\":\"Isolation App\",\"app_version\":\"1.0\",\"app_notes\":\"\"}",
                authHeaders());
        String otherKey = created.path("data").path("app_key").asText();
        assertFalse(otherKey.isEmpty(), created.toString());

        int otherAppId = -1;
        for (JsonNode app : get("/api/admin/apps", authHeaders()).path("data")) {
            if ("Isolation App".equals(app.path("app_name").asText())) {
                otherAppId = app.path("id").asInt();
                break;
            }
        }
        assertTrue(otherAppId > 0, "Isolation App must exist");

        String otherCard = post("/api/admin/cards/generate",
                "{\"app_id\":" + otherAppId + ",\"type\":\"day\",\"num\":1,\"pre\":\"ISO\"}",
                authHeaders()).path("data").path("cards").get(0).asText();
        JsonNode response = post("/api/verify",
                "{\"app_key\":\"" + otherKey + "\",\"card_code\":\"" + otherCard
                        + "\",\"device_hash\":\"device-abc\"}", jsonHeaders());

        String encrypted = response.path("encrypted_data").asText();
        assertFalse(encrypted.isEmpty(),
                "app A's device ban leaked into app B (or activation failed): " + response);
        JsonNode payload = mapper.readTree(AesUtil.decrypt(encrypted, otherKey));
        assertEquals(200, payload.path("code").asInt(), payload.toString());
    }

    /**
     * Unbinding must require both a valid app_key and the device currently bound to the card;
     * the card code alone used to be enough to repeatedly deduct 12 hours.
     */
    @Test
    @Order(41)
    void unbindRequiresAppKeyAndBoundDevice() throws Exception {
        int currentAppId = -1;
        for (JsonNode app : get("/api/admin/apps", authHeaders()).path("data")) {
            if ("E2E App".equals(app.path("app_name").asText())) {
                currentAppId = app.path("id").asInt();
                break;
            }
        }
        assertTrue(currentAppId > 0, "E2E App must exist");
        String code = post("/api/admin/cards/generate",
                "{\"app_id\":" + currentAppId + ",\"type\":\"day\",\"num\":1,\"pre\":\"UBD\"}",
                authHeaders()).path("data").path("cards").get(0).asText();

        JsonNode activated = post("/api/verify",
                "{\"app_key\":\"" + appKey + "\",\"card_code\":\"" + code
                        + "\",\"device_hash\":\"unbind-device\"}", jsonHeaders());
        String encrypted = activated.path("encrypted_data").asText();
        assertFalse(encrypted.isEmpty(), "activation response should be encrypted: " + activated);
        JsonNode payload = mapper.readTree(AesUtil.decrypt(encrypted, appKey));
        assertEquals(200, payload.path("code").asInt(), payload.toString());

        JsonNode anonymous = post("/api/verify",
                "{\"action\":\"unbind\",\"card_code\":\"" + code + "\"}", jsonHeaders());
        assertEquals(403, anonymous.path("code").asInt(), anonymous.toString());

        JsonNode wrongDevice = post("/api/verify",
                "{\"action\":\"unbind\",\"app_key\":\"" + appKey + "\",\"card_code\":\"" + code
                        + "\",\"device_hash\":\"other-device\"}", jsonHeaders());
        assertEquals(400, wrongDevice.path("code").asInt(), wrongDevice.toString());

        JsonNode ok = post("/api/verify",
                "{\"action\":\"unbind\",\"app_key\":\"" + appKey + "\",\"card_code\":\"" + code
                        + "\",\"device_hash\":\"unbind-device\"}", jsonHeaders());
        assertEquals(200, ok.path("code").asInt(), ok.toString());
        assertTrue(ok.path("msg").asText().contains("解绑成功"), ok.toString());
    }

    /**
     * "Activated" without an expiry is a state verifyCard() can never satisfy (it reports the card as
     * expired forever). The PHP schema made expire_time NOT NULL, so a migration file carrying such a
     * row is malformed: importing it as-is would create a permanently dead card, so it is demoted to
     * unused and can still be activated normally afterwards.
     */
    @Test
    @Order(42)
    void importDemotesActivatedCardWithoutExpiry() throws Exception {
        // The import wipes every table, so the payload carries its own application row with a fresh
        // app_key (reusing the old one collides with the unique index while H2 replays the identity
        // sequence). It must be 64 hex chars: the app_key doubles as the AES-256 key.
        byte[] keyBytes = new byte[32];
        new java.security.SecureRandom().nextBytes(keyBytes);
        StringBuilder hex = new StringBuilder(64);
        for (byte b : keyBytes) {
            hex.append(String.format("%02x", b));
        }
        String freshKey = hex.toString();
        String payload = "{\"applications\":[{\"id\":1,\"app_name\":\"Import App\",\"app_key\":\"" + freshKey + "\"}],"
                + "\"cards\":[{\"card_code\":\"NOEXPIRY1\",\"card_type\":\"day\",\"status\":1,"
                + "\"device_hash\":\"ghost-device\",\"appId\":1,\"duration\":0}]}";
        assertEquals(200, importBackup(payload).path("code").asInt());

        JsonNode found = get("/api/admin/cards?q=NOEXPIRY1&page=0&limit=5", authHeaders())
                .path("data").path("cards");
        assertEquals(1, found.size(), "the card must have been imported");
        assertEquals(0, found.get(0).path("status").asInt(),
                "a status=1 card with no expiry must be imported as unused");

        // ...and it is now usable: activating it sets a real expiry
        JsonNode verify = post("/api/verify",
                "{\"app_key\":\"" + freshKey + "\",\"card_code\":\"NOEXPIRY1\",\"device_hash\":\"fresh-device\"}",
                jsonHeaders());
        String encrypted = verify.path("encrypted_data").asText();
        assertFalse(encrypted.isEmpty(),
                "activation must answer an encrypted payload, got: " + verify);
        String plaintext = AesUtil.decrypt(encrypted, freshKey);
        assertEquals(200, mapper.readTree(plaintext).path("code").asInt(), plaintext);
        assertFalse(mapper.readTree(plaintext).path("data").path("expire_time").asText().isEmpty(), plaintext);
    }

    /** The import endpoint takes a multipart file named "file", like the admin UI sends. */
    private JsonNode importBackup(String json) throws Exception {
        // Start from the auth headers so the bearer token survives the multipart content type
        HttpHeaders headers = authHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        org.springframework.core.io.ByteArrayResource resource =
                new org.springframework.core.io.ByteArrayResource(json.getBytes("UTF-8")) {
                    @Override
                    public String getFilename() {
                        return "backup.json";
                    }
                };
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("file", resource);
        ResponseEntity<String> response = rest.exchange(baseUrl + "/api/admin/system/import", HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
        assertTrue(response.getStatusCode().is2xxSuccessful(),
                "import returned " + response.getStatusCode() + ": " + response.getBody());
        return mapper.readTree(response.getBody());
    }

    /**
     * Unbanning a card that was never activated cannot restore "activated" (it has no expiry). The
     * endpoint must report the state it actually wrote instead of claiming the requested one.
     */
    @Test
    @Order(43)
    void unbanningNeverActivatedCardReportsTheStateItWrote() throws Exception {
        // Re-read the app id: the import test before this one rewrites the ids the database assigns
        int currentAppId = get("/api/admin/apps", authHeaders())
                .path("data").get(0).path("id").asInt();
        assertTrue(currentAppId > 0, "an application must exist to attach the card to");

        JsonNode generated = post("/api/admin/cards/generate",
                "{\"app_id\":" + currentAppId + ",\"type\":\"day\",\"num\":1,\"pre\":\"NVB\"}", authHeaders());
        String code = generated.path("data").path("cards").get(0).asText();
        int id = get("/api/admin/cards?q=" + code + "&page=0&limit=5", authHeaders())
                .path("data").path("cards").get(0).path("id").asInt();

        // The UI offers "ban" for any card that is not already banned, including unused ones
        assertEquals(200, put("/api/admin/cards/" + id + "/status", "{\"status\":2}", authHeaders())
                .path("code").asInt());
        JsonNode unban = put("/api/admin/cards/" + id + "/status", "{\"status\":1}", authHeaders());
        assertEquals(200, unban.path("code").asInt(), unban.toString());
        assertEquals(0, unban.path("data").path("status").asInt(),
                "unbanning a never-activated card resolves to unused (0), not activated (1)");
        assertEquals(0, get("/api/admin/cards?q=" + code + "&page=0&limit=5", authHeaders())
                .path("data").path("cards").get(0).path("status").asInt());
    }

    /**
     * The prefix becomes part of card_code, which the admin UI copies straight into
     * onclick="copy('...')". A quote or angle bracket in it would break out of that context, so the
     * generator must reject anything outside [A-Za-z0-9_-].
     */
    @Test
    @Order(21)
    void cardPrefixIsRestrictedToSafeCharacters() throws Exception {
        // JSON-escape each payload so the request itself stays valid: the point under test is the
        // server-side whitelist, not Jackson's parser.
        for (String bad : new String[]{"<script>", "a'b", "a\"b", "a;b", "a b", "%' OR 1=1--"}) {
            String escaped = bad.replace("\\", "\\\\").replace("\"", "\\\"");
            JsonNode rejected = post("/api/admin/cards/generate",
                    "{\"app_id\":" + appId + ",\"type\":\"day\",\"num\":1,\"pre\":\"" + escaped + "\"}",
                    authHeaders());
            assertEquals(400, rejected.path("code").asInt(),
                    "prefix must be rejected: " + bad + " -> " + rejected);
        }
        // A well-formed prefix still works
        JsonNode ok = post("/api/admin/cards/generate",
                "{\"app_id\":" + appId + ",\"type\":\"day\",\"num\":1,\"pre\":\"VIP-2026_\"}", authHeaders());
        assertEquals(200, ok.path("code").asInt(), ok.toString());
        assertTrue(ok.path("data").path("cards").get(0).asText().startsWith("VIP-2026_"), ok.toString());
    }

    private JsonNode put(String path, String body, HttpHeaders headers) throws Exception {
        ResponseEntity<String> response = rest.exchange(baseUrl + path, HttpMethod.PUT,
                new HttpEntity<>(body, headers), String.class);
        assertTrue(response.getStatusCode().is2xxSuccessful(),
                "PUT " + path + " returned " + response.getStatusCode() + ": " + response.getBody());
        return mapper.readTree(response.getBody());
    }
}
