package com.example.mapjava.membership;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.example.mapjava.common.BadRequestException;
import com.example.mapjava.membership.MembershipProductSettingsRepository.Settings;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MembershipService {

    private static final String ACTIVE = "active";
    private static final String INACTIVE = "inactive";
    private static final String DEFAULT_PAYMENT_PROVIDER = "apple_iap";
    private static final Duration ORDER_TTL = Duration.ofMinutes(30);
    private static final int REVIEW_MEMBER_DURATION_DAYS = 36500;
    private static final List<MembershipProduct> PRODUCTS = List.of(
            new MembershipProduct(
                    "20231004",
                    "永久会员",
                    "开通后可永久使用会员功能",
                    36500,
                    16800,
                    "CNY",
                    "location.vip.permanent",
                    "永久会员",
                    "¥168",
                    "¥688",
                    "¥0.01/天",
                    "20231004",
                    "1"
            ),
            new MembershipProduct(
                    "20231003",
                    "季度会员",
                    "开通后可使用会员功能 90 天",
                    90,
                    5800,
                    "CNY",
                    "location.vip.quarterly",
                    "季度会员",
                    "¥58",
                    "¥88",
                    "¥0.7/天",
                    "20231003",
                    "0"
            ),
            new MembershipProduct(
                    "20231002",
                    "月会员",
                    "开通后可使用会员功能 31 天",
                    31,
                    3800,
                    "CNY",
                    "location.vip.monthly",
                    "月会员",
                    "¥38",
                    "¥68",
                    "¥1.2/天",
                    "20231002",
                    "0"
            ),
            new MembershipProduct(
                    "20231001",
                    "周会员",
                    "开通后可使用会员功能 7 天",
                    7,
                    2800,
                    "CNY",
                    "location.vip.weekly",
                    "周会员",
                    "¥28",
                    "¥38",
                    "¥4/天",
                    "20231001",
                    "0"
            )
    );

    private final MembershipOrderRepository orderRepository;
    private final MembershipStatusRepository statusRepository;
    private final Optional<MembershipProductSettingsRepository> productSettingsRepository;
    private final Clock clock;

    public MembershipService(
            MembershipOrderRepository orderRepository,
            MembershipStatusRepository statusRepository,
            Optional<MembershipProductSettingsRepository> productSettingsRepository,
            Clock clock
    ) {
        this.orderRepository = orderRepository;
        this.statusRepository = statusRepository;
        this.productSettingsRepository = productSettingsRepository;
        this.clock = clock;
    }

    public List<MembershipProductResponse> products() {
        Map<String, Settings> settings = productSettings();
        return PRODUCTS.stream()
                .map(product -> applySettings(product, settings.get(product.productId())))
                .map(this::toProductResponse)
                .toList();
    }

    public MembershipProductResponse updateProduct(String productId, UpdateMembershipProductRequest request) {
        MembershipProduct product = findDefaultProduct(productId);
        String title = request.title().strip();
        if (title.isEmpty()) {
            throw new BadRequestException("请填写商品名称");
        }
        Settings settings = new Settings(title, request.description().strip(), request.durationDays(), request.priceCents());
        productSettingsRepository.orElseThrow().save(product.productId(), settings);
        return toProductResponse(applySettings(product, settings));
    }

    public MembershipStatusResponse status(UUID userId) {
        return statusRepository.findByUserId(userId)
                .map(this::toStatusResponse)
                .orElseGet(() -> new MembershipStatusResponse(INACTIVE, null, false));
    }

    @Transactional
    public void ensureReviewMembership(UUID userId) {
        statusRepository.lockUser(userId);
        Instant now = Instant.now(clock);
        boolean active = statusRepository.findByUserId(userId)
                .map(MembershipStatus::expiresAt)
                .map(expiresAt -> expiresAt.isAfter(now))
                .orElse(false);
        if (!active) {
            statusRepository.save(new MembershipStatus(
                    userId,
                    now.plus(REVIEW_MEMBER_DURATION_DAYS, ChronoUnit.DAYS),
                    now
            ));
        }
    }

    public MembershipOrderResponse createOrder(UUID userId, CreateMembershipOrderRequest request) {
        MembershipProduct product = findProduct(request.productId());
        Instant now = Instant.now(clock);
        MembershipOrder order = new MembershipOrder(
                UUID.randomUUID(),
                userId,
                product.productId(),
                normalizePaymentProvider(request.paymentProvider()),
                MembershipOrderStatus.PENDING,
                product.priceCents(),
                product.currency(),
                now,
                now.plus(ORDER_TTL),
                null,
                null,
                product.title(),
                product.durationDays()
        );

        return toOrderResponse(orderRepository.save(order));
    }

    @Transactional
    public MembershipOrderResponse verifyOrder(UUID userId, VerifyMembershipOrderRequest request) {
        statusRepository.lockUser(userId);
        MembershipOrder order = orderRepository.findById(request.orderId())
                .filter(found -> found.userId().equals(userId))
                .orElseThrow(() -> new BadRequestException("订单不存在"));

        if (order.status() == MembershipOrderStatus.PAID) {
            return toOrderResponse(order);
        }

        Instant now = Instant.now(clock);
        if (order.expiresAt().isBefore(now)) {
            throw new BadRequestException("订单已过期，请重新创建订单");
        }

        String transactionId = normalizePaymentCredential(request.transactionId(), request.receiptData());
        orderRepository.findByTransactionId(transactionId)
                .filter(existing -> !existing.orderId().equals(order.orderId()))
                .ifPresent(existing -> {
                    throw new BadRequestException("该支付凭证已被使用");
                });

        int durationDays = order.durationDays() == null
                ? findDefaultProduct(order.productId()).durationDays()
                : order.durationDays();
        Instant memberExpiresAt = extendMembership(userId, durationDays, now);
        MembershipOrder paidOrder = new MembershipOrder(
                order.orderId(),
                order.userId(),
                order.productId(),
                order.paymentProvider(),
                MembershipOrderStatus.PAID,
                order.priceCents(),
                order.currency(),
                order.createdAt(),
                order.expiresAt(),
                transactionId,
                now,
                order.productTitle(),
                durationDays
        );

        orderRepository.save(paidOrder);
        return toOrderResponse(paidOrder, new MembershipStatusResponse(ACTIVE, memberExpiresAt, true));
    }

    private Instant extendMembership(UUID userId, int durationDays, Instant now) {
        Instant currentExpiresAt = statusRepository.findByUserId(userId)
                .map(MembershipStatus::expiresAt)
                .filter(expiresAt -> expiresAt.isAfter(now))
                .orElse(now);
        Instant nextExpiresAt = currentExpiresAt.plus(durationDays, ChronoUnit.DAYS);
        statusRepository.save(new MembershipStatus(userId, nextExpiresAt, now));
        return nextExpiresAt;
    }

    private MembershipOrderResponse toOrderResponse(MembershipOrder order) {
        return toOrderResponse(order, status(order.userId()));
    }

    private MembershipOrderResponse toOrderResponse(MembershipOrder order, MembershipStatusResponse status) {
        String title = order.productTitle() == null
                ? findDefaultProduct(order.productId()).title()
                : order.productTitle();
        return new MembershipOrderResponse(
                order.orderId(),
                order.productId(),
                title,
                order.paymentProvider(),
                order.status().name().toLowerCase(),
                order.priceCents(),
                order.currency(),
                order.createdAt(),
                order.expiresAt(),
                order.transactionId(),
                order.paidAt(),
                status.memberStatus(),
                status.memberExpiresAt()
        );
    }

    private MembershipStatusResponse toStatusResponse(MembershipStatus status) {
        boolean active = status.expiresAt().isAfter(Instant.now(clock));
        return new MembershipStatusResponse(
                active ? ACTIVE : INACTIVE,
                active ? status.expiresAt() : null,
                active
        );
    }

    private MembershipProductResponse toProductResponse(MembershipProduct product) {
        return new MembershipProductResponse(
                product.productId(),
                product.title(),
                product.description(),
                product.durationDays(),
                product.priceCents(),
                product.currency(),
                product.appleProductId(),
                product.time(),
                product.price(),
                product.originalPrice(),
                product.unitPrice(),
                product.orderID(),
                product.status()
        );
    }

    private Map<String, Settings> productSettings() {
        return productSettingsRepository.map(MembershipProductSettingsRepository::findAll).orElseGet(Map::of);
    }

    private MembershipProduct findProduct(String productId) {
        MembershipProduct product = findDefaultProduct(productId);
        return applySettings(product, productSettings().get(product.productId()));
    }

    private static MembershipProduct applySettings(MembershipProduct product, Settings settings) {
        if (settings == null) {
            return product;
        }

        boolean priceChanged = settings.priceCents() != product.priceCents();
        boolean durationChanged = settings.durationDays() != product.durationDays();
        String price = priceChanged ? money(settings.priceCents()) : product.price();
        String unitPrice = product.unitPrice();
        if (priceChanged || durationChanged) {
            long centsPerDay = BigDecimal.valueOf(settings.priceCents())
                    .divide(BigDecimal.valueOf(settings.durationDays()), 0, RoundingMode.CEILING)
                    .longValueExact();
            unitPrice = money(centsPerDay) + "/天";
        }

        return new MembershipProduct(
                product.productId(),
                settings.title(),
                settings.description(),
                settings.durationDays(),
                settings.priceCents(),
                product.currency(),
                product.appleProductId(),
                settings.title(),
                price,
                priceChanged ? "" : product.originalPrice(),
                unitPrice,
                product.orderID(),
                product.status()
        );
    }

    private static String money(long cents) {
        return "¥" + BigDecimal.valueOf(cents, 2).stripTrailingZeros().toPlainString();
    }

    private static MembershipProduct findDefaultProduct(String productId) {
        if (productId == null || productId.isBlank()) {
            throw new BadRequestException("会员商品不存在");
        }

        return PRODUCTS.stream()
                .filter(product -> product.productId().equals(productId.trim()))
                .findFirst()
                .orElseThrow(() -> new BadRequestException("会员商品不存在"));
    }

    private static String normalizePaymentProvider(String paymentProvider) {
        if (paymentProvider == null || paymentProvider.isBlank()) {
            return DEFAULT_PAYMENT_PROVIDER;
        }
        return paymentProvider.trim();
    }

    private static String normalizePaymentCredential(String transactionId, String receiptData) {
        if (transactionId != null && !transactionId.isBlank()) {
            return transactionId.trim();
        }

        if (receiptData != null && !receiptData.isBlank()) {
            return receiptData.trim();
        }

        throw new BadRequestException("支付凭证不能为空");
    }
}
