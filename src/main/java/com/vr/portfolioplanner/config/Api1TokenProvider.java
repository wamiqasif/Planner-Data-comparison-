package com.vr.portfolioplanner.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vr.portfolioplanner.config.AuthenticationSetupException.Step;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Supplies the JWT access token API-1 requires in its {@code Authorization} header.
 *
 * <h3>Flow</h3>
 * <ol>
 *   <li>{@code POST api1.login.url} (multipart: username, password, device, platform) →
 *       response field {@code token}.</li>
 *   <li>{@code POST api1.token.url} with header {@code Auth-Token: <token>} →
 *       response field {@code access_token} (the JWT).</li>
 *   <li>{@code Authorization: Bearer <access_token>} is then sent to the planner endpoint.</li>
 * </ol>
 *
 * <p>The JWT is cached process-wide and refreshed shortly before its {@code exp} claim, so
 * concurrent data-provider threads share one login. Any failure throws
 * {@link AuthenticationSetupException} naming the failing step — it never degrades to "call the API
 * without a token". A failure is remembered for {@link #FAILURE_BACKOFF_SEC} so a broken login is not
 * re-attempted once per test row (thousands of rows would otherwise hammer the login endpoint).
 *
 * <p>Security: credentials, tokens and response bodies are never logged or put in exception messages.
 */
public final class Api1TokenProvider {

    private static final Logger log = LoggerFactory.getLogger(Api1TokenProvider.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Refresh this many seconds before the JWT actually expires. */
    static final long REFRESH_MARGIN_SEC = 60;
    /** Used when the JWT has no readable exp claim. */
    static final long FALLBACK_TTL_SEC = 300;
    /** How long a failed setup is remembered before another login is attempted. */
    static final long FAILURE_BACKOFF_SEC = 30;

    private static final Pattern EXP = Pattern.compile("\"exp\"\\s*:\\s*(\\d+)");

    /** Status + body of one auth HTTP call (the body is parsed here and never logged). */
    record HttpResult(int status, String body) {}

    @FunctionalInterface interface LoginCall { HttpResult call(String username, String password); }
    @FunctionalInterface interface TokenCall { HttpResult call(String loginToken); }

    private static final Api1TokenProvider INSTANCE = createDefault();

    private final Function<String, String> config;
    private final LoginCall login;
    private final TokenCall tokenCreate;
    private final LongSupplier nowSec;

    private String cachedToken;
    private long   cachedExpiryEpochSec;
    private AuthenticationSetupException lastFailure;
    private long   lastFailureAtSec;

    Api1TokenProvider(Function<String, String> config, LoginCall login, TokenCall tokenCreate, LongSupplier nowSec) {
        this.config = config;
        this.login = login;
        this.tokenCreate = tokenCreate;
        this.nowSec = nowSec;
    }

    public static Api1TokenProvider getInstance() {
        return INSTANCE;
    }

    private static Api1TokenProvider createDefault() {
        ConfigReader cfg = ConfigReader.getInstance();
        return new Api1TokenProvider(
            key -> cfg.get(key, ""),
            (user, pass) -> {
                var req = RestAssured.given()
                    .multiPart("username", user)
                    .multiPart("password", pass)
                    .multiPart("device",   orDefault(cfg.get("api1.login.device", ""), "android"))
                    .multiPart("platform", orDefault(cfg.get("api1.login.platform", ""), "VROAPP"));
                header(req, "Authorization", cfg.get("api1.login.authorization", ""));
                header(req, "json-api-key",  cfg.get("api1.login.json.api.key", ""));
                header(req, "app-platform",  cfg.get("api1.login.header.app.platform", ""));
                header(req, "app-type",      cfg.get("api1.login.header.app.type", ""));
                header(req, "app-version",   cfg.get("api1.login.header.app.version", ""));
                header(req, "site-code",     cfg.get("api1.login.header.site.code", ""));
                Response r = req.post(cfg.get("api1.login.url"));
                return new HttpResult(r.getStatusCode(), r.getBody().asString());
            },
            loginToken -> {
                Response r = RestAssured.given().header("Auth-Token", loginToken)
                    .post(cfg.get("api1.token.url"));
                return new HttpResult(r.getStatusCode(), r.getBody().asString());
            },
            () -> System.currentTimeMillis() / 1000);
    }

    /**
     * Discards the cached JWT and immediately runs a fresh login → access-token flow.
     * Used after API-1 answers 401. Thread-safe: the lock is shared with {@link #getAccessToken()}.
     */
    public synchronized String forceRefreshToken() {
        log.info("Forcing API-1 access token refresh");
        cachedToken = null;
        cachedExpiryEpochSec = 0;
        lastFailure = null;
        return getAccessToken();
    }

    /**
     * Returns a valid JWT access token, logging in / refreshing as needed.
     *
     * @throws AuthenticationSetupException naming the failing step; never returns null/blank
     */
    public synchronized String getAccessToken() {
        long now = nowSec.getAsLong();
        if (cachedToken != null && now < cachedExpiryEpochSec - REFRESH_MARGIN_SEC) {
            return cachedToken;
        }
        cachedToken = null;
        if (lastFailure != null && now - lastFailureAtSec < FAILURE_BACKOFF_SEC) {
            throw lastFailure;
        }

        try {
            String username = config.apply("api1.login.username");
            String password = config.apply("api1.login.password");
            if (username == null || username.isBlank() || password == null || password.isBlank()) {
                throw new AuthenticationSetupException(Step.CREDENTIALS_MISSING,
                    "api1.login.username / api1.login.password (or API1_LOGIN_USERNAME / API1_LOGIN_PASSWORD) "
                    + "are not configured — set them in config-local.properties or the environment");
            }
            String loginToken = extractLoginToken(login.call(username, password));
            String jwt        = extractAccessToken(tokenCreate.call(loginToken));
            cachedToken          = jwt;
            cachedExpiryEpochSec = expiryOf(jwt, now);
            lastFailure = null;
            log.info("API-1 access token obtained (valid for ~{}s)", cachedExpiryEpochSec - now);
            return jwt;
        } catch (AuthenticationSetupException e) {
            lastFailure = e;
            lastFailureAtSec = now;
            log.error("{}", e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            AuthenticationSetupException wrapped = new AuthenticationSetupException(Step.LOGIN_FAILED,
                "unexpected " + e.getClass().getSimpleName() + " while contacting the login/token endpoints", e);
            lastFailure = wrapped;
            lastFailureAtSec = now;
            log.error("{}", wrapped.getMessage());
            throw wrapped;
        }
    }

    /** {@code Authorization} header value for the current token, e.g. {@code Bearer <jwt>}. */
    public String authorizationHeaderValue() {
        return buildAuthorizationHeader(orDefault(config.apply("api1.auth.scheme"), "Bearer"), getAccessToken());
    }

    static String buildAuthorizationHeader(String scheme, String accessToken) {
        return scheme + " " + accessToken;
    }

    // -------------------------------------------------------------------------
    // Response parsing (package-private for unit tests)
    // -------------------------------------------------------------------------

    static String extractLoginToken(HttpResult r) {
        if (r == null || r.status() != 200) {
            throw new AuthenticationSetupException(Step.LOGIN_FAILED,
                "login endpoint returned HTTP " + (r == null ? "none" : r.status()));
        }
        String token = textField(r.body(), "token");
        if (token == null) {
            throw new AuthenticationSetupException(Step.LOGIN_TOKEN_MISSING,
                "login returned HTTP 200 but the response has no non-blank 'token' field");
        }
        return token;
    }

    static String extractAccessToken(HttpResult r) {
        if (r == null || r.status() != 200) {
            throw new AuthenticationSetupException(Step.TOKEN_CREATE_FAILED,
                "token-create endpoint returned HTTP " + (r == null ? "none" : r.status()));
        }
        String jwt = textField(r.body(), "access_token");
        if (jwt == null) {
            throw new AuthenticationSetupException(Step.ACCESS_TOKEN_MISSING,
                "token-create returned HTTP 200 but the response has no non-blank 'access_token' field");
        }
        return jwt;
    }

    private static String textField(String body, String field) {
        try {
            JsonNode v = MAPPER.readTree(body == null ? "" : body).path(field);
            if (v.isMissingNode() || v.isNull()) return null;
            String t = v.asText("").trim();
            return t.isEmpty() ? null : t;
        } catch (Exception e) {
            return null;
        }
    }

    static long expiryOf(String jwt, long now) {
        try {
            String payload = new String(
                Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), StandardCharsets.UTF_8);
            Matcher m = EXP.matcher(payload);
            if (m.find()) return Long.parseLong(m.group(1));
        } catch (Exception ignored) {
            // fall through to default TTL
        }
        return now + FALLBACK_TTL_SEC;
    }

    private static void header(io.restassured.specification.RequestSpecification req, String name, String value) {
        if (value != null && !value.isBlank()) req.header(name, value);
    }

    private static String orDefault(String v, String dflt) {
        return v == null || v.isBlank() ? dflt : v;
    }
}
