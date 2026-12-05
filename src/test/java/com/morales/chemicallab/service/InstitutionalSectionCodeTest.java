package com.morales.chemicallab.service;

import com.morales.chemicallab.security.SessionPrincipal;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.function.LongFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class InstitutionalSectionCodeTest {
    @Test
    void retriesWhenTheCodeIsLockedOrAlreadyStored() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        var administration = spy(new InstitutionalAdministration(jdbc, null, null, null, null,
                null, null, null, null, null, null));
        var actor = mock(SessionPrincipal.class);
        doAnswer(call -> call.<LongFunction<Long>>getArgument(4).apply(9L))
                .when(administration).scoped(eq(actor), eq(7L), eq(true),
                        eq(InstitutionalAdministration.Capability.ACADEMIC), any());
        doNothing().when(administration).evidence(actor, 7L, "CLASS_CREATED", "AcademicClass", 42L, null);
        when(jdbc.queryForObject(contains("from evaluation_runtime.periods"), eq(Boolean.class), eq(4L), eq(7L)))
                .thenReturn(true);
        when(jdbc.queryForObject(contains("pg_try_advisory_xact_lock"), eq(Boolean.class), anyString()))
                .thenReturn(false, true, true);
        when(jdbc.queryForList(contains("where upper(code)=?"), eq(Long.class), eq(7L), eq(4L),
                anyString(), eq("Química · 3.º B"), anyString())).thenReturn(List.of(), List.of(42L));

        assertEquals(42L, administration.createClass(actor, 7L, new InstitutionalAdministration.NewClass(4L, 3, "B")));

        var lockCodes = ArgumentCaptor.forClass(String.class);
        verify(jdbc, times(3)).queryForObject(contains("pg_try_advisory_xact_lock"), eq(Boolean.class), lockCodes.capture());
        assertTrue(lockCodes.getAllValues().stream().allMatch(code -> code.matches("(?:[A-Z][2-9]){3}")));
        var insertCodes = ArgumentCaptor.forClass(String.class);
        var comparisonCodes = ArgumentCaptor.forClass(String.class);
        verify(jdbc, times(2)).queryForList(contains("where upper(code)=?"), eq(Long.class), eq(7L), eq(4L),
                insertCodes.capture(), eq("Química · 3.º B"), comparisonCodes.capture());
        assertEquals(lockCodes.getAllValues().subList(1, 3), insertCodes.getAllValues());
        assertEquals(insertCodes.getAllValues(), comparisonCodes.getAllValues());
    }
}
