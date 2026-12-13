package io.knowledgebot;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class QuestionContextTest {
    @Test
    void inheritsTheMostRecentExplicitCodeAcrossTwoPreviousQuestions() {
        var earlier = List.of("P1 故障如何处理？", "P2 确认后怎么处理？");
        var context = QuestionContext.from("那多久确认？", earlier);
        assertThat(context.requiredCodes()).containsExactly("p2");
        assertThat(context.retrievalText()).startsWith("那多久确认？").contains("P2").doesNotContain("P1");
        assertThat(context.previousQuestions()).isEqualTo(earlier);
    }

    @Test
    void anExplicitCurrentCodeTakesPrecedenceOverEarlierOnes() {
        var context = QuestionContext.from("那 P2 呢？", List.of("P1 故障需要在多久内确认？"));
        assertThat(context.requiredCodes()).containsExactly("p2");
        assertThat(context.retrievalText()).contains("多", "确认？", "P2").doesNotContain("P1");
    }

    @Test
    void widthVariantsUseTheSameReferenceAndKeepTheOriginalContextText() {
        var earlier = List.of("Ｐ１ 故障如何处理？", "ＥＲＲ－３０２ 的确认步骤？");
        var context = QuestionContext.from("那 err-302 的时限？", earlier);
        assertThat(context.requiredCodes()).containsExactly("err-302");
        assertThat(context.retrievalText()).contains("ＥＲＲ－３０２", "确认步骤？").doesNotContain("Ｐ１");
        assertThat(context.previousQuestions()).isEqualTo(earlier);
    }
}
