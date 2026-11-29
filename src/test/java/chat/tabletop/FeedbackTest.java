package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class FeedbackTest {
    @Test
    void csvEscapesMultilineTextAndQuotes() {
        assertEquals("\"中文,\"\"引号\"\"\n下一行\"", Feedback.csvText("中文,\"引号\"\n下一行"));
        assertEquals("\"\"", Feedback.csvText(null));
    }

    @Test
    void csvNeutralizesSpreadsheetFormulaPrefixes() {
        for (String value : new String[] {"=1+1", "+1+1", "-1+1", "@SUM(A1)", "＋1", "\u00a0=1", "\uFEFF=1",
                "\ttext", "\rtext", "\ntext"}) {
            assertEquals("\"'" + value + "\"", Feedback.csvText(value));
        }
        assertEquals("\"普通=文本\"", Feedback.csvText("普通=文本"));
    }
}
