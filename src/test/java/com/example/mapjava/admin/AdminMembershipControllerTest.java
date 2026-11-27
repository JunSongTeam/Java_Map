package com.example.mapjava.admin;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("db")
@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:admin-membership-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "MAP_ADMIN_USERNAME=test-admin",
        "MAP_ADMIN_PASSWORD=test-password"
})
class AdminMembershipControllerTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void manualRechargesExtendTheAppMembershipAndAreIdempotent() throws Exception {
        String authorization = loginApp("18500185000");
        mvc.perform(get("/api/admin/users").header("Authorization", authorization))
                .andExpect(status().isUnauthorized());

        var admin = loginAdmin();
        var session = (MockHttpSession) admin.getRequest().getSession(false);
        String csrf = mapper.readTree(admin.getResponse().getContentAsString()).get("csrfToken").asText();
        var users = mvc.perform(get("/api/admin/users").session(session).param("q", "18500185000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].avatarUrl").isNotEmpty())
                .andExpect(jsonPath("$.items[0].membership").value("none"))
                .andReturn();
        String userId = mapper.readTree(users.getResponse().getContentAsString()).get("items").get(0).get("id").asText();
        String firstRequest = rechargeRequest(userId, 7);
        mvc.perform(post("/api/admin/recharges").session(session).contentType("application/json").content(firstRequest))
                .andExpect(status().isForbidden());
        String firstExpiry = recharge(session, csrf, firstRequest);
        assertEquals(firstExpiry, recharge(session, csrf, firstRequest));

        String nextExpiry = recharge(session, csrf, rechargeRequest(userId, 31));
        assertEquals(Instant.parse(firstExpiry).plus(31, ChronoUnit.DAYS), Instant.parse(nextExpiry));

        mvc.perform(get("/api/membership/status").header("Authorization", authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.memberStatus").value("active"))
                .andExpect(jsonPath("$.memberExpiresAt").value(nextExpiry));
        mvc.perform(get("/api/admin/recharges").session(session).param("userId", userId).param("type", "manual"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.summary.totalAmountCents").value(0))
                .andExpect(jsonPath("$.summary.paidOrderCount").value(0))
                .andExpect(jsonPath("$.summary.manualGrantCount").value(2))
                .andExpect(jsonPath("$.items[0].type").value("manual"));
    }

    @Test
    void editsUpdateTheAppCatalogAndPreserveExistingOrderTerms() throws Exception {
        String authorization = loginApp("18600186000");
        String legacyAuth = loginApp("18700187000");
        String existingOrderId = createOrder(authorization, "周会员", 2800);
        String legacyOrderId = createOrder(legacyAuth, "周会员", 2800);
        jdbc.update("UPDATE membership_orders SET product_title = NULL, duration_days = NULL WHERE order_id = ?",
                legacyOrderId);

        String endpoint = "/api/admin/products/20231001";
        String update = """
                {"title":"双周会员","description":"可使用 14 天","durationDays":14,"priceCents":4250}
                """;
        mvc.perform(put(endpoint).contentType("application/json").content(update))
                .andExpect(status().isUnauthorized());
        var admin = loginAdmin();
        var session = (MockHttpSession) admin.getRequest().getSession(false);
        String csrf = mapper.readTree(admin.getResponse().getContentAsString()).get("csrfToken").asText();
        mvc.perform(put(endpoint).session(session).contentType("application/json").content(update))
                .andExpect(status().isForbidden());
        mvc.perform(put(endpoint).session(session).header("X-CSRF-Token", csrf)
                        .contentType("application/json").content(update.replace("4250", "-1")))
                .andExpect(status().isBadRequest());
        mvc.perform(put(endpoint).session(session).header("X-CSRF-Token", csrf)
                        .contentType("application/json").content(update))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("双周会员"))
                .andExpect(jsonPath("$.price").value("¥42.5"));

        mvc.perform(get("/api/membership/products"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[3].title").value("双周会员"))
                .andExpect(jsonPath("$[3].description").value("可使用 14 天"))
                .andExpect(jsonPath("$[3].durationDays").value(14))
                .andExpect(jsonPath("$[3].priceCents").value(4250))
                .andExpect(jsonPath("$[3].appleProductId").value("location.vip.weekly"));

        verifyOrder(authorization, existingOrderId, "周会员", 2800, 7);
        verifyOrder(legacyAuth, legacyOrderId, "周会员", 2800, 7);
        String newUser = loginApp("18800188000");
        verifyOrder(newUser, createOrder(newUser, "双周会员", 4250), "双周会员", 4250, 14);
    }

    @Test
    void disablingMembershipEndsAccessAndKeepsAnAuditRecord() throws Exception {
        String authorization = loginApp("18900189000");
        var admin = loginAdmin();
        var session = (MockHttpSession) admin.getRequest().getSession(false);
        String csrf = mapper.readTree(admin.getResponse().getContentAsString()).get("csrfToken").asText();
        var users = mvc.perform(get("/api/admin/users").session(session).param("q", "18900189000"))
                .andExpect(status().isOk())
                .andReturn();
        String userId = mapper.readTree(users.getResponse().getContentAsString())
                .get("items").get(0).get("id").asText();

        String recharge = rechargeRequest(userId, 7);
        recharge(session, csrf, recharge);
        String disableRequest = """
                {"requestId":"%s","reason":"客服关闭会员"}
                """.formatted(UUID.randomUUID());

        mvc.perform(post("/api/admin/users/%s/membership/disable".formatted(userId))
                        .session(session).header("X-CSRF-Token", csrf)
                        .contentType("application/json").content(disableRequest))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.action").value("DISABLE"))
                .andExpect(jsonPath("$.reason").value("客服关闭会员"));

        mvc.perform(get("/api/membership/status").header("Authorization", authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.memberStatus").value("inactive"))
                .andExpect(jsonPath("$.active").value(false));
        mvc.perform(get("/api/admin/users").session(session).param("q", "18900189000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].membership").value("expired"));
    }

    private String createOrder(String authorization, String title, int priceCents) throws Exception {
        var result = mvc.perform(post("/api/membership/orders").header("Authorization", authorization)
                        .contentType("application/json").content("""
                                {"productId":"20231001"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.productTitle").value(title))
                .andExpect(jsonPath("$.priceCents").value(priceCents))
                .andReturn();
        return mapper.readTree(result.getResponse().getContentAsString()).get("orderId").asText();
    }

    private void verifyOrder(String authorization, String orderId, String title, int priceCents, int durationDays)
            throws Exception {
        var result = mvc.perform(post("/api/membership/orders/verify").header("Authorization", authorization)
                        .contentType("application/json").content("""
                                {"orderId":"%s","transactionId":"%s"}
                                """.formatted(orderId, UUID.randomUUID())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.productTitle").value(title))
                .andExpect(jsonPath("$.priceCents").value(priceCents))
                .andReturn();
        var order = mapper.readTree(result.getResponse().getContentAsString());
        Duration actual = Duration.between(
                Instant.parse(order.get("paidAt").asText()), Instant.parse(order.get("memberExpiresAt").asText())
        );
        assertTrue(actual.minusDays(durationDays).abs().compareTo(Duration.ofMillis(1)) < 0);
    }

    private String loginApp(String phone) throws Exception {
        var user = mvc.perform(post("/api/send/code").contentType("application/json")
                        .content("""
                                {"phone":"%s"}
                                """.formatted(phone)))
                .andExpect(status().isOk())
                .andReturn();
        String code = mapper.readTree(user.getResponse().getContentAsString()).get("devCode").asText();
        var appLogin = mvc.perform(post("/api/login").contentType("application/json")
                        .content("""
                                {"phone":"%s","code":"%s"}
                                """.formatted(phone, code)))
                .andExpect(status().isOk()).andReturn();
        return "Bearer " + mapper.readTree(appLogin.getResponse().getContentAsString()).get("token").asText();
    }

    private MvcResult loginAdmin() throws Exception {
        return mvc.perform(post("/api/admin/session").contentType("application/json")
                        .content("""
                                {"username":"test-admin","password":"test-password"}
                                """))
                .andExpect(status().isOk()).andReturn();
    }

    private String recharge(MockHttpSession session, String csrf, String request) throws Exception {
        var result = mvc.perform(post("/api/admin/recharges").session(session)
                        .header("X-CSRF-Token", csrf).contentType("application/json").content(request))
                .andExpect(status().isOk()).andReturn();
        return mapper.readTree(result.getResponse().getContentAsString()).get("expiresAt").asText();
    }

    private static String rechargeRequest(String userId, int days) {
        return """
                {"requestId":"%s","userId":"%s","days":%d,"reason":"manual credit"}
                """.formatted(UUID.randomUUID(), userId, days);
    }
}
