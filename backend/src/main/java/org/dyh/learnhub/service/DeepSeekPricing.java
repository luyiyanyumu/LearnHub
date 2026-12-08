package org.dyh.learnhub.service;

import java.math.BigDecimal;
import java.net.URI;
import java.time.DayOfWeek;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Estimates published DeepSeek API charges in CNY at the time of a call. */
public final class DeepSeekPricing {
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final LocalTime MORNING_START = LocalTime.of(9, 0);
    private static final LocalTime MORNING_END = LocalTime.of(12, 0);
    private static final LocalTime AFTERNOON_START = LocalTime.of(14, 0);
    private static final LocalTime AFTERNOON_END = LocalTime.of(18, 0);

    // Off-peak rates, in CNY per million tokens. Peak costs are twice these rates.
    // https://api-docs.deepseek.com/zh-cn/quick_start/pricing/
    private static final Rate FLASH = new Rate(new BigDecimal("0.02"), BigDecimal.ONE, new BigDecimal("4"));
    private static final Rate PRO = new Rate(new BigDecimal("0.15"), new BigDecimal("4.5"), new BigDecimal("13.5"));
    private static final BigDecimal OCR_PAGE = new BigDecimal("0.0015");

    // Current table uses the Flash price revision effective 2026-09-10 12:00 in Beijing.
    // https://api-docs.deepseek.com/zh-cn/news/news260910/
    private static final Instant RATES_SINCE = Instant.parse("2026-09-10T04:00:00Z");

    // State Council holiday notices. The DeepSeek peak window applies only Monday to Friday,
    // so scheduled weekend makeup workdays still use off-peak rates.
    // https://www.beijing.gov.cn/zhengce/zhengcefagui/202511/t20251104_4258873.html
    // https://chinajob.mohrss.gov.cn/h5/c/2026-11-09/635850.shtml
    private static final Map<Integer, List<Holiday>> HOLIDAYS = Map.of(
            2026, List.of(new Holiday(1, 1, 3), new Holiday(2, 15, 23), new Holiday(4, 4, 6),
                    new Holiday(5, 1, 5), new Holiday(6, 19, 21), new Holiday(9, 25, 27), new Holiday(10, 1, 7)),
            2027, List.of(new Holiday(1, 1, 3), new Holiday(2, 5, 13), new Holiday(4, 3, 5),
                    new Holiday(5, 1, 5), new Holiday(6, 9, 9), new Holiday(9, 15, 15), new Holiday(10, 1, 7)));

    private DeepSeekPricing() { }

    public static boolean isOfficial(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) return false;
        try {
            URI address = URI.create(baseUrl.strip());
            return "https".equalsIgnoreCase(address.getScheme())
                    && "api.deepseek.com".equalsIgnoreCase(address.getHost())
                    && (address.getPort() == -1 || address.getPort() == 443)
                    && address.getRawUserInfo() == null
                    && address.getRawQuery() == null
                    && address.getRawFragment() == null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    /** Returns null when the published tariff or the billed token split cannot be established. */
    public static BigDecimal chatCost(String model, Instant timestamp, Long prompt, Long hit, Long miss, Long completion) {
        if (model == null || timestamp == null || timestamp.isBefore(RATES_SINCE) || completion == null
                || negative(prompt) || negative(hit) || negative(miss) || negative(completion)) return null;
        Rate rate = switch (model.strip().toLowerCase(Locale.ROOT)) {
            case "deepseek-flash", "deepseek-v4-flash", "deepseek-v4-flash-vision-exp", "deepseek-v4.1-flash-1017" -> FLASH;
            case "deepseek-v4-pro", "deepseek-v4-pro-0813" -> PRO;
            default -> null;
        };
        if (rate == null) return null;

        ZonedDateTime local;
        try {
            local = timestamp.atZone(BEIJING);
        } catch (DateTimeException invalid) {
            return null;
        }
        LocalDate date = local.toLocalDate();
        Boolean peak = peakWindow(date, local.toLocalTime());
        if (peak == null) return null;

        if (hit == null && miss == null) {
            if (prompt == null || prompt != 0) return null;
            hit = 0L;
            miss = 0L;
        } else if (hit == null || miss == null) {
            long reported = hit == null ? miss : hit;
            if (prompt == null || prompt < reported) return null;
            if (hit == null) hit = prompt - reported;
            else miss = prompt - reported;
        }
        if (prompt != null && (hit > prompt || miss != prompt - hit)) return null;

        BigDecimal amount = rate.hit().multiply(BigDecimal.valueOf(hit))
                .add(rate.miss().multiply(BigDecimal.valueOf(miss)))
                .add(rate.output().multiply(BigDecimal.valueOf(completion)))
                .movePointLeft(6);
        return peak ? amount.add(amount) : amount;
    }

    /** The OCR tool bills provider-reported successful pages, including any charged partial output. */
    public static BigDecimal ocrCost(long successfulPages) {
        return successfulPages >= 0 ? OCR_PAGE.multiply(BigDecimal.valueOf(successfulPages)) : null;
    }

    private static Boolean peakWindow(LocalDate date, LocalTime time) {
        if (date.getDayOfWeek().compareTo(DayOfWeek.FRIDAY) > 0) return false;
        boolean withinHours = (!time.isBefore(MORNING_START) && time.isBefore(MORNING_END))
                || (!time.isBefore(AFTERNOON_START) && time.isBefore(AFTERNOON_END));
        if (!withinHours) return false;
        List<Holiday> holidays = HOLIDAYS.get(date.getYear());
        if (holidays == null) return null;
        return holidays.stream().noneMatch(holiday -> holiday.includes(date));
    }

    private static boolean negative(Long count) { return count != null && count < 0; }

    private record Holiday(int month, int firstDay, int lastDay) {
        boolean includes(LocalDate date) {
            return month == date.getMonthValue() && date.getDayOfMonth() >= firstDay && date.getDayOfMonth() <= lastDay;
        }
    }

    private record Rate(BigDecimal hit, BigDecimal miss, BigDecimal output) { }
}
