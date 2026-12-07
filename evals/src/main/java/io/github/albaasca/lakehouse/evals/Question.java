package io.github.albaasca.lakehouse.evals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** One exam question. The files in evals/questions are JSON with a .yaml extension. */
public record Question(String id, String type, String text, JsonNode expected, double tolerance, boolean inSubset) {

    public static List<Question> load(Path dir) throws IOException {
        JsonMapper mapper = JsonMapper.builder().build();
        List<Question> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".yaml")).sorted().toList()) {
                for (JsonNode n : mapper.readTree(Files.readString(f))) {
                    out.add(new Question(n.get("id").asString(), n.get("type").asString(), n.get("question").asString(),
                            n.get("expected"), n.has("tolerance") ? n.get("tolerance").asDouble() : 0,
                            n.path("in_subset").asBoolean(false)));
                }
            }
        }
        out.sort(Comparator.comparing(Question::id));
        return out;
    }
}
