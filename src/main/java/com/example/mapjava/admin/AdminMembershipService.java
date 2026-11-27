package com.example.mapjava.admin;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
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
    private static final String USER_TABLES =
            " FROM app_users u LEFT JOIN membership_status m ON m.user_id = u.id";
    private static final String RECHARGE_ROWS = """
            SELECT r.request_id, r.user_id, u.display_name, u.phone, r.days, r.reason,
                   r.operator_name, r.previous_expires_at, r.expires_at, r.created_at
            FROM admin_membership_recharges r
            JOIN app_users u ON r.user_id = u.id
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
                "SELECT u.id, u.display_name, u.phone, u.created_at, m.expires_at"
                        + USER_TABLES + where
                        + " ORDER BY u.created_at DESC, u.id LIMIT :limit OFFSET :offset",
                parameters,
                (result, row) -> {
                    Instant expiresAt = instant(result, "expires_at");
                    return new UserRow(
                            UUID.fromString(result.getString("id")),
                            result.getString("display_name"),
                            result.getString("phone"),
                            instant(result, "created_at"),
                            expiresAt,
                            membershipState(expiresAt, now)
                    );
                }
        );
        long total = jdbc.queryForObject("SELECT COUNT(*)" + USER_TABLES + where, parameters, Long.class);
        return new Page<>(rows, total, page, PAGE_SIZE);
    }

    public Page<Recharge> recharges(UUID userId, int page) {
        MapSqlParameterSource parameters = pageParameters(page);
        String where = "";
        if (userId != null) {
            parameters.addValue("userId", userId.toString());
            where = " WHERE r.user_id = :userId";
        }
        List<Recharge> rows = jdbc.query(
                RECHARGE_ROWS + where + " ORDER BY r.created_at DESC, r.request_id LIMIT :limit OFFSET :offset",
                parameters,
                this::rechargeRow
        );
        long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM admin_membership_recharges r" + where, parameters, Long.class
        );
        return new Page<>(rows, total, page, PAGE_SIZE);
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

    private Recharge findRecharge(UUID id) {
        return jdbc.query(
                RECHARGE_ROWS + " WHERE r.request_id = :id",
                new MapSqlParameterSource("id", id.toString()),
                this::rechargeRow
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

    public record Page<T>(List<T> items, long total, int page, int pageSize) {}

    public record UserRow(
            UUID id, String displayName, String phone, Instant createdAt, Instant expiresAt, String membership
    ) {}

    public record Recharge(
            UUID id, UUID userId, String displayName, String phone, int days, String reason, String operator,
            Instant previousExpiresAt, Instant expiresAt, Instant createdAt
    ) {}
}
