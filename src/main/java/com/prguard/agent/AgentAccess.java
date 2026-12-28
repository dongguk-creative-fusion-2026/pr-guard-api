package com.prguard.agent;

import com.prguard.common.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgentAccess {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcClient jdbc;

    public AgentAccess(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public Device start() {
        jdbc.sql("DELETE FROM agent_devices WHERE expires_at <= now()").update();
        jdbc.sql("DELETE FROM agent_sessions WHERE expires_at <= now()").update();
        String device = random(32);
        String code = random(8).toUpperCase(java.util.Locale.ROOT);
        jdbc.sql("INSERT INTO agent_devices (device_hash, user_code) VALUES (?, ?)")
                .param(hash(device)).param(code).update();
        return new Device(device, code, 600);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public String approve(String code, long user) {
        if (!jdbc.sql("SELECT EXISTS (SELECT 1 FROM agent_project_members WHERE github_user_id = ?)")
                .param(user).query(Boolean.class).single()) {
            deny(code);
            throw forbidden();
        }
        var grant = jdbc.sql("""
                UPDATE agent_devices SET github_user_id = ?
                WHERE user_code = ? AND github_user_id IS NULL AND NOT denied AND expires_at > now()
                RETURNING device_hash
                """).param(user).param(code).query(String.class).optional().orElseThrow(AgentAccess::expired);
        return issue(user, grant);
    }

    public void deny(String code) {
        jdbc.sql("UPDATE agent_devices SET denied = true WHERE user_code = ? AND github_user_id IS NULL")
                .param(code).update();
    }

    @Transactional
    public String exchange(String device) {
        var consumed = jdbc.sql("""
                DELETE FROM agent_devices WHERE device_hash = ? AND github_user_id IS NOT NULL
                  AND expires_at > now() RETURNING github_user_id
                """).param(hash(device)).query(Long.class).optional();
        if (consumed.isPresent()) return issue(consumed.get(), hash(device));
        boolean denied = jdbc.sql("SELECT denied FROM agent_devices WHERE device_hash = ? AND expires_at > now()")
                .param(hash(device)).query(Boolean.class).optional().orElseThrow(AgentAccess::expired);
        if (denied) throw new ApiException(HttpStatus.FORBIDDEN, "AUTH_DENIED", "연결이 승인되지 않았습니다.");
        throw new ApiException(HttpStatus.CONFLICT, "AUTH_PENDING", "브라우저 승인을 기다립니다.");
    }

    private String issue(long user, String grant) {
        String token = random(32);
        jdbc.sql("INSERT INTO agent_sessions (token_hash, github_user_id, grant_id) VALUES (?, ?, ?)")
                .param(hash(token)).param(user).param(grant).update();
        return token;
    }

    public long user(String header) {
        if (header == null || !header.matches("Bearer [0-9a-f]{64}")) throw unauthorized();
        return jdbc.sql("SELECT github_user_id FROM agent_sessions WHERE token_hash = ? AND expires_at > now()")
                .param(hash(header.substring(7))).query(Long.class).optional().orElseThrow(AgentAccess::unauthorized);
    }

    public void revoke(String header) {
        user(header);
        jdbc.sql("DELETE FROM agent_sessions WHERE grant_id = (SELECT grant_id FROM agent_sessions WHERE token_hash = ?)")
                .param(hash(header.substring(7))).update();
    }

    public java.util.List<String> repositories(long user) {
        return jdbc.sql("""
                SELECT p.owner || '/' || p.name FROM projects p
                JOIN agent_project_members m ON m.project_id = p.id
                WHERE m.github_user_id = ? ORDER BY p.owner, p.name
                """).param(user).query(String.class).list();
    }

    public void requireMember(long user, long project) {
        if (!jdbc.sql("SELECT EXISTS (SELECT 1 FROM agent_project_members WHERE github_user_id = ? AND project_id = ?)")
                .param(user).param(project).query(Boolean.class).single()) throw forbidden();
    }

    private static String random(int bytes) {
        byte[] value = new byte[bytes];
        RANDOM.nextBytes(value);
        return HexFormat.of().formatHex(value);
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ApiException expired() {
        return new ApiException(HttpStatus.GONE, "AUTH_EXPIRED", "로그인을 다시 시작하세요.");
    }

    private static ApiException unauthorized() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "로그인이 필요합니다.");
    }

    private static ApiException forbidden() {
        return new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "프로젝트 접근 권한이 없습니다.");
    }

    public record Device(String deviceCode, String userCode, int expiresIn) {}
}
