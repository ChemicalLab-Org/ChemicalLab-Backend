package com.morales.chemicallab.security;

import org.springframework.security.access.AccessDeniedException;
import java.util.regex.Pattern;

/** A requested view becomes immutable once CONNECT has been authorized. */
public record WhiteboardScope(long institution, long clazz, boolean teacher) {
    private static final Pattern CONNECT = Pattern.compile("([1-9][0-9]{0,18})/([1-9][0-9]{0,18})/([1-9][0-9]{0,18})/(teacher|student)");
    /** Aviso de cambios en las pizarras de la sección (sin pizarra concreta): "colegio/sección/section/rol". */
    private static final Pattern SECTION = Pattern.compile("([1-9][0-9]{0,18})/([1-9][0-9]{0,18})/section/(teacher|student)");

    public record Target(WhiteboardScope scope, long board) {
        /** Canal de la sección: solo recibe avisos de pizarras creadas, cerradas o con otro estado. */
        public boolean section() { return board == 0; }
        public String topic() { return "/topic" + destination(); }
        public String draw() { return "/app" + destination() + "/draw"; }
        public String ready() { return "/app" + destination() + "/ready"; }
        private String destination() {
            return "/institutions/" + scope.institution() + "/classes/" + scope.clazz() + "/whiteboards/v1/"
                + (section() ? "section" : Long.toString(board));
        }
    }

    /** Destino de los avisos de la sección, el mismo para docentes y alumnos. */
    public static String sectionTopic(long institution, long clazz) {
        return new Target(new WhiteboardScope(institution, clazz, false), 0).topic();
    }

    static Target parse(String value) {
        var section = SECTION.matcher(value == null ? "" : value);
        if (section.matches()) {
            try {
                return new Target(new WhiteboardScope(Long.parseLong(section.group(1)), Long.parseLong(section.group(2)),
                    "teacher".equals(section.group(3))), 0);
            } catch (NumberFormatException ex) {
                throw new AccessDeniedException("PROTOCOL_REJECTED");
            }
        }
        var match = CONNECT.matcher(value == null ? "" : value);
        if (!match.matches()) throw new AccessDeniedException("PROTOCOL_REJECTED");
        try {
            return new Target(new WhiteboardScope(Long.parseLong(match.group(1)), Long.parseLong(match.group(2)),
                "teacher".equals(match.group(4))), Long.parseLong(match.group(3)));
        } catch (NumberFormatException ex) {
            throw new AccessDeniedException("PROTOCOL_REJECTED");
        }
    }
}
