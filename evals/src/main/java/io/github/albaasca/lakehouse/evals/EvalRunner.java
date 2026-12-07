package io.github.albaasca.lakehouse.evals;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Asks each question, grades the answer and stops asking when the budget is spent. */
public final class EvalRunner {

    /** The agent behind one call: the answer and what it cost in USD. */
    public record Reply(String text, double usd) {
    }

    /** The agent gave no answer to grade (quota, timeout, crash), but may have spent money. */
    public static final class NoAnswer extends Exception {
        private final double usd;

        public NoAnswer(String message, double usd) {
            super(message);
            this.usd = usd;
        }
    }

    @FunctionalInterface
    public interface Asker {
        Reply ask(String question) throws Exception;
    }

    public enum Status { PASS, FAIL, ERROR, SKIPPED }

    public record Result(String id, String type, Status status, String detail, double usd, String answer) {
    }

    public record Report(String scope, String model, double maxUsd, double spentUsd, List<Result> results) {
        public long count(Status s) {
            return results.stream().filter(r -> r.status() == s).count();
        }

        /** Questions that count for the score: an error (quota, crash) is reported apart, not as a failure. */
        public long graded() {
            return results.size() - count(Status.ERROR);
        }

        /** Passed over graded questions: the ones skipped for budget count as not passed. */
        public double score() {
            return graded() == 0 ? 0 : (double) count(Status.PASS) / graded();
        }

        public String markdown() {
            StringBuilder sb = new StringBuilder();
            sb.append("# Evals (").append(scope).append(", model ").append(model.isBlank() ? "default" : model)
                    .append(")\n\n");
            sb.append(String.format(Locale.ROOT, "Score: **%d/%d** (%.0f%%) · pass %d · fail %d · error %d · skipped %d"
                            + " · cost $%.4f of $%.2f%n%n", count(Status.PASS), graded(), score() * 100,
                    count(Status.PASS), count(Status.FAIL), count(Status.ERROR), count(Status.SKIPPED), spentUsd,
                    maxUsd));
            if (spentUsd == 0 && results.stream().anyMatch(r -> r.status() != Status.SKIPPED)) {
                sb.append("> Cost is $0: set AGENT_USD_PER_MILLION_INPUT/OUTPUT or the budget cannot stop the run.\n\n");
            }
            sb.append("| Id | Type | Result | Detail | USD |\n|---|---|---|---|---|\n");
            for (Result r : results) {
                sb.append(String.format(Locale.ROOT, "| %s | %s | %s | %s | %.4f |%n", r.id(), r.type(), r.status(),
                        r.detail().replace("|", "/"), r.usd()));
            }
            return sb.toString();
        }
    }

    private EvalRunner() {
    }

    /** @param maxUsd stop before the next question once this much is spent; 0 is no limit */
    public static Report run(List<Question> questions, Asker asker, String scope, String model, double maxUsd) {
        List<Result> results = new ArrayList<>();
        double spent = 0;
        for (Question q : questions) {
            if (maxUsd > 0 && spent >= maxUsd) {
                results.add(new Result(q.id(), q.type(), Status.SKIPPED, "budget of $" + maxUsd + " reached", 0, ""));
                continue;
            }
            try {
                Reply reply = asker.ask(q.text());
                spent += reply.usd();
                Grader.Grade g = Grader.grade(q, reply.text());
                results.add(new Result(q.id(), q.type(), g.pass() ? Status.PASS : Status.FAIL, g.detail(), reply.usd(),
                        reply.text()));
            } catch (NoAnswer e) {
                spent += e.usd;
                results.add(new Result(q.id(), q.type(), Status.ERROR, e.getMessage(), e.usd, ""));
            } catch (Exception e) {
                results.add(new Result(q.id(), q.type(), Status.ERROR, String.valueOf(e.getMessage()), 0, ""));
            }
        }
        return new Report(scope, model, maxUsd, spent, results);
    }
}
