package com.example.mapjava.admin;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.example.mapjava.common.BadRequestException;
import com.example.mapjava.membership.MembershipStatus;
import com.example.mapjava.membership.MembershipStatusRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("db")
@Service
public class AdminMembershipService {

    private static final int PAGE_SIZE = 15;
    private static final ZoneId ADMIN_ZONE = ZoneId.of("Asia/Shanghai");
    private static final String USER_TABLES =
            " FROM app_users u LEFT JOIN membership_status m ON m.user_id = u.id";
    private static final String RECHARGE_ROWS = """
            SELECT r.request_id, r.user_id, u.display_name, u.phone, r.days, r.reason,
                   r.operator_name, r.previous_expires_at, r.expires_at, r.created_at
            FROM admin_membership_recharges r
            JOIN app_users u ON r.user_id = u.id
            """;
    private static final String ACTION_ROWS = """
            SELECT a.request_id, a.user_id, u.display_name, u.phone, a.action, a.reason,
                   a.operator_name, a.previous_expires_at, a.expires_at, a.created_at
            FROM admin_membership_actions a
            JOIN app_users u ON a.user_id = u.id
            """;
    private static final String EVENT_ROWS = """
            SELECT id, user_id, display_name, phone, type, product_title, amount_cents, currency,
                   days, status, transaction_id, reason, operator_name, previous_expires_at,
                   expires_at, event_at
            FROM (
                SELECT o.order_id AS id, o.user_id, u.display_name, u.phone,
                       'apple_iap' AS type,
                       COALESCE(o.product_title, o.product_id) AS product_title,
                       o.price_cents AS amount_cents, o.currency,
                       o.duration_days AS days, LOWER(o.status) AS status,
                       o.transaction_id, CAST(NULL AS VARCHAR(200)) AS reason,
                       'Apple 内购' AS operator_name,
                       CAST(NULL AS TIMESTAMP) AS previous_expires_at,
                       CAST(NULL AS TIMESTAMP) AS expires_at,
                       COALESCE(o.paid_at, o.created_at) AS event_at
                FROM membership_orders o
                JOIN app_users u ON o.user_id = u.id
                WHERE o.status = 'PAID'
                UNION ALL
                SELECT r.request_id AS id, r.user_id, u.display_name, u.phone,
                       'manual' AS type,
                       '后台手动开通' AS product_title,
                       CAST(0 AS BIGINT) AS amount_cents, 'CNY' AS currency,
                       r.days, 'completed' AS status,
                       CAST(NULL AS VARCHAR(256)) AS transaction_id, r.reason,
                       r.operator_name,
                       r.previous_expires_at, r.expires_at, r.created_at AS event_at
                FROM admin_membership_recharges r
                JOIN app_users u ON r.user_id = u.id
            ) events
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final MembershipStatusRepository statusRepository;
    private final Clock clock;

    public AdminMembershipService(
            NamedParameterJdbcTemplate jdbc,
            MembershipStatusRepository statusRepository,
            Clock clock
    ) {
        this.jdbc = jdbc;
        this.statusRepository = statusRepository;
        this.clock = clock;
    }

    public Page<UserRow> users(String query, String membership, int page) {
        String search = query.strip();
        if (search.length() > 128) {
            throw new BadRequestException("搜索内容过长");
        }

        Instant now = clock.instant();
        MapSqlParameterSource parameters = pageParameters(page).addValue("now", Timestamp.from(now));
        List<String> filters = new ArrayList<>();
        if (!search.isEmpty()) {
            filters.add("""
                    (LOWER(u.display_name) LIKE :query ESCAPE '!'
                    OR u.phone LIKE :query ESCAPE '!' OR LOWER(u.id) LIKE :query ESCAPE '!')
                    """);
            parameters.addValue("query", "%" + escapeLike(search.toLowerCase(java.util.Locale.ROOT)) + "%");
        }

        switch (membership) {
            case "all" -> {}
            case "registered" -> filters.add("m.expires_at IS NOT NULL");
            case "active" -> filters.add("m.expires_at > :now");
            case "expired" -> filters.add("m.expires_at <= :now");
            case "none" -> filters.add("m.expires_at IS NULL");
            default -> throw new BadRequestException("未知会员状态");
        }

        String where = filters.isEmpty() ? "" : " WHERE " + String.join(" AND ", filters);
        List<UserRow> rows = jdbc.query(
                "SELECT u.id, u.display_name, u.phone, u.avatar_url, u.created_at, m.expires_at"
                        + USER_TABLES + where
                        + " ORDER BY u.created_at DESC, u.id LIMIT :limit OFFSET :offset",
                parameters,
                (result, row) -> {
                    Instant expiresAt = instant(result, "expires_at");
                    return new UserRow(
                            UUID.fromString(result.getString("id")),
                            result.getString("display_name"),
                            result.getString("phone"),
                            result.getString("avatar_url"),
                            instant(result, "created_at"),
                            expiresAt,
                            membershipState(expiresAt, now)
                    );
                }
        );
        long total = jdbc.queryForObject("SELECT COUNT(*)" + USER_TABLES + where, parameters, Long.class);
        return new Page<>(rows, total, page, PAGE_SIZE);
    }

    public RechargePage recharges(
            UUID userId,
            String query,
            String type,
            LocalDate from,
            LocalDate to,
            int page
    ) {
        String search = query == null ? "" : query.strip();
        if (search.length() > 128) {
            throw new BadRequestException("搜索内容过长");
        }
        if (!List.of("all", "apple_iap", "manual").contains(type)) {
            throw new BadRequestException("未知充值类型");
        }
        if (from != null && to != null && from.isAfter(to)) {
            throw new BadRequestException("开始日期不能晚于结束日期");
        }

        MapSqlParameterSource parameters = pageParameters(page);
        List<String> filters = new ArrayList<>();
        if (userId != null) {
            parameters.addValue("userId", userId.toString());
            filters.add("user_id = :userId");
        }
        if (!search.isEmpty()) {
            parameters.addValue("query", "%" + escapeLike(search.toLowerCase(java.util.Locale.ROOT)) + "%");
            filters.add("(LOWER(display_name) LIKE :query ESCAPE '!'"
                    + " OR phone LIKE :query ESCAPE '!' OR LOWER(user_id) LIKE :query ESCAPE '!')");
        }
        if (!"all".equals(type)) {
            parameters.addValue("type", type);
            filters.add("type = :type");
        }
        if (from != null) {
            parameters.addValue("from", Timestamp.from(from.atStartOfDay(ADMIN_ZONE).toInstant()));
            filters.add("event_at >= :from");
        }
        if (to != null) {
            parameters.addValue("to", Timestamp.from(to.plusDays(1).atStartOfDay(ADMIN_ZONE).toInstant()));
            filters.add("event_at < :to");
        }
        String where = filters.isEmpty() ? "" : " WHERE " + String.join(" AND ", filters);
        List<RechargeEvent> rows = jdbc.query(
                EVENT_ROWS + where + " ORDER BY event_at DESC, id LIMIT :limit OFFSET :offset",
                parameters,
                this::eventRow
        );
        String eventTable = "(" + EVENT_ROWS + where + ") counted";
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM " + eventTable, parameters, Long.class);
        long totalAmountCents = jdbc.queryForObject(
                "SELECT COALESCE(SUM(amount_cents), 0) FROM " + eventTable, parameters, Long.class
        );
        long paidOrderCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + eventTable + " WHERE type = 'apple_iap'", parameters, Long.class
        );
        long manualGrantCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + eventTable + " WHERE type = 'manual'", parameters, Long.class
        );
        return new RechargePage(
                rows,
                total,
                page,
                PAGE_SIZE,
                new RechargeSummary(totalAmountCents, paidOrderCount, manualGrantCount)
        );
    }

    @Transactional
    public Recharge recharge(AdminController.RechargeRequest request, String operator) {
        UUID userId = request.userId();
        if (!statusRepository.lockUser(userId)) {
            throw new BadRequestException("用户不存在");
        }

        String reason = request.reason().strip();
        Recharge existing = findRecharge(request.requestId());
        if (existing != null) {
            if (!existing.userId().equals(userId) || existing.days() != request.days()
                    || !Objects.equals(existing.reason(), reason)) {
                throw new BadRequestException("该充值请求已用于其他操作，请刷新后重试");
            }
            return existing;
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant previous = statusRepository.findByUserId(userId).map(MembershipStatus::expiresAt).orElse(null);
        Instant base = previous != null && previous.isAfter(now) ? previous : now;
        Instant next = base.plus(request.days(), ChronoUnit.DAYS);

        statusRepository.save(new MembershipStatus(userId, next, now));
        jdbc.update("""
                INSERT INTO admin_membership_recharges
                    (request_id, user_id, days, reason, operator_name, previous_expires_at, expires_at, created_at)
                VALUES (:id, :userId, :days, :reason, :operator, :previous, :next, :now)
                """,
                new MapSqlParameterSource("id", request.requestId().toString())
                        .addValue("userId", userId.toString())
                        .addValue("days", request.days())
                        .addValue("reason", reason)
                        .addValue("operator", operator)
                        .addValue("previous", previous == null ? null : Timestamp.from(previous))
                        .addValue("next", Timestamp.from(next))
                        .addValue("now", Timestamp.from(now))
        );
        return findRecharge(request.requestId());
    }

    @Transactional
    public MembershipAction disableMembership(
            UUID userId,
            AdminController.DisableMembershipRequest request,
            String operator
    ) {
        if (!statusRepository.lockUser(userId)) {
            throw new BadRequestException("用户不存在");
        }

        String reason = request.reason().strip();
        MembershipAction existing = findAction(request.requestId());
        if (existing != null) {
            if (!existing.userId().equals(userId) || !"DISABLE".equals(existing.action())
                    || !Objects.equals(existing.reason(), reason)) {
                throw new BadRequestException("该操作请求已用于其他操作，请刷新后重试");
            }
            return existing;
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant previous = statusRepository.findByUserId(userId)
                .map(MembershipStatus::expiresAt)
                .orElse(null);
        if (previous != null) {
            statusRepository.save(new MembershipStatus(userId, now, now));
        }

        jdbc.update("""
                INSERT INTO admin_membership_actions
                    (request_id, user_id, action, reason, operator_name,
                     previous_expires_at, expires_at, created_at)
                VALUES (:id, :userId, :action, :reason, :operator, :previous, :next, :now)
                """,
                new MapSqlParameterSource("id", request.requestId().toString())
                        .addValue("userId", userId.toString())
                        .addValue("action", "DISABLE")
                        .addValue("reason", reason)
                        .addValue("operator", operator)
                        .addValue("previous", previous == null ? null : Timestamp.from(previous))
                        .addValue("next", Timestamp.from(now))
                        .addValue("now", Timestamp.from(now))
        );
        return findAction(request.requestId());
    }

    private Recharge findRecharge(UUID id) {
        return jdbc.query(
                RECHARGE_ROWS + " WHERE r.request_id = :id",
                new MapSqlParameterSource("id", id.toString()),
                this::rechargeRow
        ).stream().findFirst().orElse(null);
    }

    private MembershipAction findAction(UUID id) {
        return jdbc.query(
                ACTION_ROWS + " WHERE a.request_id = :id",
                new MapSqlParameterSource("id", id.toString()),
                this::actionRow
        ).stream().findFirst().orElse(null);
    }

    private Recharge rechargeRow(ResultSet result, int row) throws SQLException {
        return new Recharge(
                UUID.fromString(result.getString("request_id")),
                UUID.fromString(result.getString("user_id")),
                result.getString("display_name"),
                result.getString("phone"),
                result.getInt("days"),
                result.getString("reason"),
                result.getString("operator_name"),
                instant(result, "previous_expires_at"),
                instant(result, "expires_at"),
                instant(result, "created_at")
        );
    }

    private RechargeEvent eventRow(ResultSet result, int row) throws SQLException {
        return new RechargeEvent(
                UUID.fromString(result.getString("id")),
                UUID.fromString(result.getString("user_id")),
                result.getString("display_name"),
                result.getString("phone"),
                result.getString("type"),
                result.getString("product_title"),
                result.getLong("amount_cents"),
                result.getString("currency"),
                nullableInt(result, "days"),
                result.getString("status"),
                result.getString("transaction_id"),
                result.getString("reason"),
                result.getString("operator_name"),
                instant(result, "previous_expires_at"),
                instant(result, "expires_at"),
                instant(result, "event_at")
        );
    }

    private MembershipAction actionRow(ResultSet result, int row) throws SQLException {
        return new MembershipAction(
                UUID.fromString(result.getString("request_id")),
                UUID.fromString(result.getString("user_id")),
                result.getString("display_name"),
                result.getString("phone"),
                result.getString("action"),
                result.getString("reason"),
                result.getString("operator_name"),
                instant(result, "previous_expires_at"),
                instant(result, "expires_at"),
                instant(result, "created_at")
        );
    }

    private static MapSqlParameterSource pageParameters(int page) {
        if (page < 1) {
            throw new BadRequestException("页码必须大于零");
        }
        return new MapSqlParameterSource("limit", PAGE_SIZE).addValue("offset", (page - 1L) * PAGE_SIZE);
    }

    private static String escapeLike(String text) {
        return text.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    private static String membershipState(Instant expiresAt, Instant now) {
        if (expiresAt == null) {
            return "none";
        }
        return expiresAt.isAfter(now) ? "active" : "expired";
    }

    private static Instant instant(ResultSet result, String field) throws SQLException {
        Timestamp timestamp = result.getTimestamp(field);
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static Integer nullableInt(ResultSet result, String field) throws SQLException {
        int value = result.getInt(field);
        return result.wasNull() ? null : value;
    }

    public record Page<T>(List<T> items, long total, int page, int pageSize) {}

    public record RechargePage(
            List<RechargeEvent> items, long total, int page, int pageSize, RechargeSummary summary
    ) {}

    public record RechargeSummary(long totalAmountCents, long paidOrderCount, long manualGrantCount) {}

    public record UserRow(
            UUID id, String displayName, String phone, String avatarUrl,
            Instant createdAt, Instant expiresAt, String membership
    ) {}

    public record Recharge(
            UUID id, UUID userId, String displayName, String phone, int days, String reason, String operator,
            Instant previousExpiresAt, Instant expiresAt, Instant createdAt
    ) {}

    public record RechargeEvent(
            UUID id, UUID userId, String displayName, String phone, String type, String productTitle,
            long amountCents, String currency, Integer days, String status, String transactionId,
            String reason, String operator, Instant previousExpiresAt, Instant expiresAt, Instant createdAt
    ) {}

    public record MembershipAction(
            UUID id, UUID userId, String displayName, String phone, String action, String reason, String operator,
            Instant previousExpiresAt, Instant expiresAt, Instant createdAt
    ) {}
}
