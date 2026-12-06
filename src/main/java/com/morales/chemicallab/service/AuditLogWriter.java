package com.morales.chemicallab.service;
import com.morales.chemicallab.entity.SystemLog;
import com.morales.chemicallab.repository.SystemLogRepository;
import com.morales.chemicallab.security.audit.*;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.*;
/** Success participates in the business commit; rejection evidence follows business rollback. */
@Component @RequiredArgsConstructor
public class AuditLogWriter {
    private static final Logger LOG=LoggerFactory.getLogger(AuditLogWriter.class);
    private final SystemLogRepository systemLogRepository;
    private final JdbcTemplate jdbc;
    private final AuditSignals signals;
    // Plazos de la evidencia de rechazo. Los valores por omisión son los pensados para una base local;
    // en entornos lentos (Render 0,1 CPU + Neon) se amplían por variable de entorno (DEPLOY.md).
    @Value("${app.timeouts.audit-rejection-lock-ms:250}") private int rejectionLockTimeoutMs=250;
    @Value("${app.timeouts.audit-rejection-statement-ms:1500}") private int rejectionStatementTimeoutMs=1500;
    @Transactional(propagation=Propagation.MANDATORY)
    public void persist(SystemLog log){
        try {systemLogRepository.saveAndFlush(log);}
        catch(RuntimeException ex){
            // Flush includes pending business entities: preserve the T07-B quota contract.
            if(com.morales.chemicallab.security.storage.StorageErrors.quota(ex))throw ex;
            // Solo clases y SQLSTATE: nunca mensajes del controlador, SQL ni valores (pueden contener datos).
            LOG.warn("Required audit evidence not persisted: exception={} root={} sqlState={}",
                ex.getClass().getName(),rootClass(ex),sqlState(ex));
            signals.failure("required_persist_failed");throw new AuditUnavailableException();
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void afterCompletion(int status){
                signals.count(status==STATUS_COMMITTED?"required_committed":"required_rolled_back");
                if(status==STATUS_UNKNOWN)signals.failure("commit_unknown");
            }
        });
    }
    @Transactional(propagation=Propagation.REQUIRES_NEW,timeoutString="${app.timeouts.audit-rejection-tx-seconds:2}")
    public boolean persistRejection(SystemLog log){
        jdbc.execute("set local lock_timeout='"+rejectionLockTimeoutMs+"ms'");
        jdbc.execute("set local statement_timeout='"+rejectionStatementTimeoutMs+"ms'");
        int reserved=jdbc.update("""
            update audit_rejection_budget set
                used=case when window_start<date_trunc('minute',statement_timestamp()) then 1 else used+1 end,
                window_start=date_trunc('minute',statement_timestamp())
            where id=1 and window_start<=date_trunc('minute',statement_timestamp())
                and (window_start<date_trunc('minute',statement_timestamp()) or used<120)
            """);
        if(reserved==0)return false;
        systemLogRepository.saveAndFlush(log);
        return true;
    }
    /** SQLSTATE of the first SQLException in the cause chain, or "none". It is five alphanumerics, never a value. */
    static String sqlState(Throwable error){
        var seen=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable,Boolean>());
        for(Throwable t=error;t!=null && seen.add(t);t=t.getCause())
            if(t instanceof java.sql.SQLException sql && sql.getSQLState()!=null && sql.getSQLState().matches("[0-9A-Z]{5}"))return sql.getSQLState();
        return "none";
    }
    static String rootClass(Throwable error){
        var seen=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable,Boolean>());
        Throwable last=error;
        for(Throwable t=error;t!=null && seen.add(t);t=t.getCause())last=t;
        return last.getClass().getName();
    }
}
