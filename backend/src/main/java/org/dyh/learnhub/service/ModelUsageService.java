package org.dyh.learnhub.service;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.JsonNode;
import org.dyh.learnhub.ai.ModelUsageRun;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

/** Durable model call metadata and daily aggregates. */
@Service
public class ModelUsageService {
    private static final Logger log = LoggerFactory.getLogger(ModelUsageService.class);
    private static final ZoneId USAGE_ZONE = ZoneId.of("Asia/Shanghai");
    private static final String INSERT_CALL = """
            INSERT INTO model_usage_call (occurred_at, operation_id, operation_label, operation_name, profile_name, model_name,
                prompt_tokens, completion_tokens, total_tokens, cost_cny, unpriced_deepseek)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;
    private static final String AGGREGATE_USAGE = """
            SUM(calls) AS call_count, SUM(reported_calls) AS reported_count,
            SUM(prompt_reported_calls) AS prompt_reported_count, SUM(completion_reported_calls) AS completion_reported_count,
            SUM(prompt_tokens) AS prompt_count, SUM(completion_tokens) AS completion_count, SUM(total_tokens) AS token_count,
            SUM(cost_cny) AS cost, SUM(priced_calls) AS priced_count, SUM(unpriced_deepseek_calls) AS unpriced_deepseek_count
            FROM model_usage_daily WHERE usage_date BETWEEN ? AND ?
            """;
    private static final String MERGE_SAMPLE = """
            INSERT INTO model_usage_daily (usage_date, operation_name, profile_name, model_name, calls,
                reported_calls, prompt_reported_calls, completion_reported_calls,
                prompt_tokens, completion_tokens, total_tokens, cost_cny, priced_calls, unpriced_deepseek_calls)
            VALUES (?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?) AS sample
            ON DUPLICATE KEY UPDATE
                calls = model_usage_daily.calls + sample.calls,
                reported_calls = model_usage_daily.reported_calls + sample.reported_calls,
                prompt_reported_calls = model_usage_daily.prompt_reported_calls + sample.prompt_reported_calls,
                completion_reported_calls = model_usage_daily.completion_reported_calls + sample.completion_reported_calls,
                prompt_tokens = model_usage_daily.prompt_tokens + sample.prompt_tokens,
                completion_tokens = model_usage_daily.completion_tokens + sample.completion_tokens,
                total_tokens = model_usage_daily.total_tokens + sample.total_tokens,
                cost_cny = model_usage_daily.cost_cny + sample.cost_cny,
                priced_calls = model_usage_daily.priced_calls + sample.priced_calls,
                unpriced_deepseek_calls = model_usage_daily.unpriced_deepseek_calls + sample.unpriced_deepseek_calls
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate independentTransaction;
    private final Clock clock;

    @Autowired
    public ModelUsageService(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this(jdbc, transactionManager, Clock.system(USAGE_ZONE));
    }

    ModelUsageService(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, Clock clock) {
        this.jdbc = jdbc;
        this.independentTransaction = new TransactionTemplate(transactionManager);
        independentTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock.withZone(USAGE_ZONE);
    }

    /** Record standard provider counters without retaining the response itself. */
    public void recordResponse(String operation, String profile, String model, JsonNode response) {
        recordResponse(operation, profile, model, response, false, null);
    }

    public void recordResponse(String operation, String profile, String model, JsonNode response,
                               boolean officialDeepSeek, BigDecimal costCny) {
        JsonNode usage = response == null ? null : response.path("usage");
        record(operation, profile, model, counter(usage, "prompt_tokens", "input_tokens"),
                counter(usage, "completion_tokens", "output_tokens"), counter(usage, "total_tokens"),
                officialDeepSeek, costCny);
    }

    /** Null counters mean the provider did not report the corresponding value. */
    public void record(String operation, String profile, String model,
                       Long promptTokens, Long completionTokens, Long totalTokens) {
        record(operation, profile, model, promptTokens, completionTokens, totalTokens, false, null);
    }

    public void record(String operation, String profile, String model, Long promptTokens, Long completionTokens,
                       Long totalTokens, boolean officialDeepSeek, BigDecimal costCny) {
        try {
            Long prompt = nonnegative(promptTokens);
            Long completion = nonnegative(completionTokens);
            Long total = totalTokens(prompt, completion, totalTokens);
            boolean priced = officialDeepSeek && costCny != null && costCny.signum() >= 0;
            boolean unpricedDeepSeek = officialDeepSeek && !priced;
            LocalDateTime recorded = LocalDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
            String operationName = label(operation, "其他模型操作", 128);
            String profileName = label(profile, "", 128);
            String modelName = label(model, "未知模型", 255);
            var run = ModelUsageRun.currentOrNew(operationName);
            // Commit the pair together, even when the calling business transaction later rolls back.
            independentTransaction.executeWithoutResult(status -> {
                jdbc.update(MERGE_SAMPLE, Date.valueOf(recorded.toLocalDate()), operationName, profileName, modelName,
                        total == null ? 0 : 1, prompt == null ? 0 : 1, completion == null ? 0 : 1,
                        prompt == null ? 0L : prompt, completion == null ? 0L : completion, total == null ? 0L : total,
                        priced ? costCny : BigDecimal.ZERO, priced ? 1 : 0, unpricedDeepSeek ? 1 : 0);
                jdbc.update(INSERT_CALL, recorded, run.id(), label(run.label(), operationName, 128), operationName, profileName, modelName,
                        prompt, completion, total, priced ? costCny : null, unpricedDeepSeek);
            });
        } catch (RuntimeException unavailable) {
            log.warn("写入模型用量统计失败（{}）", unavailable.getClass().getSimpleName());
        }
    }

    private LocalDate startDate(int days, LocalDate end) {
        if (days != 7 && days != 30 && days != 90) throw new IllegalArgumentException("统计范围支持最近 7、30 或 90 天");
        return end.minusDays(days - 1L);
    }

    @Transactional(readOnly = true)
    public Summary summary(int days) {
        LocalDate end = LocalDate.now(clock);
        LocalDate start = startDate(days, end);
        List<Row> rows = jdbc.query("SELECT operation_name, model_name, profile_name, " + AGGREGATE_USAGE + """
                GROUP BY operation_name, model_name, profile_name
                ORDER BY token_count DESC, call_count DESC, operation_name, model_name, profile_name
                """, (result, row) -> new Row(result.getString("operation_name"), result.getString("model_name"),
                result.getString("profile_name"), result.getLong("call_count"), result.getLong("reported_count"),
                result.getLong("prompt_reported_count"), result.getLong("completion_reported_count"),
                result.getLong("prompt_count"), result.getLong("completion_count"), result.getLong("token_count"),
                result.getBigDecimal("cost"), result.getLong("priced_count"), result.getLong("unpriced_deepseek_count")),
                Date.valueOf(start), Date.valueOf(end));
        List<Daily> stored = jdbc.query("SELECT usage_date, " + AGGREGATE_USAGE + "GROUP BY usage_date",
                (result, row) -> new Daily(result.getDate("usage_date").toLocalDate(), totals(result)),
                Date.valueOf(start), Date.valueOf(end));
        var byDate = new HashMap<LocalDate, Daily>();
        for (Daily day : stored) byDate.put(day.date(), day);
        var daily = new ArrayList<Daily>(days);
        for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
            daily.add(byDate.getOrDefault(date, new Daily(date, Totals.ZERO)));
        }
        Totals overview = Totals.ZERO;
        for (Row row : rows) overview = overview.plus(row);
        return new Summary(days, start.toString(), end.toString(), overview, rows, daily);
    }

    private static Totals totals(ResultSet result) throws SQLException {
        return new Totals(result.getLong("call_count"), result.getLong("reported_count"),
                result.getLong("prompt_reported_count"), result.getLong("completion_reported_count"),
                result.getLong("prompt_count"), result.getLong("completion_count"), result.getLong("token_count"),
                result.getBigDecimal("cost"), result.getLong("priced_count"), result.getLong("unpriced_deepseek_count"));
    }

    private void appendFilters(StringBuilder sql, List<Object> parameters, int days, LocalDate date,
                               String operation, String model, String profile) {
        LocalDate end = LocalDate.now(clock);
        LocalDate start = startDate(days, end);
        if (date != null && (date.isBefore(start) || date.isAfter(end))) throw new IllegalArgumentException("日期超出统计范围");
        sql.append(" WHERE occurred_at >= ? AND occurred_at < ?");
        parameters.add((date == null ? start : date).atStartOfDay());
        parameters.add((date == null ? end : date).plusDays(1).atStartOfDay());
        if (operation != null) {
            sql.append(" AND operation_name = ?");
            parameters.add(operation);
        }
        if (model != null) {
            sql.append(" AND model_name = ?");
            parameters.add(model);
        }
        if (profile != null) {
            sql.append(" AND profile_name = ?");
            parameters.add(profile);
        }
    }

    private static void checkPage(Long beforeId, int limit) {
        if (beforeId != null && beforeId <= 0) throw new IllegalArgumentException("分页游标必须为正数");
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("每页支持 1 至 100 条记录");
    }

    public CallsPage calls(int days, LocalDate date, String operation, String model, String profile, UUID operationId,
                           Long beforeId, int limit) {
        checkPage(beforeId, limit);
        var sql = new StringBuilder("""
                SELECT id, occurred_at, operation_id, operation_name, model_name, profile_name,
                    prompt_tokens, completion_tokens, total_tokens, cost_cny, unpriced_deepseek
                FROM model_usage_call
                """);
        List<Object> parameters = new ArrayList<>();
        if (operationId == null) {
            appendFilters(sql, parameters, days, date, operation, model, profile);
        } else {
            sql.append(" WHERE operation_id = ?");
            parameters.add(operationId.toString());
        }
        if (beforeId != null) {
            sql.append(" AND id < ?");
            parameters.add(beforeId);
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        parameters.add(limit + 1);
        List<Call> rows = jdbc.query(sql.toString(), (rs, row) -> new Call(rs.getLong("id"),
                offsetTime(rs, "occurred_at"), rs.getString("operation_id"),
                rs.getString("operation_name"), rs.getString("model_name"), rs.getString("profile_name"),
                rs.getObject("prompt_tokens", Long.class), rs.getObject("completion_tokens", Long.class),
                rs.getObject("total_tokens", Long.class), rs.getBigDecimal("cost_cny"), rs.getBoolean("unpriced_deepseek")),
                parameters.toArray());
        return rows.size() > limit ? new CallsPage(rows.subList(0, limit), rows.get(limit - 1).id()) : new CallsPage(rows, null);
    }

    public OperationsPage operations(int days, LocalDate date, String operation, String model, String profile,
                                     Long beforeId, int limit) {
        checkPage(beforeId, limit);
        var sql = new StringBuilder("WITH matching AS (SELECT DISTINCT operation_id FROM model_usage_call");
        List<Object> parameters = new ArrayList<>();
        appendFilters(sql, parameters, days, date, operation, model, profile);
        // Page by the first call's immutable ID. New calls in an existing run must not move it between pages.
        sql.append("""
                ), run_page AS (
                    SELECT matching.operation_id,
                        (SELECT MIN(c.id) FROM model_usage_call c WHERE c.operation_id = matching.operation_id) AS first_id
                    FROM matching
                """);
        if (beforeId != null) {
            sql.append(" HAVING first_id < ?");
            parameters.add(beforeId);
        }
        // Only filter group membership above. Once selected, a run includes its other dates, models and profiles.
        sql.append("""
                 ORDER BY first_id DESC LIMIT ?
                )
                SELECT r.first_id, r.operation_id, MIN(c.operation_label) AS operation_label,
                    MIN(c.occurred_at) AS started_at, MAX(c.occurred_at) AS ended_at,
                    COUNT(*) AS call_count, COUNT(c.total_tokens) AS reported_count,
                    COUNT(c.prompt_tokens) AS prompt_reported_count, COUNT(c.completion_tokens) AS completion_reported_count,
                    COALESCE(SUM(c.prompt_tokens), 0) AS prompt_count, COALESCE(SUM(c.completion_tokens), 0) AS completion_count,
                    COALESCE(SUM(c.total_tokens), 0) AS token_count, COALESCE(SUM(c.cost_cny), 0) AS cost,
                    COUNT(c.cost_cny) AS priced_count, SUM(c.unpriced_deepseek) AS unpriced_deepseek_count
                FROM run_page r JOIN model_usage_call c ON r.operation_id = c.operation_id
                GROUP BY r.first_id, r.operation_id ORDER BY r.first_id DESC
                """);
        parameters.add(limit + 1);
        List<Operation> rows = jdbc.query(sql.toString(), (rs, row) -> new Operation(rs.getLong("first_id"),
                rs.getString("operation_id"), rs.getString("operation_label"), offsetTime(rs, "started_at"),
                offsetTime(rs, "ended_at"), totals(rs)), parameters.toArray());
        return rows.size() > limit ? new OperationsPage(rows.subList(0, limit), rows.get(limit - 1).firstId())
                : new OperationsPage(rows, null);
    }

    private static OffsetDateTime offsetTime(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, LocalDateTime.class).atZone(USAGE_ZONE).toOffsetDateTime();
    }

    public record Summary(int days, String startDate, String endDate, Totals overview, List<Row> rows, List<Daily> daily) {}
    public record Daily(LocalDate date, @JsonUnwrapped Totals totals) {}
    public record Call(long id, OffsetDateTime occurredAt, String operationId, String operation, String model, String profile,
                       Long promptTokens, Long completionTokens, Long totalTokens, BigDecimal costCny, boolean unpricedDeepSeek) {}
    public record CallsPage(List<Call> rows, Long nextBeforeId) {}
    public record Operation(@com.fasterxml.jackson.annotation.JsonIgnore long firstId, String operationId, String operationLabel,
                            OffsetDateTime startedAt, OffsetDateTime endedAt, @JsonUnwrapped Totals totals) {}
    public record OperationsPage(List<Operation> rows, Long nextBeforeId) {}

    public record Row(String operation, String model, String profile, long calls, long reportedCalls,
                      long promptReportedCalls, long completionReportedCalls, long promptTokens,
                      long completionTokens, long totalTokens, BigDecimal costCny, long pricedCalls,
                      long unpricedDeepSeekCalls) {}

    public record Totals(long calls, long reportedCalls, long promptReportedCalls, long completionReportedCalls,
                         long promptTokens, long completionTokens, long totalTokens, BigDecimal costCny,
                         long pricedCalls, long unpricedDeepSeekCalls) {
        private static final Totals ZERO = new Totals(0, 0, 0, 0, 0, 0, 0, BigDecimal.ZERO, 0, 0);

        private Totals plus(Row row) {
            return new Totals(calls + row.calls(), reportedCalls + row.reportedCalls(),
                    promptReportedCalls + row.promptReportedCalls(), completionReportedCalls + row.completionReportedCalls(),
                    promptTokens + row.promptTokens(), completionTokens + row.completionTokens(), totalTokens + row.totalTokens(),
                    costCny.add(row.costCny()), pricedCalls + row.pricedCalls(), unpricedDeepSeekCalls + row.unpricedDeepSeekCalls());
        }
    }

    private static Long nonnegative(Long value) {
        return value != null && value >= 0 ? value : null;
    }

    private static Long counter(JsonNode usage, String field) {
        JsonNode value = usage == null ? null : usage.path(field);
        return value != null && value.isIntegralNumber() && value.canConvertToLong() ? value.longValue() : null;
    }

    private static Long counter(JsonNode usage, String field, String alternate) {
        Long reported = counter(usage, field);
        return reported != null ? reported : counter(usage, alternate);
    }

    private static Long totalTokens(Long prompt, Long completion, Long reported) {
        Long total = nonnegative(reported);
        if (total != null) return total;
        return prompt != null && completion != null && Long.MAX_VALUE - prompt >= completion ? prompt + completion : null;
    }

    private static String label(String value, String fallback, int maxLength) {
        if (value == null || value.isBlank()) return fallback;
        String clean = value.strip();
        int size = clean.codePointCount(0, clean.length());
        return size <= maxLength ? clean : clean.substring(0, clean.offsetByCodePoints(0, maxLength));
    }
}
