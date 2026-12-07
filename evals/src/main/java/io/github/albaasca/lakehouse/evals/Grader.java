package io.github.albaasca.lakehouse.evals;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** Fixed grading criteria, no model as judge. Each grader returns pass/fail and a reason a person can read. */
public final class Grader {

    public record Grade(boolean pass, String detail) {
    }

    private static final Pattern NUMBER = Pattern.compile("-?\\d[\\d.,]*\\d|-?\\d");
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern BRAND = Pattern.compile("synth-[a-z]+");

    private Grader() {
    }

    public static Grade grade(Question q, String answer) {
        String text = answer == null ? "" : answer;
        return switch (q.type()) {
            case "number" -> number(q, text);
            case "set" -> set(q, text);
            case "ranking" -> ranking(q, text);
            case "diagnosis" -> diagnosis(q, text);
            default -> new Grade(false, "unknown question type: " + q.type());
        };
    }

    /** Every reading of every number in the text: "1.234,5" and "1,234.5" are 1234.5; "1,234" is both 1.234 and 1234. */
    static List<Double> numbers(String text) {
        List<Double> out = new ArrayList<>();
        Matcher m = NUMBER.matcher(text);
        while (m.find()) {
            String t = m.group();
            int dot = t.lastIndexOf('.');
            int comma = t.lastIndexOf(',');
            if (dot >= 0 && comma >= 0) {
                char decimal = dot > comma ? '.' : ',';
                String s = decimal == '.' ? t.replace(",", "") : t.replace(".", "").replace(',', '.');
                add(out, s);
            } else if (dot >= 0 || comma >= 0) {
                char sep = dot >= 0 ? '.' : ',';
                int count = (int) t.chars().filter(c -> c == sep).count();
                String thousands = t.replace(String.valueOf(sep), "");
                if (count > 1) {
                    add(out, thousands);
                } else {
                    add(out, t.replace(',', '.'));
                    if (t.length() - t.indexOf(sep) - 1 == 3) {
                        add(out, thousands);
                    }
                }
            } else {
                add(out, t);
            }
        }
        return out;
    }

    private static void add(List<Double> out, String s) {
        try {
            out.add(Double.parseDouble(s));
        } catch (NumberFormatException ignored) {
            // not a number after all
        }
    }

    private static boolean near(List<Double> found, double expected, double tolerance) {
        return found.stream().anyMatch(v -> Math.abs(v - expected) <= tolerance + 1e-9);
    }

    private static Grade number(Question q, String text) {
        double expected = q.expected().asDouble();
        if (near(numbers(text), expected, q.tolerance())) {
            return new Grade(true, "found " + expected);
        }
        return new Grade(false, "expected " + expected + " (±" + q.tolerance() + "), not in the answer");
    }

    private static Grade set(Question q, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        List<String> expected = new ArrayList<>();
        q.expected().forEach(n -> expected.add(n.asString()));
        List<String> missing = expected.stream().filter(e -> !lower.contains(e.toLowerCase(Locale.ROOT))).toList();
        Pattern shape = expected.isEmpty() ? null
                : DATE.matcher(expected.getFirst()).matches() ? DATE
                : BRAND.matcher(expected.getFirst()).matches() ? BRAND : null;
        TreeSet<String> extra = new TreeSet<>();
        if (shape != null) {
            Matcher m = shape.matcher(lower);
            while (m.find()) {
                if (!expected.contains(m.group())) {
                    extra.add(m.group());
                }
            }
        }
        if (missing.isEmpty() && extra.isEmpty()) {
            return new Grade(true, "same " + expected.size() + " elements");
        }
        return new Grade(false, "missing " + missing + ", extra " + extra);
    }

    private static Grade ranking(Question q, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        int n = q.expected().size();
        String[] keys = new String[n];
        int[] at = new int[n];
        for (int i = 0; i < n; i++) {
            keys[i] = q.expected().get(i).get(0).asString();
            at[i] = lower.indexOf(keys[i].toLowerCase(Locale.ROOT));
            if (at[i] < 0) {
                return new Grade(false, "missing " + keys[i]);
            }
            if (i > 0 && at[i] <= at[i - 1]) {
                return new Grade(false, "wrong order: " + keys[i] + " should come after " + keys[i - 1]);
            }
        }
        for (int i = 0; i < n; i++) {
            int end = i + 1 < n ? at[i + 1] : text.length();
            double value = q.expected().get(i).get(1).asDouble();
            // The key itself can contain digits (a date): look only after it.
            String segment = text.substring(at[i] + keys[i].length(), end);
            if (!near(numbers(segment), value, q.tolerance())) {
                return new Grade(false, "value for " + keys[i] + " should be " + value);
            }
        }
        return new Grade(true, "same " + n + " items, order and values");
    }

    /** Port of grade_diagnosis() in evals/truth/compute_eval_truth.py: change both together. */
    private static Grade diagnosis(Question q, String text) {
        String normal = norm(text);
        JsonNode e = q.expected();
        List<String> why = new ArrayList<>();
        for (JsonNode group : e.get("required")) {
            List<String> aliases = new ArrayList<>();
            group.forEach(a -> aliases.add(a.asString()));
            if (aliases.stream().noneMatch(a -> normal.contains(norm(a)))) {
                why.add("missing fact: " + String.join(" / ", aliases));
            }
        }
        for (JsonNode bad : e.get("forbidden")) {
            if (normal.contains(norm(bad.asString()))) {
                why.add("forbidden text: " + bad.asString());
            }
        }
        List<Double> found = diagnosisNumbers(text);
        for (JsonNode num : e.get("numbers")) {
            if (!near(found, num.get("value").asDouble(), num.get("tolerance").asDouble())) {
                why.add("number not found: " + num.get("label").asString() + " = " + num.get("value").asDouble());
            }
        }
        return why.isEmpty() ? new Grade(true, "all facts present") : new Grade(false, String.join("; ", why));
    }

    private static String norm(String text) {
        return text.toLowerCase(Locale.ROOT).replace("*", "").replaceAll("\\s+", " ").strip();
    }

    /** One reading per number, as numbers_in(): a single separator before three digits is thousands. */
    private static List<Double> diagnosisNumbers(String text) {
        List<Double> out = new ArrayList<>();
        Matcher m = NUMBER.matcher(text);
        while (m.find()) {
            String t = m.group();
            int dot = t.lastIndexOf('.');
            int comma = t.lastIndexOf(',');
            if (dot >= 0 && comma >= 0) {
                add(out, comma > dot ? t.replace(".", "").replace(',', '.') : t.replace(",", ""));
                continue;
            }
            char sep = dot >= 0 ? '.' : ',';
            int at = t.indexOf(sep);
            boolean thousands = at >= 0 && (at != t.lastIndexOf(sep) || t.length() - at - 1 == 3);
            add(out, thousands ? t.replace(String.valueOf(sep), "") : t.replace(',', '.'));
        }
        return out;
    }
}
