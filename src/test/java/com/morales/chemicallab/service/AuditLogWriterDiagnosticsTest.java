package com.morales.chemicallab.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.morales.chemicallab.entity.SystemLog;
import com.morales.chemicallab.repository.SystemLogRepository;
import com.morales.chemicallab.security.audit.AuditSignals;
import com.morales.chemicallab.security.audit.AuditUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;
import java.sql.SQLException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AuditLogWriterDiagnosticsTest {
    final SystemLogRepository repository = mock(SystemLogRepository.class);
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final AuditLogWriter writer = new AuditLogWriter(repository, jdbc, new AuditSignals(new SimpleMeterRegistry()));
    final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    Logger logger;
    Level previousLevel;

    @BeforeEach void attach() {
        logger = (Logger) LoggerFactory.getLogger(AuditLogWriter.class);
        // Otro test del mismo proceso puede haber cambiado el nivel; el aviso debe capturarse siempre.
        previousLevel = logger.getLevel();
        logger.setLevel(Level.WARN);
        logs.start();
        logger.addAppender(logs);
    }
    @AfterEach void detach() { logger.detachAppender(logs); logger.setLevel(previousLevel); }

    @Test void persistLogsExceptionClassesAndSqlStateButNeverMessagesOrValues() {
        var secret = "valor-secreto-del-usuario-1234";
        var driver = new SQLException("ERROR: canceling statement due to statement timeout, value=" + secret, "57014");
        when(repository.saveAndFlush(any())).thenThrow(new org.springframework.dao.QueryTimeoutException("sql [insert ... " + secret + "]", driver));
        // the writer is MANDATORY-transactional through the proxy; the target class is exercised directly here
        assertThatThrownBy(() -> writer.persist(new SystemLog())).isInstanceOf(AuditUnavailableException.class);
        assertThat(logs.list).hasSize(1);
        var line = logs.list.get(0).getFormattedMessage();
        assertThat(line).contains("org.springframework.dao.QueryTimeoutException", "java.sql.SQLException", "57014");
        assertThat(line).doesNotContain(secret).doesNotContain("insert").doesNotContain("timeout, value");
        assertThat(logs.list.get(0).getThrowableProxy()).as("sin traza: el mensaje del controlador podría llevar datos").isNull();
    }

    @Test void persistReportsNoSqlStateWhenTheFailureIsNotFromTheDriver() {
        when(repository.saveAndFlush(any())).thenThrow(new IllegalStateException("pool agotado"));
        assertThatThrownBy(() -> writer.persist(new SystemLog())).isInstanceOf(AuditUnavailableException.class);
        assertThat(logs.list.get(0).getFormattedMessage()).contains("IllegalStateException", "sqlState=none").doesNotContain("pool agotado");
    }

    @Test void rejectionDeadlinesKeepTheLocalDefaultsExactly() throws Exception {
        when(jdbc.update(anyString())).thenReturn(0);
        writer.persistRejection(new SystemLog());
        verify(jdbc).execute("set local lock_timeout='250ms'");
        verify(jdbc).execute("set local statement_timeout='1500ms'");
        var tx = AuditLogWriter.class.getMethod("persistRejection", SystemLog.class).getAnnotation(Transactional.class);
        assertThat(tx.timeout()).isEqualTo(-1);
        assertThat(tx.timeoutString()).isEqualTo("${app.timeouts.audit-rejection-tx-seconds:2}");
    }

    @Test void rejectionDeadlinesAreConfigurable() {
        ReflectionTestUtils.setField(writer, "rejectionLockTimeoutMs", 1000);
        ReflectionTestUtils.setField(writer, "rejectionStatementTimeoutMs", 6000);
        when(jdbc.update(anyString())).thenReturn(0);
        writer.persistRejection(new SystemLog());
        verify(jdbc).execute("set local lock_timeout='1000ms'");
        verify(jdbc).execute("set local statement_timeout='6000ms'");
    }
}
