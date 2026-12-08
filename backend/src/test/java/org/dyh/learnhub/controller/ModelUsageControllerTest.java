package org.dyh.learnhub.controller;

import com.fasterxml.jackson.databind.SerializationFeature;
import org.dyh.learnhub.service.ModelUsageService;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ModelUsageControllerTest {
    @Test
    void distinguishesAnEmptyProfileAndReturnsFlatTotalsAndOffsetTimestamps() throws Exception {
        var service = mock(ModelUsageService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new ModelUsageController(service))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(Jackson2ObjectMapperBuilder.json()
                        .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build())).build();
        var id = UUID.randomUUID();
        var recorded = OffsetDateTime.parse("2026-12-07T00:01:02+08:00");
        var totals = new ModelUsageService.Totals(1, 0, 0, 0, 0, 0, 0, BigDecimal.ZERO, 0, 1);
        var day = LocalDate.parse("2026-12-07");
        when(service.summary(7)).thenReturn(new ModelUsageService.Summary(7, "2026-12-01", day.toString(),
                totals, List.of(), List.of(new ModelUsageService.Daily(day, totals))));
        when(service.operations(7, day, null, null, "", null, 50)).thenReturn(new ModelUsageService.OperationsPage(
                List.of(new ModelUsageService.Operation(3L, id.toString(), "合成任务", recorded, recorded, totals)), null));
        when(service.calls(7, null, null, null, null, id, null, 50)).thenReturn(new ModelUsageService.CallsPage(
                List.of(new ModelUsageService.Call(3L, recorded, id.toString(), "合成问答", "合成模型", "",
                        null, null, null, null, true)), null));
        mvc.perform(get("/api/model/usage")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.daily[0].date").value("2026-12-07"))
                .andExpect(jsonPath("$.data.daily[0].unpricedDeepSeekCalls").value(1));
        mvc.perform(get("/api/model/usage/operations").param("profile", "").param("date", day.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.rows[0].operationId").value(id.toString()))
                .andExpect(jsonPath("$.data.rows[0].calls").value(1)).andExpect(jsonPath("$.data.rows[0].firstId").doesNotExist())
                .andExpect(jsonPath("$.data.rows[0].startedAt").value("2026-12-07T00:01:02+08:00"));
        mvc.perform(get("/api/model/usage/calls").param("operationId", id.toString())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows[0].occurredAt").value("2026-12-07T00:01:02+08:00"))
                .andExpect(jsonPath("$.data.rows[0].unpricedDeepSeek").value(true));
    }
}
