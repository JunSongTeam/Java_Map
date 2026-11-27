package com.example.mapjava.persistence;

import java.util.HashMap;
import java.util.Map;

import com.example.mapjava.membership.MembershipProductSettingsRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Profile("db")
@Repository
public class JdbcMembershipProductSettingsRepository implements MembershipProductSettingsRepository {

    private final JdbcTemplate jdbc;

    public JdbcMembershipProductSettingsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Map<String, Settings> findAll() {
        return jdbc.query("""
                SELECT product_id, title, description, duration_days, price_cents
                FROM membership_product_settings
                """, result -> {
            Map<String, Settings> settings = new HashMap<>();
            while (result.next()) {
                settings.put(result.getString("product_id"), new Settings(
                        result.getString("title"),
                        result.getString("description"),
                        result.getInt("duration_days"),
                        result.getLong("price_cents")
                ));
            }
            return settings;
        });
    }

    @Override
    public void save(String productId, Settings settings) {
        jdbc.update("""
                MERGE INTO membership_product_settings (product_id, title, description, duration_days, price_cents)
                KEY (product_id) VALUES (?, ?, ?, ?, ?)
                """, productId, settings.title(), settings.description(), settings.durationDays(), settings.priceCents());
    }
}
