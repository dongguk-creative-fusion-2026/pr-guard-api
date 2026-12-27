package com.prguard.agent;

import com.prguard.common.ApiException;
import com.prguard.common.ApiTokenProperties;
import com.prguard.pipeline.WebLinks;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
public class AgentLoginController {
    private final AgentAccess access;
    private final ApiTokenProperties serverToken;
    private final WebLinks links;

    public AgentLoginController(AgentAccess access, ApiTokenProperties serverToken, WebLinks links) {
        this.access = access;
        this.serverToken = serverToken;
        this.links = links;
    }

    @PostMapping("/api/v1/auth/device")
    public Login start() {
        if (!serverToken.enabled() || links.webUrl() == null || links.webUrl().isBlank()) throw unavailable();
        var device = access.start();
        return new Login(device.deviceCode(), device.userCode(), device.expiresIn(),
                links.webUrl().replaceAll("/$", "") + "/agent/connect?code=" + device.userCode());
    }

    @PostMapping("/api/v1/auth/token")
    public Map<String, String> exchange(@Valid @RequestBody Exchange request) {
        return Map.of("accessToken", access.exchange(request.deviceCode()));
    }

    // Only the web server may attest to an identity after its GitHub OAuth callback.
    // ApiTokenFilter enforces X-Api-Token for this internal path.
    @PostMapping("/api/agent-internal/approve")
    public Map<String, String> approve(@Valid @RequestBody Approval request) {
        if (!serverToken.enabled()) throw unavailable();
        return Map.of("browserToken", access.approve(request.userCode(), request.githubUserId()));
    }

    @DeleteMapping("/api/v1/auth/session")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@RequestHeader(value = "Authorization", required = false) String header) {
        access.revoke(header);
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "LOGIN_UNAVAILABLE", "로그인 서버 설정이 필요합니다.");
    }

    @PostMapping("/api/agent-internal/deny")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deny(@Valid @RequestBody Denial request) {
        if (!serverToken.enabled()) throw unavailable();
        access.deny(request.userCode());
    }

    public record Login(String deviceCode, String userCode, int expiresIn, String verificationUrl) {}
    public record Denial(@NotNull @Pattern(regexp = "[A-F0-9]{16}") String userCode) {}
    public record Exchange(@NotNull @Pattern(regexp = "[0-9a-f]{64}") String deviceCode) {}
    public record Approval(@NotNull @Pattern(regexp = "[A-F0-9]{16}") String userCode, @Positive long githubUserId) {}
}
