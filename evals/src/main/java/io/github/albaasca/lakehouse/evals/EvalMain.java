package io.github.albaasca.lakehouse.evals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code ./mk evals}: runs the questions through the agent ({@code docker compose run agent ask}).
 * Options: --scope subset|full (default subset), --model, --max-usd (default 0.50), --questions, --out.
 */
public final class EvalMain {

    static final int NO_KEY = 2;
    private static final int TOOL_LIMIT = 3;

    private static final Pattern COST = Pattern.compile("question used .*\\$([0-9.]+)");

    private EvalMain() {
    }

    /** The message when the chosen provider has no key (so no call is made), or null. */
    static String missingKey(Map<String, String> env) {
        String provider = env.getOrDefault("AGENT_PROVIDER", "google-genai");
        String var = switch (provider) {
            case "anthropic" -> "ANTHROPIC_API_KEY";
            case "openai" -> "AGENT_API_KEY";
            default -> "GEMINI_API_KEY";
        };
        String v = env.get(var);
        return v == null || v.isBlank()
                ? "No API key: provider " + provider + " needs " + var + ". Nothing was asked, nothing was spent." : null;
    }

    static List<Question> select(List<Question> all, String scope) {
        return "full".equals(scope) ? all : all.stream().filter(Question::inSubset).toList();
    }

    public static void main(String[] args) throws Exception {
        System.exit(run(args, System.getenv()));
    }

    static int run(String[] args, Map<String, String> env) throws Exception {
        Map<String, String> opt = new java.util.HashMap<>(Map.of("scope", "subset", "model", "", "max-usd", "0.50",
                "questions", "evals/questions", "out", "evals/results"));
        for (int i = 0; i + 1 < args.length; i += 2) {
            opt.put(args[i].replaceFirst("^--", ""), args[i + 1]);
        }
        String scope = opt.get("scope");
        if (!scope.equals("subset") && !scope.equals("full")) {
            System.err.println("EVAL_SCOPE must be subset or full, not " + scope);
            return NO_KEY;
        }
        String problem = missingKey(env);
        if (problem != null) {
            System.err.println(problem);
            return NO_KEY;
        }
        String model = opt.get("model").isBlank() ? env.getOrDefault("AGENT_MODEL", "") : opt.get("model");
        double maxUsd = Double.parseDouble(opt.get("max-usd"));
        List<Question> questions = select(Question.load(Path.of(opt.get("questions"))), scope);
        EvalRunner.Report report = EvalRunner.run(questions, EvalMain::askAgent, scope, model, maxUsd);
        Path out = Path.of(opt.get("out"));
        Files.createDirectories(out);
        Files.writeString(out.resolve("latest.json"),
                JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValueAsString(report));
        Files.writeString(out.resolve("latest.md"), report.markdown());
        System.out.println(report.markdown());
        return 0;
    }

    /** compose.yaml does not hand the prices to the agent, and without them every question costs $0. */
    static List<String> command(String question, Map<String, String> env) {
        List<String> cmd = new ArrayList<>(List.of("docker", "compose", "run", "--rm"));
        for (String var : List.of("AGENT_USD_PER_MILLION_INPUT", "AGENT_USD_PER_MILLION_OUTPUT")) {
            if (!env.getOrDefault(var, "").isBlank()) {
                cmd.addAll(List.of("-e", var));
            }
        }
        cmd.addAll(List.of("agent", "ask", question));
        return cmd;
    }

    /** Exit 0 is an answer and 3 (tool limit) a failed question; anything else is an error, not a wrong answer. */
    static EvalRunner.Reply reply(int exit, String stdout, String stderr) throws EvalRunner.NoAnswer {
        double usd = 0;
        Matcher m = COST.matcher(stderr);
        while (m.find()) {
            usd += Double.parseDouble(m.group(1));
        }
        if (exit != 0 && exit != TOOL_LIMIT) {
            String last = stderr.strip().lines().reduce((a, b) -> b).orElse("");
            throw new EvalRunner.NoAnswer("agent exit " + exit + ": " + last, usd);
        }
        return new EvalRunner.Reply(stdout, usd);
    }

    private static EvalRunner.Reply askAgent(String question) throws Exception {
        // stderr to a file: reading two pipes one after the other can block the child.
        Path err = Files.createTempFile("eval", ".err");
        try {
            Process p = new ProcessBuilder(command(question, System.getenv())).redirectError(err.toFile()).start();
            String stdout = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int exit = p.waitFor();
            return reply(exit, stdout, new String(Files.readAllBytes(err), StandardCharsets.UTF_8));
        } finally {
            Files.delete(err);
        }
    }
}
