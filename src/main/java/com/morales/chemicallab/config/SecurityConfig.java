package com.morales.chemicallab.config;

import com.morales.chemicallab.security.limits.AccountTrafficLimits;
import com.morales.chemicallab.security.limits.JsonInputGuard;
import com.morales.chemicallab.security.limits.TransportInputFilter;
import com.morales.chemicallab.security.limits.TransportLimits;

import com.morales.chemicallab.entity.Role;
import com.morales.chemicallab.security.CustomUserDetailsService;
import com.morales.chemicallab.security.JwtAuthenticationFilter;
import com.morales.chemicallab.security.RestAccessDeniedHandler;
import com.morales.chemicallab.security.RestAuthenticationEntryPoint;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import com.morales.chemicallab.security.CompatiblePasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

@Configuration
@RequiredArgsConstructor
public class SecurityConfig {

    // Nombres de roles sin prefijo ROLE_ — Spring Security lo agrega automáticamente al usar hasRole(...)
    private static final String ADMIN = Role.ADMINISTRADOR.name();
    private static final String DOCENTE = Role.DOCENTE.name();
    private static final String ESTUDIANTE = Role.ESTUDIANTE.name();

    private final CustomUserDetailsService userDetailsService;
    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final RestAuthenticationEntryPoint authenticationEntryPoint;
    private final RestAccessDeniedHandler accessDeniedHandler;
    private final TransportLimits transportLimits;
    private final JsonInputGuard inputGuard;
    private final AccountTrafficLimits trafficLimits;

    // Orígenes permitidos para CORS, separados por comas (propiedad app.cors.allowed-origins).
    // En despliegue se define con la URL del frontend; en local usa los orígenes de Angular.
    @Value("${app.cors.allowed-origins}")
    private String allowedOrigins;

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
            com.morales.chemicallab.security.PlatformAuthority platformAuthority) throws Exception {
        http
                // API REST sin estado: no necesitamos CSRF (no hay cookies de sesión) ni sesiones HTTP
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .csrf(csrf -> csrf.disable())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // Rutas públicas
                        .requestMatchers(HttpMethod.GET, "/api/health").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/login",
                                "/api/subscriptions/v1/mercado-pago/webhook").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/agreements/public", "/api/agreements/public/{id}").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/api/agreements/public", "/api/agreements/public/{id}").permitAll()

                        // Cambio de contraseña temporal — requiere autenticación JWT
                        .requestMatchers(HttpMethod.PATCH, "/api/auth/change-temporary-password").authenticated()

                        // Datos del usuario autenticado (validación de sesión) — requiere JWT
                        .requestMatchers(HttpMethod.GET, "/api/auth/me").authenticated()

                        // Documentación Swagger / OpenAPI — útil en desarrollo
                        .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()

                        // Handshake WebSocket/STOMP de la pizarra — la autenticación real
                        // ocurre en el frame STOMP CONNECT (JWT) vía ChannelInterceptor.
                        .requestMatchers("/ws/**").permitAll()

                        // Restablecimiento de contraseña de estudiante — solo DOCENTE
                        // (debe ir antes que la regla de docente para no quedar sombreado)
                        .requestMatchers(HttpMethod.PATCH, "/api/users/teachers/*/students/*/reset-password").hasRole(DOCENTE)

                        // Gestión de docentes — solo ADMINISTRADOR
                        .requestMatchers(HttpMethod.POST, "/api/users/teachers").hasRole(ADMIN)
                        .requestMatchers(HttpMethod.GET, "/api/users/teachers").hasRole(ADMIN)
                        .requestMatchers(HttpMethod.PATCH, "/api/users/teachers/*/deactivate").hasRole(ADMIN)
                        .requestMatchers(HttpMethod.PATCH, "/api/users/teachers/*/reset-password").hasRole(ADMIN)

                        // Gestión de estudiantes — solo DOCENTE
                        .requestMatchers(HttpMethod.POST, "/api/users/teachers/*/students").hasRole(DOCENTE)
                        .requestMatchers(HttpMethod.GET, "/api/users/teachers/*/students", "/api/users/teachers/*/students/summary").hasRole(DOCENTE)
                        .requestMatchers(HttpMethod.PUT, "/api/users/teachers/*/students/*").hasRole(DOCENTE)
                        .requestMatchers(HttpMethod.PATCH, "/api/users/teachers/*/students/*/deactivate").hasRole(DOCENTE)

                        // Activación/desactivación general de usuarios — solo ADMINISTRADOR
                        .requestMatchers(HttpMethod.PATCH, "/api/users/*/deactivate").hasRole(ADMIN)
                        .requestMatchers(HttpMethod.PATCH, "/api/users/*/activate").hasRole(ADMIN)

                        .requestMatchers("/api/admin/logs/**", "/api/platform/status/v1")
                        .access((authentication, request) -> new org.springframework.security.authorization.AuthorizationDecision(
                                platformAuthority.allows(authentication.get())))

                        // Consulta de métricas de uso — solo ADMINISTRADOR
                        // (cubierto por /api/admin/** pero se declara explícito por claridad)
                        .requestMatchers("/api/admin/usage-metrics/**").hasRole(ADMIN)

                        // Registro de uso por estudiante (instrumento de investigación) — solo
                        // ADMINISTRADOR (cubierto por /api/admin/** pero se declara explícito por claridad)
                        .requestMatchers("/api/admin/student-usage-records/**").hasRole(ADMIN)

                        // Panel administrativo (resumen, usuarios y actividad) — solo ADMINISTRADOR
                        .requestMatchers("/api/admin/**").hasRole(ADMIN)

                        // Registro de métricas de uso — cualquier usuario autenticado
                        // registra únicamente sus propias interacciones (el actor se toma del token)
                        .requestMatchers(HttpMethod.POST, "/api/usage-metrics/events").authenticated()

                        // Motor químico — cualquier usuario autenticado
                        .requestMatchers("/api/chemistry/**").authenticated()

                        // Contenidos conceptuales — acceso segmentado por rol
                        .requestMatchers("/api/concepts/teacher/**").hasRole(DOCENTE)
                        .requestMatchers("/api/concepts/student/**").hasRole(ESTUDIANTE)
                        .requestMatchers("/api/concepts/admin/**").hasRole(ADMIN)

                        // Evaluaciones — acceso segmentado por rol
                        .requestMatchers("/api/evaluations/teacher/**").hasRole(DOCENTE)
                        .requestMatchers("/api/evaluations/student/**").hasRole(ESTUDIANTE)
                        .requestMatchers("/api/evaluations/admin/**").hasRole(ADMIN)

                        // Pizarra interactiva en vivo — acceso segmentado por rol
                        .requestMatchers("/api/whiteboards/teacher/**").hasRole(DOCENTE)
                        .requestMatchers("/api/whiteboards/student/**").hasRole(ESTUDIANTE)
                        .requestMatchers("/api/whiteboards/admin/**").hasRole(ADMIN)

                        // Cualquier otro endpoint requiere autenticación
                        .anyRequest().authenticated()
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler)
                )
                .authenticationProvider(authenticationProvider())
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(new TransportInputFilter(transportLimits, inputGuard, trafficLimits),
                        org.springframework.security.web.access.intercept.AuthorizationFilter.class)
                .formLogin(form -> form.disable())
                .httpBasic(httpBasic -> httpBasic.disable());

        return http.build();
    }

    @Bean
    public AuthenticationProvider authenticationProvider() {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(userDetailsService);
        provider.setPasswordEncoder(passwordEncoder());
        return provider;
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration config) throws Exception {
        return config.getAuthenticationManager();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new CompatiblePasswordEncoder();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        // Orígenes permitidos leídos de app.cors.allowed-origins (lista separada por comas).
        // Se ignoran espacios y entradas vacías para tolerar variables de entorno mal formateadas.
        List<String> origins = Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .toList();
        config.setAllowedOrigins(origins);
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        // Idempotency-Key: la envían los comandos de pizarra; sin ella el navegador bloquea el preflight.
        config.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key"));
        // Necesario para que el frontend pueda leer la cabecera Authorization en la respuesta
        config.setAllowCredentials(true);
        config.setExposedHeaders(List.of("Retry-After", "X-Correlation-ID"));

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", config);
        return source;
    }
}
