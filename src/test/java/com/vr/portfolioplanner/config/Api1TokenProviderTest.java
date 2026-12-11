package com.vr.portfolioplanner.config;

import com.vr.portfolioplanner.config.AuthenticationSetupException.Step;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/** API-1 token flow: login → {@code token} → Auth-Token → {@code access_token} → Authorization header. All offline. */
public class Api1TokenProviderTest {

    private static final Function<String, String> CREDS = Map.of(
        "api1.login.username", "user", "api1.login.password", "pw", "api1.auth.scheme", "Bearer")::get;

    private static String jwt(long exp) {
        return b("{\"alg\":\"none\"}") + "." + b("{\"exp\":" + exp + "}") + ".sig";
    }
    private static String b(String s) { return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8)); }

    private static Api1TokenProvider provider(Function<String, String> cfg, Api1TokenProvider.LoginCall login,
                                              Api1TokenProvider.TokenCall token, AtomicLong clock) {
        return new Api1TokenProvider(cfg, login, token, clock::get);
    }

    private static Api1TokenProvider.HttpResult ok(String body) { return new Api1TokenProvider.HttpResult(200, body); }

    private static void expect(Step step, Runnable r) {
        try { r.run(); Assert.fail("expected AuthenticationSetupException(" + step + ")"); }
        catch (AuthenticationSetupException e) { Assert.assertEquals(e.getStep(), step, e.getMessage()); }
    }

    @Test(groups = "config", description = "Missing credentials fail clearly and never reach the network")
    public void missingCredentials() {
        AtomicInteger calls = new AtomicInteger();
        Api1TokenProvider p = provider(k -> "", (u, pw) -> { calls.incrementAndGet(); return ok("{}"); },
            t -> ok("{}"), new AtomicLong(1000));
        expect(Step.CREDENTIALS_MISSING, p::getAccessToken);
        Assert.assertEquals(calls.get(), 0);
    }

    @Test(groups = "config", description = "Login non-200 → LOGIN_FAILED; the message carries the status but no secrets")
    public void loginFailure() {
        Api1TokenProvider p = provider(CREDS, (u, pw) -> new Api1TokenProvider.HttpResult(401, "{\"token\":\"leak\"}"),
            t -> ok("{}"), new AtomicLong(1000));
        try { p.getAccessToken(); Assert.fail(); }
        catch (AuthenticationSetupException e) {
            Assert.assertEquals(e.getStep(), Step.LOGIN_FAILED);
            Assert.assertTrue(e.getMessage().contains("401"));
            Assert.assertFalse(e.getMessage().contains("leak") || e.getMessage().contains("pw"));
        }
    }

    @Test(groups = "config", description = "Login 200 without a usable 'token' → LOGIN_TOKEN_MISSING")
    public void loginWithoutToken() {
        for (String body : new String[] {"{}", "{\"token\":null}", "{\"token\":\"  \"}", "not json", ""}) {
            Api1TokenProvider p = provider(CREDS, (u, pw) -> ok(body), t -> ok("{}"), new AtomicLong(1000));
            expect(Step.LOGIN_TOKEN_MISSING, p::getAccessToken);
        }
    }

    @Test(groups = "config", description = "Token-create non-200 → TOKEN_CREATE_FAILED; and the login token is forwarded as Auth-Token")
    public void tokenCreateFailure_andLoginTokenForwarded() {
        String[] seen = new String[1];
        Api1TokenProvider p = provider(CREDS, (u, pw) -> ok("{\"token\":\"LOGIN-T\"}"),
            t -> { seen[0] = t; return new Api1TokenProvider.HttpResult(500, ""); }, new AtomicLong(1000));
        expect(Step.TOKEN_CREATE_FAILED, p::getAccessToken);
        Assert.assertEquals(seen[0], "LOGIN-T");
    }

    @Test(groups = "config", description = "Token-create 200 without 'access_token' → ACCESS_TOKEN_MISSING")
    public void accessTokenMissing() {
        Api1TokenProvider p = provider(CREDS, (u, pw) -> ok("{\"token\":\"T\"}"), t -> ok("{\"other\":1}"), new AtomicLong(1000));
        expect(Step.ACCESS_TOKEN_MISSING, p::getAccessToken);
    }

    @Test(groups = "config", description = "Valid flow builds 'Authorization: Bearer <access_token>'")
    public void validAuthorizationHeader() {
        String jwt = jwt(5000);
        Api1TokenProvider p = provider(CREDS, (u, pw) -> ok("{\"token\":\"T\"}"),
            t -> ok("{\"access_token\":\"" + jwt + "\"}"), new AtomicLong(1000));
        Assert.assertEquals(p.getAccessToken(), jwt);
        Assert.assertEquals(p.authorizationHeaderValue(), "Bearer " + jwt);
        Assert.assertEquals(Api1TokenProvider.buildAuthorizationHeader("Token", "abc"), "Token abc");
    }

    @Test(groups = "config", description = "Token is cached until shortly before exp, then refreshed")
    public void cachingAndExpiryRefresh() {
        AtomicLong clock = new AtomicLong(1000);
        AtomicInteger logins = new AtomicInteger();
        Api1TokenProvider p = provider(CREDS, (u, pw) -> { logins.incrementAndGet(); return ok("{\"token\":\"T\"}"); },
            t -> ok("{\"access_token\":\"" + jwt(clock.get() + 600) + "\"}"), clock);
        p.getAccessToken(); p.getAccessToken();
        Assert.assertEquals(logins.get(), 1, "second call within validity must use the cache");
        clock.set(1000 + 600 - Api1TokenProvider.REFRESH_MARGIN_SEC + 1);   // inside the refresh margin
        p.getAccessToken();
        Assert.assertEquals(logins.get(), 2, "token inside the refresh margin must be renewed");
    }

    @Test(groups = "config", description = "forceRefreshToken (used after a 401) always re-runs the flow")
    public void forceRefresh() {
        AtomicInteger logins = new AtomicInteger();
        Api1TokenProvider p = provider(CREDS, (u, pw) -> { logins.incrementAndGet(); return ok("{\"token\":\"T\"}"); },
            t -> ok("{\"access_token\":\"" + jwt(99999) + "\"}"), new AtomicLong(1000));
        p.getAccessToken();
        p.forceRefreshToken();
        Assert.assertEquals(logins.get(), 2);
    }

    @Test(groups = "config", description = "A failed setup is remembered briefly so thousands of rows don't hammer the login endpoint")
    public void failureBackoff() {
        AtomicLong clock = new AtomicLong(1000);
        AtomicInteger logins = new AtomicInteger();
        Api1TokenProvider p = provider(CREDS, (u, pw) -> { logins.incrementAndGet(); return new Api1TokenProvider.HttpResult(500, ""); },
            t -> ok("{}"), clock);
        expect(Step.LOGIN_FAILED, p::getAccessToken);
        expect(Step.LOGIN_FAILED, p::getAccessToken);
        Assert.assertEquals(logins.get(), 1, "second attempt inside the back-off window must not call login again");
        clock.addAndGet(Api1TokenProvider.FAILURE_BACKOFF_SEC + 1);
        expect(Step.LOGIN_FAILED, p::getAccessToken);
        Assert.assertEquals(logins.get(), 2);
    }

    @Test(groups = "config", description = "expiryOf reads exp; falls back to a short TTL when unreadable")
    public void expiryParsing() {
        Assert.assertEquals(Api1TokenProvider.expiryOf(jwt(4242), 10), 4242);
        Assert.assertEquals(Api1TokenProvider.expiryOf("garbage", 10), 10 + Api1TokenProvider.FALLBACK_TTL_SEC);
    }
}
