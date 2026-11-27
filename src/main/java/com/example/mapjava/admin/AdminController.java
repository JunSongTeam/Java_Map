package com.example.mapjava.admin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.UUID;

import com.example.mapjava.auth.UnauthorizedException;
import com.example.mapjava.membership.MembershipProductResponse;
import com.example.mapjava.membership.MembershipService;
import com.example.mapjava.membership.UpdateMembershipProductRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@Profile("db")
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private static final String SESSION_KEY = "mapManagerAdmin";
    private static final String CSRF_HEADER = "X-CSRF-Token";

    private final AdminMembershipService service;
    private final MembershipService membershipService;
    private final String username;
    private final String password;

    public AdminController(
            AdminMembershipService service,
            MembershipService membershipService,
            @Value("${MAP_ADMIN_USERNAME:}") String username,
            @Value("${MAP_ADMIN_PASSWORD:}") String password
    ) {
        this.service = service;
        this.membershipService = membershipService;
        this.username = username;
        this.password = password;
    }

    @ModelAttribute
    public void disableCache(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    @PostMapping(value = "/session", consumes = "application/json")
    public AdminSession login(@Valid @RequestBody Login credentials, HttpServletRequest request) {
        if (username.isBlank() || password.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "管理账号尚未配置");
        }

        boolean usernameMatches = matches(username, credentials.username());
        boolean passwordMatches = matches(password, credentials.password());
        if (!usernameMatches || !passwordMatches) {
            throw new UnauthorizedException("账号或密码错误");
        }

        HttpSession oldSession = request.getSession(false);
        if (oldSession != null) {
            oldSession.invalidate();
        }

        HttpSession session = request.getSession(true);
        session.setMaxInactiveInterval(30 * 60);
        AdminSession admin = new AdminSession(username, UUID.randomUUID().toString());
        session.setAttribute(SESSION_KEY, admin);
        return admin;
    }

    @GetMapping("/session")
    public AdminSession session(HttpServletRequest request) {
        return requireAdmin(request);
    }

    @DeleteMapping("/session")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(
            HttpServletRequest request,
            @RequestHeader(value = CSRF_HEADER, required = false) String csrfToken
    ) {
        requireCsrf(request, csrfToken);
        request.getSession(false).invalidate();
    }

    @GetMapping("/users")
    public AdminMembershipService.Page<AdminMembershipService.UserRow> users(
            HttpServletRequest request,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "all") String membership,
            @RequestParam(defaultValue = "1") int page
    ) {
        requireAdmin(request);
        return service.users(q, membership, page);
    }

    @GetMapping("/recharges")
    public AdminMembershipService.RechargePage recharges(
            HttpServletRequest request,
            @RequestParam(required = false) UUID userId,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "all") String type,
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            @RequestParam(required = false) LocalDate from,
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            @RequestParam(required = false) LocalDate to,
            @RequestParam(defaultValue = "1") int page
    ) {
        requireAdmin(request);
        return service.recharges(userId, q, type, from, to, page);
    }

    @PostMapping("/recharges")
    public AdminMembershipService.Recharge recharge(
            HttpServletRequest request,
            @RequestHeader(value = CSRF_HEADER, required = false) String csrfToken,
            @Valid @RequestBody RechargeRequest recharge
    ) {
        AdminSession admin = requireCsrf(request, csrfToken);
        return service.recharge(recharge, admin.username());
    }

    @PostMapping("/users/{userId}/membership/disable")
    public AdminMembershipService.MembershipAction disableMembership(
            HttpServletRequest request,
            @RequestHeader(value = CSRF_HEADER, required = false) String csrfToken,
            @PathVariable UUID userId,
            @Valid @RequestBody DisableMembershipRequest disable
    ) {
        AdminSession admin = requireCsrf(request, csrfToken);
        return service.disableMembership(userId, disable, admin.username());
    }

    @PutMapping("/products/{productId}")
    public MembershipProductResponse updateProduct(
            HttpServletRequest request,
            @RequestHeader(value = CSRF_HEADER, required = false) String csrfToken,
            @PathVariable String productId,
            @Valid @RequestBody UpdateMembershipProductRequest product
    ) {
        requireCsrf(request, csrfToken);
        return membershipService.updateProduct(productId, product);
    }

    private static AdminSession requireAdmin(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null || !(session.getAttribute(SESSION_KEY) instanceof AdminSession admin)) {
            throw new UnauthorizedException("请登录管理后台");
        }
        return admin;
    }

    private static AdminSession requireCsrf(HttpServletRequest request, String token) {
        AdminSession admin = requireAdmin(request);
        if (token == null || !matches(admin.csrfToken(), token)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "操作凭证无效");
        }
        return admin;
    }

    private static boolean matches(String expected, String value) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                value.getBytes(StandardCharsets.UTF_8)
        );
    }

    public record Login(
            @NotBlank @Size(max = 100) String username,
            @NotBlank @Size(max = 256) String password
    ) {}

    public record AdminSession(String username, String csrfToken) {}

    public record RechargeRequest(
            @NotNull UUID requestId,
            @NotNull UUID userId,
            @Min(1) @Max(365) int days,
            @NotBlank @Size(max = 200) String reason
    ) {}

    public record DisableMembershipRequest(
            @NotNull UUID requestId,
            @NotBlank @Size(max = 200) String reason
    ) {}
}
