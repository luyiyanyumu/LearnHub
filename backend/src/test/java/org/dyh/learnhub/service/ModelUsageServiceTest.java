package org.dyh.learnhub.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ModelUsageServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ModelUsageService usage = new ModelUsageService(jdbc, mock(PlatformTransactionManager.class),
            Clock.fixed(Instant.parse("2026-12-06T16:01:00Z"), ZoneId.of("UTC")));

    @Test
    void recordsUsageWithoutInventingMissingFields() throws Exception {
        var response = new ObjectMapper().readTree("""
                {"usage":{"prompt_tokens":0,"completion_tokens":3},"choices":[{"message":{"content":"示例正文"}}]}
                """);
        usage.recordResponse("合成问答", "合成档案", "synthetic-model", response);
        usage.recordResponse("合成 OCR", null, "synthetic-ocr", null);
        usage.recordResponse("合成识别", "合成档案", "synthetic-vision", new ObjectMapper().readTree("""
                {"usage":{"prompt_tokens":-2,"completion_tokens":"7","total_tokens":19}}
                """));

        Date day = Date.valueOf("2026-12-07");
        verify(jdbc).update(contains("ON DUPLICATE KEY UPDATE"), eq(day), eq("合成问答"), eq("合成档案"),
                eq("synthetic-model"), eq(1), eq(1), eq(1), eq(0L), eq(3L), eq(3L), eq(BigDecimal.ZERO), eq(0), eq(0));
        verify(jdbc).update(contains("ON DUPLICATE KEY UPDATE"), eq(day), eq("合成 OCR"), eq(""),
                eq("synthetic-ocr"), eq(0), eq(0), eq(0), eq(0L), eq(0L), eq(0L), eq(BigDecimal.ZERO), eq(0), eq(0));
        verify(jdbc).update(contains("ON DUPLICATE KEY UPDATE"), eq(day), eq("合成识别"), eq("合成档案"),
                eq("synthetic-vision"), eq(1), eq(0), eq(0), eq(0L), eq(0L), eq(19L), eq(BigDecimal.ZERO), eq(0), eq(0));
        verify(jdbc).update(contains("INSERT INTO model_usage_call"), eq(LocalDateTime.parse("2026-12-07T00:01")),
                anyString(), eq("合成识别"), eq("合成识别"), eq("合成档案"), eq("synthetic-vision"),
                isNull(), isNull(), eq(19L), isNull(), eq(false));
    }

    @Test
    void recognizesOcrCountersAndSeparatesOfficialZeroMissingAndThirdPartyCosts() throws Exception {
        var ocr = new ObjectMapper().readTree("""
                {"usage":{"input_tokens":9,"output_tokens":7,"total_tokens":16}}
                """);
        usage.recordResponse("合成 OCR", "", "synthetic-ocr", ocr, true, new BigDecimal("0.003"));
        usage.record("合成问答", "", "test-chat", 0L, 0L, 0L, true, BigDecimal.ZERO);
        usage.record("合成问答", "", "unknown-chat", 0L, 0L, 0L, true, null);
        usage.record("合成问答", "", "third-party", 0L, 0L, 0L, false, BigDecimal.ONE);

        Date day = Date.valueOf("2026-12-07");
        verify(jdbc).update(contains("ON DUPLICATE KEY UPDATE"), eq(day), eq("合成 OCR"), eq(""),
                eq("synthetic-ocr"), eq(1), eq(1), eq(1), eq(9L), eq(7L), eq(16L), eq(new BigDecimal("0.003")), eq(1), eq(0));
        verify(jdbc).update(contains("ON DUPLICATE KEY UPDATE"), eq(day), eq("合成问答"), eq(""),
                eq("test-chat"), eq(1), eq(1), eq(1), eq(0L), eq(0L), eq(0L), eq(BigDecimal.ZERO), eq(1), eq(0));
        verify(jdbc).update(contains("ON DUPLICATE KEY UPDATE"), eq(day), eq("合成问答"), eq(""),
                eq("unknown-chat"), eq(1), eq(1), eq(1), eq(0L), eq(0L), eq(0L), eq(BigDecimal.ZERO), eq(0), eq(1));
        verify(jdbc).update(contains("ON DUPLICATE KEY UPDATE"), eq(day), eq("合成问答"), eq(""),
                eq("third-party"), eq(1), eq(1), eq(1), eq(0L), eq(0L), eq(0L), eq(BigDecimal.ZERO), eq(0), eq(0));
        verify(jdbc).update(contains("INSERT INTO model_usage_call"), any(LocalDateTime.class), anyString(), eq("合成问答"),
                eq("合成问答"), eq(""), eq("test-chat"), eq(0L), eq(0L), eq(0L), eq(BigDecimal.ZERO), eq(false));
        verify(jdbc).update(contains("INSERT INTO model_usage_call"), any(LocalDateTime.class), anyString(), eq("合成问答"),
                eq("合成问答"), eq(""), eq("unknown-chat"), eq(0L), eq(0L), eq(0L), isNull(), eq(true));
    }

    @Test
    void summaryIncludesTodayAndCombinesOnlyProviderReportedTokenCounters() {
        var rowA = new ModelUsageService.Row("合成问答", "test-chat", "自定义", 8, 6, 5, 4, 50, 40, 120,
                new BigDecimal("0.00001402"), 5, 1);
        var rowB = new ModelUsageService.Row("合成 OCR", "test-ocr", "", 2, 0, 0, 0, 0, 0, 0,
                new BigDecimal("0.00300000"), 1, 0);
        when(jdbc.query(contains("SELECT operation_name"), org.mockito.ArgumentMatchers.<RowMapper<ModelUsageService.Row>>any(),
                eq(Date.valueOf("2026-12-01")), eq(Date.valueOf("2026-12-07")))).thenReturn(List.of(rowA, rowB));
        var totals = new ModelUsageService.Totals(10, 6, 5, 4, 50, 40, 120, new BigDecimal("0.00301402"), 6, 1);
        var stored = new ModelUsageService.Daily(LocalDate.parse("2026-12-03"), totals);
        when(jdbc.query(contains("SELECT usage_date"), org.mockito.ArgumentMatchers.<RowMapper<ModelUsageService.Daily>>any(),
                eq(Date.valueOf("2026-12-01")), eq(Date.valueOf("2026-12-07")))).thenReturn(List.of(stored));
        var summary = usage.summary(7);
        assertThat(summary.overview()).isEqualTo(totals);
        assertThat(summary.rows()).containsExactly(rowA, rowB);
        assertThat(summary.daily()).hasSize(7);
        assertThat(summary.daily().get(2)).isEqualTo(stored);
        assertThat(summary.daily().getFirst().date()).hasToString("2026-12-01");
        assertThat(summary.daily().getLast().date()).hasToString("2026-12-07");
        assertThat(summary.daily().getLast().totals().calls()).isZero();
        assertThatThrownBy(() -> usage.summary(8)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnboundedPagesAndDatesOutsideTheWindow() {
        assertThatThrownBy(() -> usage.calls(7, LocalDate.parse("2026-11-30"), null, null, null, null, null, 20))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> usage.calls(7, null, null, null, null, null, null, 101))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> usage.operations(7, null, null, null, null, 0L, 10))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aDatabaseFailureDoesNotFailTheModelOperation() {
        when(jdbc.update(anyString(), any(Object[].class)))
                .thenThrow(new IllegalStateException("synthetic outage"));
        assertThatCode(() -> usage.record("合成问答", "", "synthetic-model", null, null, null))
                .doesNotThrowAnyException();
    }
}
