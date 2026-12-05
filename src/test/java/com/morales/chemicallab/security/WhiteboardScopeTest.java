package com.morales.chemicallab.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WhiteboardScopeTest {
    @Test
    void parsesABoardConnectionAndItsExactDestinations() {
        var target = WhiteboardScope.parse("7/9/12/student");
        assertThat(target.section()).isFalse();
        assertThat(target.scope()).isEqualTo(new WhiteboardScope(7, 9, false));
        assertThat(target.topic()).isEqualTo("/topic/institutions/7/classes/9/whiteboards/v1/12");
        assertThat(target.draw()).isEqualTo("/app/institutions/7/classes/9/whiteboards/v1/12/draw");
    }

    @Test
    void parsesTheSectionChannelWithoutABoard() {
        var target = WhiteboardScope.parse("7/9/section/student");
        assertThat(target.section()).isTrue();
        assertThat(target.scope()).isEqualTo(new WhiteboardScope(7, 9, false));
        assertThat(target.topic()).isEqualTo("/topic/institutions/7/classes/9/whiteboards/v1/section")
            .isEqualTo(WhiteboardScope.sectionTopic(7, 9));
        assertThat(WhiteboardScope.parse("7/9/section/teacher").scope().teacher()).isTrue();
    }

    @Test
    void rejectsAnythingElse() {
        for (String value : List.of("", "7/9/0/student", "7/9/section", "7/9/section/admin", "0/9/section/student",
                "7/9/sections/student", "7/9/section/student/12", "a/9/section/student")) {
            assertThatThrownBy(() -> WhiteboardScope.parse(value)).isInstanceOf(AccessDeniedException.class);
        }
        assertThatThrownBy(() -> WhiteboardScope.parse(null)).isInstanceOf(AccessDeniedException.class);
    }
}
