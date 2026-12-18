package org.cloud.sonic.controller.controller;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpSession;
import org.cloud.sonic.common.config.WhiteUrl;
import org.cloud.sonic.common.http.RespModel;
import org.cloud.sonic.common.tools.JWTTokenTool;
import org.cloud.sonic.controller.models.domain.Users;
import org.cloud.sonic.controller.models.interfaces.UserLoginType;
import org.cloud.sonic.controller.services.UsersService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/users/login/feishu")
public class FeishuLoginController {
    private static final String ATTEMPT = FeishuLoginController.class.getName();
    private static final String OPEN_API = "https://open.feishu.cn/open-apis/authen/";
    private final UsersService usersService;
    private final JWTTokenTool jwtTokenTool;
    private final RestTemplate http;
    private final String appId;
    private final String appSecret;
    private final String redirectUri;

    public FeishuLoginController(UsersService usersService, JWTTokenTool jwtTokenTool,
                                 RestTemplateBuilder builder,
                                 @Value("${FEISHU_APP_ID:}") String appId,
                                 @Value("${FEISHU_APP_SECRET:}") String appSecret,
                                 @Value("${FEISHU_REDIRECT_URI:}") String redirectUri) {
        this.usersService = usersService;
        this.jwtTokenTool = jwtTokenTool;
        this.http = builder.setConnectTimeout(Duration.ofSeconds(5))
                .setReadTimeout(Duration.ofSeconds(10)).build();
        this.appId = appId;
        this.appSecret = appSecret;
        this.redirectUri = redirectUri;
    }

    public boolean isEnabled() {
        return !appId.isBlank() && !appSecret.isBlank() && !redirectUri.isBlank();
    }

    @WhiteUrl
    @PostMapping("/start")
    public RespModel<String> start(HttpSession session) {
        if (!isEnabled()) {
            return failure();
        }
        String state = UUID.randomUUID().toString();
        String verifier = UUID.randomUUID().toString() + UUID.randomUUID();
        session.setAttribute(ATTEMPT, new LoginAttempt(state, verifier, Instant.now().plusSeconds(600)));
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(verifier));
        return new RespModel<>(2000, "ok.login",
                "https://accounts.feishu.cn/open-apis/authen/v1/authorize?response_type=code"
                        + "&client_id=" + URLEncoder.encode(appId, StandardCharsets.UTF_8)
                        + "&redirect_uri=" + URLEncoder.encode(redirectUri, StandardCharsets.UTF_8)
                        + "&state=" + state + "&code_challenge=" + challenge + "&code_challenge_method=S256");
    }

    @WhiteUrl
    @PostMapping("/complete")
    public RespModel<String> complete(@RequestBody Callback callback, HttpSession session) {
        LoginAttempt attempt;
        synchronized (org.springframework.web.util.WebUtils.getSessionMutex(session)) {
            attempt = (LoginAttempt) session.getAttribute(ATTEMPT);
            if (!isEnabled() || attempt == null || !attempt.state().equals(callback.state())
                    || !Instant.now().isBefore(attempt.expiresAt())) {
                return failure();
            }
            session.removeAttribute(ATTEMPT);
        }
        if (callback.code() == null || callback.code().isBlank()) {
            return failure();
        }

        String openId;
        String displayName;
        try {
            JsonNode token = http.postForObject(OPEN_API + "v2/oauth/token", Map.of(
                    "grant_type", "authorization_code", "client_id", appId, "client_secret", appSecret,
                    "code", callback.code(), "redirect_uri", redirectUri, "code_verifier", attempt.verifier()),
                    JsonNode.class);
            if (token == null || token.path("code").asInt(-1) != 0 || token.path("access_token").asText().isBlank()) {
                return failure();
            }
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(token.path("access_token").asText());
            JsonNode profile = http.exchange(OPEN_API + "v1/user_info", HttpMethod.GET,
                    new HttpEntity<>(headers), JsonNode.class).getBody();
            if (profile == null || profile.path("code").asInt(-1) != 0) {
                return failure();
            }
            JsonNode userInfo = profile.path("data");
            openId = userInfo.path("open_id").asText();
            displayName = userInfo.path("name").asText("").strip();
            if (displayName.isEmpty()) {
                displayName = userInfo.path("en_name").asText("").strip();
            }
            if (displayName.codePointCount(0, displayName.length()) > 255) {
                displayName = displayName.substring(0, displayName.offsetByCodePoints(0, 255));
            }
        } catch (RestClientException e) {
            return failure();
        }
        if (openId.isBlank()) {
            return failure();
        }

        String userName = UserLoginType.FEISHU_PREFIX + java.util.HexFormat.of()
                .formatHex(sha256(appId + ":" + openId));
        Users user = usersService.findByUserName(userName);
        if (user == null) {
            try {
                usersService.save(new Users().setUserName(userName).setPassword("")
                        .setSource(UserLoginType.FEISHU).setUserRole(2));
            } catch (DuplicateKeyException e) {
                // Another first login may have created this account concurrently.
            }
            user = usersService.findByUserName(userName);
        }
        if (user == null || !UserLoginType.FEISHU.equals(user.getSource())) {
            return failure();
        }
        if (!displayName.isEmpty() && !displayName.equals(user.getDisplayName())) {
            usersService.lambdaUpdate().eq(Users::getId, user.getId())
                    .set(Users::getDisplayName, displayName).update();
        }
        return new RespModel<>(2000, "ok.login", jwtTokenTool.getToken(user.getUserName()));
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static RespModel<String> failure() {
        return new RespModel<>(2001, "fail.login");
    }

    public record Callback(String code, String state) {}
    private record LoginAttempt(String state, String verifier, Instant expiresAt) {}
}
