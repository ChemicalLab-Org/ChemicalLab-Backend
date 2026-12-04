package com.morales.chemicallab.security;

import com.morales.chemicallab.entity.Role;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class PlatformAuthority {
    private final JdbcTemplate jdbc;

    public boolean allows(Authentication authentication) {
        return authentication != null && authentication.getPrincipal() instanceof SessionPrincipal actor && allows(actor);
    }

    public boolean allows(SessionPrincipal actor) {
        if (actor == null || actor.role()!=Role.ADMINISTRADOR || actor.temporaryPassword()) return false;
        if (!Boolean.TRUE.equals(jdbc.queryForObject(
                "select to_regclass('administration_runtime.platform_authority') is not null",Boolean.class))) return false;
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            select exists(select 1 from administration_runtime.platform_authority p
                join user_accounts u on u.id=p.account_id
                where p.account_id=? and u.active and u.role='ADMINISTRADOR')
            """,Boolean.class,actor.userId()));
    }
}
