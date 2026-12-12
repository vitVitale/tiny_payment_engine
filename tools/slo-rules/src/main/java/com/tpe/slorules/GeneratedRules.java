package com.tpe.slorules;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Keeps {@code deploy/observability/rules/generated/} in step with {@code deploy/slo/} (specs/26-observability.md §8.1):
 * {@code <service>.yml} → {@code <service>.rules.yml}. Run by the build's drift test, and from the command line:
 * {@code java -cp ... com.tpe.slorules.GeneratedRules deploy/slo deploy/observability/rules/generated}.
 */
public final class GeneratedRules {

    static final String SLO_SUFFIX = ".yml";
    static final String RULES_SUFFIX = ".rules.yml";

    private GeneratedRules() {}

    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            System.err.println("usage: GeneratedRules <slo dir> <generated rules dir>");
            System.exit(2);
        }
        List<String> changed = sync(Path.of(args[0]), Path.of(args[1]));
        changed.forEach(name -> System.out.println("updated " + name));
    }

    /**
     * Writes the rules of every SLO file whose output is missing or differs, deletes output without an SLO file, and
     * returns the names of the output files it changed, sorted; empty when everything was up to date.
     */
    public static List<String> sync(Path sloDir, Path outDir) throws IOException {
        Map<String, String> expected = new TreeMap<>();
        try (Stream<Path> files = Files.list(sloDir)) {
            for (Path file : files.filter(f -> f.getFileName().toString().endsWith(SLO_SUFFIX)).sorted().toList()) {
                String name = file.getFileName().toString();
                String service = name.substring(0, name.length() - SLO_SUFFIX.length());
                SloFile slo = SloFileParser.parse(read(file));
                if (!slo.service().equals(service)) {
                    throw new SloFileException(name + " declares service " + slo.service()
                            + "; an SLO file is named <service>.yml");
                }
                expected.put(service + RULES_SUFFIX, RuleWriter.write(slo));
            }
        }
        Files.createDirectories(outDir);
        List<String> changed = new ArrayList<>();
        try (Stream<Path> files = Files.list(outDir)) {
            for (Path file : files.filter(f -> f.getFileName().toString().endsWith(RULES_SUFFIX)).toList()) {
                if (!expected.containsKey(file.getFileName().toString())) {
                    Files.delete(file);
                    changed.add(file.getFileName().toString());
                }
            }
        }
        for (Map.Entry<String, String> rules : expected.entrySet()) {
            Path file = outDir.resolve(rules.getKey());
            if (!Files.exists(file) || !read(file).equals(rules.getValue())) {
                Files.writeString(file, rules.getValue(), StandardCharsets.UTF_8);
                changed.add(rules.getKey());
            }
        }
        return changed.stream().sorted().toList();
    }

    /** LF on every OS: a Windows checkout may turn the committed LF into CRLF (core.autocrlf), which is no change. */
    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
