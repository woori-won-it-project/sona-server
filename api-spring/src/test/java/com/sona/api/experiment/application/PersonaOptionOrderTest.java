package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.sona.api.persona.ai.PersonaAi.OptionView;
import com.sona.api.persona.ai.PersonaAi.QuestionWithOptions;
import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.Test;

class PersonaOptionOrderTest {
    @Test
    void 제시_순서만_바뀌며_같은_사람은_같은_보기를_본다() {
        var options = List.of(new OptionView("A", "10%"), new OptionView("B", "50%"), new OptionView("C", "20%"));
        var questions = List.of(new QuestionWithOptions(41, "지급률은?", options));
        var first = new HashSet<String>();
        for (long id = 1; id <= 81; id++) {
            var presented = ExperimentRunner.orderedForPersona(id, questions);
            assertThat(presented).isEqualTo(ExperimentRunner.orderedForPersona(id, questions));
            var ordered = presented.getFirst().options();
            assertThat(ordered).containsExactlyInAnyOrderElementsOf(options);
            first.add(ordered.getFirst().key());
        }
        assertThat(first).containsExactlyInAnyOrder("A", "B", "C");
        assertThat(questions.getFirst().options()).containsExactlyElementsOf(options);
    }
}
