package io.github.albaasca.lakehouse.evals;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class EvalRunnerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static Question q(String id, String type, String expected, double tol) {
        return new Question(id, type, "q " + id, JSON.readTree(expected), tol, true);
    }

    @Test
    void numberAcceptsBothDecimalFormatsWithinTolerance() {
        Question n = q("N", "number", "46491.86", 0.01);
        assertThat(Grader.grade(n, "Ingresos: 46.491,86 USD").pass()).isTrue();
        assertThat(Grader.grade(n, "Revenue was 46,491.86").pass()).isTrue();
        assertThat(Grader.grade(n, "Revenue was 46,500").pass()).isFalse();
        assertThat(Grader.grade(q("P", "number", "0.038289", 1e-6), "about 0,038289").pass()).isTrue();
    }

    @Test
    void setNeedsSameElements() {
        Question s = q("S", "set", "[\"2024-03-01\",\"2024-03-10\"]", 0);
        assertThat(Grader.grade(s, "10 y 1: 2024-03-10, 2024-03-01").pass()).isTrue();
        assertThat(Grader.grade(s, "2024-03-01").pass()).isFalse();
        assertThat(Grader.grade(s, "2024-03-01, 2024-03-10, 2024-03-12").detail()).contains("2024-03-12");
    }

    @Test
    void rankingNeedsOrderAndValues() {
        Question r = q("R", "ranking", "[[\"synth-a\",100.5],[\"synth-b\",50]]", 0.01);
        assertThat(Grader.grade(r, "1. synth-a: 100.50\n2. synth-b: 50").pass()).isTrue();
        assertThat(Grader.grade(r, "1. synth-b: 50\n2. synth-a: 100.50").pass()).isFalse();
        assertThat(Grader.grade(r, "1. synth-a: 90\n2. synth-b: 50").pass()).isFalse();
    }

    @Test
    void diagnosisChecksFactsForbiddenAndNumbers() {
        Question d = q("D", "diagnosis", "{\"required\":[[\"2024-03-10\",\"10 de marzo\"]],"
                + "\"forbidden\":[\"no hay ninguna caída\"],\"numbers\":[{\"label\":\"n\",\"value\":3,\"tolerance\":0}]}", 0);
        assertThat(Grader.grade(d, "El 10 de marzo hubo 3 compras").pass()).isTrue();
        assertThat(Grader.grade(d, "El 10 de marzo hubo 4 compras").pass()).isFalse();
        assertThat(Grader.grade(d, "El 11 de marzo hubo 3").pass()).isFalse();
        assertThat(Grader.grade(d, "10 de marzo, 3. No hay ninguna caída").pass()).isFalse();
    }

    @Test
    void scoreAndDetailWithASimulatedModel() {
        List<Question> qs = List.of(q("A", "number", "1", 0), q("B", "number", "2", 0), q("C", "number", "3", 0));
        EvalRunner.Report report = EvalRunner.run(qs, text -> new EvalRunner.Reply(
                text.equals("q B") ? "wrong 9" : text.substring(2).equals("A") ? "1" : "3", 0.1), "subset", "fake", 0);
        assertThat(report.results()).extracting(EvalRunner.Result::status)
                .containsExactly(EvalRunner.Status.PASS, EvalRunner.Status.FAIL, EvalRunner.Status.PASS);
        assertThat(report.score()).isEqualTo(2.0 / 3);
        assertThat(report.spentUsd()).isCloseTo(0.3, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(report.markdown()).contains("Score: **2/3**").contains("| B | number | FAIL |");
    }

    @Test
    void stopsAskingWhenBudgetIsReached() {
        List<Question> qs = List.of(q("A", "number", "1", 0), q("B", "number", "1", 0), q("C", "number", "1", 0));
        int[] calls = {0};
        EvalRunner.Report report = EvalRunner.run(qs, text -> {
            calls[0]++;
            return new EvalRunner.Reply("1", 0.4);
        }, "subset", "", 0.5);
        assertThat(calls[0]).isEqualTo(2);
        assertThat(report.results().get(2).status()).isEqualTo(EvalRunner.Status.SKIPPED);
    }

    @Test
    void anAskerErrorIsRecordedNotFatal() {
        EvalRunner.Report report = EvalRunner.run(List.of(q("A", "number", "1", 0)), text -> {
            throw new IllegalStateException("boom");
        }, "subset", "", 0);
        assertThat(report.results().getFirst().status()).isEqualTo(EvalRunner.Status.ERROR);
    }

    @Test
    void withoutKeyNothingIsAsked(@TempDir Path out) throws Exception {
        assertThat(EvalMain.missingKey(Map.of())).contains("GEMINI_API_KEY");
        assertThat(EvalMain.missingKey(Map.of("AGENT_PROVIDER", "anthropic"))).contains("ANTHROPIC_API_KEY");
        assertThat(EvalMain.missingKey(Map.of("GEMINI_API_KEY", "x"))).isNull();
        int code = EvalMain.run(new String[] {"--out", out.toString()}, Map.of());
        assertThat(code).isEqualTo(EvalMain.NO_KEY);
        assertThat(Files.exists(out.resolve("latest.json"))).isFalse();
    }

    @Test
    void realQuestionFilesLoadAndSubsetIsSmaller() throws Exception {
        Path dir = Path.of("..", "evals", "questions");
        if (!Files.isDirectory(dir)) {
            dir = Path.of("questions");
        }
        List<Question> all = Question.load(dir);
        List<Question> subset = EvalMain.select(all, "subset");
        assertThat(subset).isNotEmpty().hasSizeLessThan(all.size());
        assertThat(all).hasSize(30).filteredOn(x -> x.type().equals("diagnosis")).hasSize(12);
    }

    /** Verdicts as grade_diagnosis() gives them. */
    @Test
    void diagnosisReadsTextAndNumbersLikeThePythonGrader() {
        Question d = q("D", "diagnosis", "{\"required\":[[\"10 de marzo\"]],\"forbidden\":[],"
                + "\"numbers\":[{\"label\":\"n\",\"value\":3,\"tolerance\":0}]}", 0);
        assertThat(Grader.grade(d, "El **10 de\nmarzo**: 3.").pass()).isTrue();
        assertThat(Grader.grade(d, "El 10 de marzo: 3,000 compras").pass()).isFalse();
    }

    @Test
    void quotaIsAnErrorApartAndItsCostCounts() throws Exception {
        String log = "[usage] question used 9 tokens (5 input, 4 output) in 1 model calls, $0.200000\nquota";
        assertThat(EvalMain.reply(3, "", log).usd()).isEqualTo(0.2);
        EvalRunner.Report report = EvalRunner.run(List.of(q("A", "number", "1", 0), q("B", "number", "1", 0)),
                text -> text.equals("q A") ? EvalMain.reply(0, "1", "") : EvalMain.reply(4, "", log), "subset", "", 0);
        assertThat(report.count(EvalRunner.Status.ERROR)).isEqualTo(1);
        assertThat(report.spentUsd()).isEqualTo(0.2);
        assertThat(report.markdown()).contains("Score: **1/1**");
    }

    @Test
    void pricesReachTheAgentOnlyWhenSet() {
        assertThat(EvalMain.command("x", Map.of())).doesNotContain("-e");
        assertThat(EvalMain.command("x", Map.of("AGENT_USD_PER_MILLION_INPUT", "1")))
                .containsSubsequence("-e", "AGENT_USD_PER_MILLION_INPUT", "agent", "ask", "x");
    }
}
