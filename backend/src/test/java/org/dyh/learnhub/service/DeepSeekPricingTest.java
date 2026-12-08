package org.dyh.learnhub.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeepSeekPricingTest {
    private static final String FLASH = "deepseek-flash";
    private static final String PRO = "deepseek-v4-pro";
    private static final Instant WEEKDAY_LUNCH = beijing("2026-12-07T12:00:00");

    @Test void acceptsOnlyTheOfficialHttpsOrigin() {
        assertTrue(DeepSeekPricing.isOfficial(" https://api.deepseek.com "));
        assertTrue(DeepSeekPricing.isOfficial("HTTPS://API.DEEPSEEK.COM:443/v1/chat/completions"));
        assertFalse(DeepSeekPricing.isOfficial("https://api.deepseek.com.example.test/v1"));
        assertFalse(DeepSeekPricing.isOfficial("https://api.deepseek.com@example.test/v1"));
        assertFalse(DeepSeekPricing.isOfficial("https://example.test@api.deepseek.com/v1"));
        assertFalse(DeepSeekPricing.isOfficial("http://api.deepseek.com/v1"));
        assertFalse(DeepSeekPricing.isOfficial("https://api.deepseek.com:8443/v1"));
        assertFalse(DeepSeekPricing.isOfficial("https://api.deepseek.com?endpoint=custom"));
        assertFalse(DeepSeekPricing.isOfficial("api.deepseek.com"));
        assertFalse(DeepSeekPricing.isOfficial(null));
    }

    @Test void appliesPeakWindowsWithInclusiveStartsAndExclusiveEndsInBeijing() {
        for (String time : new String[]{"09:00:00", "11:59:59", "14:00:00", "17:59:59"}) {
            assertCost("10.04", chatCost(FLASH, beijing("2026-12-07T" + time)));
            assertCost("36.30", chatCost(PRO, beijing("2026-12-07T" + time)));
        }
        for (String time : new String[]{"08:59:59", "12:00:00", "13:59:59", "18:00:00"}) {
            assertCost("5.02", chatCost(FLASH, beijing("2026-12-07T" + time)));
            assertCost("18.15", chatCost(PRO, beijing("2026-12-07T" + time)));
        }
    }

    @Test void usesOffPeakOnHolidaysAndWeekendsIncludingMakeupWorkdays() {
        assertCost("5.02", chatCost(FLASH, beijing("2026-10-07T10:00:00")));
        assertCost("5.02", chatCost(FLASH, beijing("2026-10-10T10:00:00")));
        assertCost("5.02", chatCost(FLASH, beijing("2027-01-01T10:00:00")));
        assertCost("5.02", chatCost(FLASH, beijing("2027-06-09T10:00:00")));
        assertCost("10.04", chatCost(FLASH, beijing("2027-06-10T10:00:00")));
        assertNull(chatCost(FLASH, beijing("2028-01-03T10:00:00")));
    }

    @Test void pricesOnlyKnownTariffsAndKnownOrDerivableCacheSplits() {
        assertCost("5.02", chatCost("deepseek-v4-flash", WEEKDAY_LUNCH));
        assertCost("5.02", chatCost("deepseek-v4-flash-vision-exp", WEEKDAY_LUNCH));
        assertCost("18.15", chatCost("DeepSeek-V4-Pro-0813", WEEKDAY_LUNCH));
        assertNull(chatCost("deepseek-chat", WEEKDAY_LUNCH));
        assertNull(chatCost(FLASH, Instant.parse("2026-09-10T03:59:59Z")));
        assertCost("5.02", chatCost(FLASH, Instant.parse("2026-09-10T04:00:00Z")));
        assertNull(chatCost(FLASH, Instant.MAX));
        assertCost("0.00001096", DeepSeekPricing.chatCost(FLASH, WEEKDAY_LUNCH, 50L, 48L, null, 2L));
        assertCost("0.00001096", DeepSeekPricing.chatCost(FLASH, WEEKDAY_LUNCH, 50L, null, 2L, 2L));
        assertCost("0.00001096", DeepSeekPricing.chatCost(FLASH, WEEKDAY_LUNCH, null, 48L, 2L, 2L));
        assertCost("0.000008", DeepSeekPricing.chatCost(FLASH, WEEKDAY_LUNCH, 0L, null, null, 2L));
        assertNull(DeepSeekPricing.chatCost(FLASH, WEEKDAY_LUNCH, 50L, null, null, 2L));
        assertNull(DeepSeekPricing.chatCost(FLASH, WEEKDAY_LUNCH, 50L, 48L, 3L, 2L));
        assertNull(DeepSeekPricing.chatCost(FLASH, WEEKDAY_LUNCH, 50L, -1L, 51L, 2L));
        assertNull(DeepSeekPricing.chatCost(FLASH, WEEKDAY_LUNCH, 50L, 48L, 2L, null));
    }

    @Test void chargesOcrPerSuccessfulPage() {
        assertCost("0", DeepSeekPricing.ocrCost(0));
        assertCost("0.0015", DeepSeekPricing.ocrCost(1));
        assertCost("1.5", DeepSeekPricing.ocrCost(1_000));
        assertNull(DeepSeekPricing.ocrCost(-1));
    }

    private static Instant beijing(String time) {
        return LocalDateTime.parse(time).atZone(ZoneId.of("Asia/Shanghai")).toInstant();
    }

    private static BigDecimal chatCost(String model, Instant timestamp) {
        return DeepSeekPricing.chatCost(model, timestamp, 2_000_000L, 1_000_000L, 1_000_000L, 1_000_000L);
    }

    private static void assertCost(String expected, BigDecimal actual) {
        assertEquals(new BigDecimal(expected).stripTrailingZeros(), actual == null ? null : actual.stripTrailingZeros());
    }
}
