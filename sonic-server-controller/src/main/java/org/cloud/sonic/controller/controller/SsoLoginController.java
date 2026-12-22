package org.cloud.sonic.controller.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.cloud.sonic.common.config.WhiteUrl;
import org.cloud.sonic.common.http.RespModel;
import org.cloud.sonic.common.tools.JWTTokenTool;
import org.cloud.sonic.controller.models.domain.Users;
import org.cloud.sonic.controller.models.interfaces.UserLoginType;
import org.cloud.sonic.controller.services.UsersService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.web.bind.annotation.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 质量平台门户 SSO 免登。
 *
 * <p>票据格式与门户 {@code app/auth/sso.py} 一致：
 * {@code base64url(payload).base64url(hmac_sha256(QP_SSO_SECRET, payload_b64))}，
 * payload 字段 union_id / open_id / name / email / exp / jti，一次性使用。
 *
 * <p>账号复用现有飞书登录的派生规则（feishu_ + sha256(appId:openId)），
 * 票据带 open_id 时可直接找回同一账号；未带 open_id 时退化为按 union_id 派生，
 * 保证不会把同一个人的历史数据分裂到两个账号。
 */
@RestController
@Tag(name = "用户体系相关")
@RequestMapping("/users/login/sso")
public class SsoLoginController {
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 已消费的 jti -> 过期时间戳，进程内防重放（重启清空属预期）。 */
    private static final Map<String, Long> CONSUMED_JTI = new ConcurrentHashMap<>();

    private final UsersService usersService;
    private final JWTTokenTool jwtTokenTool;
    private final String secret;
    private final String appId;

    public SsoLoginController(UsersService usersService, JWTTokenTool jwtTokenTool,
                              @Value("${QP_SSO_SECRET:}") String secret,
                              @Value("${FEISHU_APP_ID:}") String appId) {
        this.usersService = usersService;
        this.jwtTokenTool = jwtTokenTool;
        this.secret = secret == null ? "" : secret.strip();
        this.appId = appId == null ? "" : appId.strip();
    }

    @WhiteUrl
    @PostMapping
    public RespModel<String> login(@RequestBody SsoCallback callback) {
        JsonNode payload;
        try {
            payload = verifyTicket(callback == null ? null : callback.ticket());
        } catch (SsoException e) {
            return failure();
        }

        String unionId = payload.path("union_id").asText("").strip();
        if (unionId.isEmpty()) {
            return failure();
        }
        String openId = payload.path("open_id").asText("").strip();
        String displayName = payload.path("name").asText("").strip();
        if (displayName.codePointCount(0, displayName.length()) > 255) {
            displayName = displayName.substring(0, displayName.offsetByCodePoints(0, 255));
        }

        String userName = deriveUserName(unionId, openId);
        Users user = usersService.findByUserName(userName);
        if (user == null) {
            try {
                usersService.save(new Users().setUserName(userName).setPassword("")
                        .setSource(UserLoginType.FEISHU).setUserRole(2)
                        .setDisplayName(displayName.isEmpty() ? null : displayName));
            } catch (DuplicateKeyException e) {
                // 并发首登时可能已被另一请求创建。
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

    /** 与 FeishuLoginController 相同的账号派生：有 open_id 时复用既有飞书账号。 */
    private String deriveUserName(String unionId, String openId) {
        String seed = !openId.isEmpty()
                ? appId + ":" + openId
                : appId + ":union:" + unionId;
        return UserLoginType.FEISHU_PREFIX + HexFormat.of().formatHex(sha256(seed));
    }

    private JsonNode verifyTicket(String ticket) throws SsoException {
        if (secret.isEmpty()) {
            throw new SsoException("SSO secret not configured");
        }
        if (ticket == null || ticket.isBlank()) {
            throw new SsoException("empty ticket");
        }
        int dot = ticket.indexOf('.');
        if (dot <= 0 || dot != ticket.lastIndexOf('.') || dot == ticket.length() - 1) {
            throw new SsoException("malformed ticket");
        }
        String payloadB64 = ticket.substring(0, dot);
        String sig = ticket.substring(dot + 1);
        String expected = base64Url(hmacSha256(secret, payloadB64.getBytes(StandardCharsets.US_ASCII)));
        if (!MessageDigest.isEqual(sig.getBytes(StandardCharsets.US_ASCII),
                expected.getBytes(StandardCharsets.US_ASCII))) {
            throw new SsoException("bad signature");
        }

        JsonNode payload;
        try {
            byte[] raw = Base64.getUrlDecoder().decode(padBase64(payloadB64));
            payload = JSON.readTree(raw);
        } catch (Exception e) {
            throw new SsoException("bad payload");
        }
        if (payload == null || !payload.isObject()) {
            throw new SsoException("bad payload");
        }
        long now = System.currentTimeMillis() / 1000L;
        long exp = payload.path("exp").asLong(0);
        if (exp < now) {
            throw new SsoException("expired");
        }
        String jti = payload.path("jti").asText("").strip();
        if (!jti.isEmpty()) {
            CONSUMED_JTI.entrySet().removeIf(entry -> entry.getValue() < now);
            if (CONSUMED_JTI.putIfAbsent(jti, exp) != null) {
                throw new SsoException("ticket already used");
            }
        }
        return payload;
    }

    private static byte[] hmacSha256(String key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String base64Url(byte[] raw) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static String padBase64(String value) {
        int mod = value.length() % 4;
        return mod == 0 ? value : value + "=".repeat(4 - mod);
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static RespModel<String> failure() {
        return new RespModel<>(2001, "fail.login");
    }

    public record SsoCallback(String ticket) {}

    private static class SsoException extends Exception {
        SsoException(String message) {
            super(message);
        }
    }
}
