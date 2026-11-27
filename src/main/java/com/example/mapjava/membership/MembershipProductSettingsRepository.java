package com.example.mapjava.membership;

import java.util.Map;

public interface MembershipProductSettingsRepository {

    Map<String, Settings> findAll();

    void save(String productId, Settings settings);

    record Settings(String title, String description, int durationDays, long priceCents) {}
}
