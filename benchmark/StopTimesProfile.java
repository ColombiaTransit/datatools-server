import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

/** Reports samples recorded on the import thread during stop_times preparation. */
class StopTimesProfile {
    private static class Samples {
        long total;
        long withStack;
        final Map<String, Long> leaf = new HashMap<>();
        final Map<String, Long> inclusive = new HashMap<>();

        void add(RecordedEvent event, long weight) {
            total += weight;
            if (event.getStackTrace() == null || event.getStackTrace().getFrames().isEmpty()) return;
            var frames = event.getStackTrace().getFrames();
            withStack += weight;
            leaf.merge(method(frames.getFirst()), weight, Long::sum);
            Set<String> seen = new HashSet<>();
            for (RecordedFrame frame : frames) {
                String name = method(frame);
                if (seen.add(name)) inclusive.merge(name, weight, Long::sum);
            }
        }

        void report(String title, double scale, String unit) {
            System.out.printf("%n### %s%n%nTotal %.2f %s. Stacks cover %.1f%% of the total.%n",
                    title, total / scale, unit, total == 0 ? 0 : 100.0 * withStack / total);
            table("Leaf methods", leaf, scale, unit);
            table("Inclusive methods", inclusive, scale, unit);
        }

        void table(String heading, Map<String, Long> data, double scale, String unit) {
            if (data.isEmpty()) return;
            var entries = new ArrayList<>(data.entrySet());
            entries.sort(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder())
                    .thenComparing(Map.Entry.comparingByKey()));
            System.out.printf("%n| %s | %s | Share |%n| --- | ---: | ---: |%n", heading, unit);
            for (var entry : entries.subList(0, Math.min(12, entries.size()))) {
                System.out.printf("| `%s` | %.2f | %.1f%% |%n",
                        entry.getKey(), entry.getValue() / scale, 100.0 * entry.getValue() / total);
            }
        }
    }

    private static String method(RecordedFrame frame) {
        var method = frame.getMethod();
        return method.getType().getName() + "." + method.getName();
    }

    public static void main(String[] args) throws Exception {
        Path path = Path.of(args[0]);
        Instant start = Instant.parse(args[1]);
        Instant end = Instant.parse(args[2]);
        String thread = args[3];
        Samples java = new Samples();
        Samples nativeCode = new Samples();
        Samples allocation = new Samples();
        long pauseNanos = 0;
        int pauses = 0;
        try (RecordingFile recording = new RecordingFile(path)) {
            while (recording.hasMoreEvents()) {
                RecordedEvent event = recording.readEvent();
                Instant time = event.getStartTime();
                String type = event.getEventType().getName();
                if (type.equals("jdk.GCPhasePause")) {
                    Instant overlapStart = time.isBefore(start) ? start : time;
                    Instant overlapEnd = event.getEndTime().isAfter(end) ? end : event.getEndTime();
                    if (overlapStart.isBefore(overlapEnd)) {
                        pauseNanos += Duration.between(overlapStart, overlapEnd).toNanos();
                        pauses++;
                    }
                    continue;
                }
                if (time.isBefore(start) || !time.isBefore(end)) continue;
                String threadField;
                switch (type) {
                    case "jdk.ExecutionSample", "jdk.NativeMethodSample" -> threadField = "sampledThread";
                    case "jdk.ObjectAllocationSample" -> threadField = "eventThread";
                    default -> { continue; }
                }
                RecordedThread sampled = event.getThread(threadField);
                if (sampled == null || !thread.equals(sampled.getJavaName())) continue;
                switch (type) {
                    case "jdk.ExecutionSample" -> java.add(event, 1);
                    case "jdk.NativeMethodSample" -> nativeCode.add(event, 1);
                    case "jdk.ObjectAllocationSample" -> allocation.add(event, event.getLong("weight"));
                }
            }
        }
        if (java.total == 0 || allocation.total == 0) {
            throw new IllegalStateException("Recording lacks execution or allocation samples for " + thread);
        }
        System.out.printf("## JFR profile for stop_times preparation%n%n");
        System.out.printf("Import thread `%s`, %s to %s (%.3f s).%n%n", thread, start, end,
                Duration.between(start, end).toNanos() / 1e9);
        System.out.printf("JVM-wide GC pauses in this window were %.3f ms across %d pauses.%n%n",
                pauseNanos / 1e6, pauses);
        System.out.println("Execution and native samples have different sampling periods. Allocation weight estimates bytes allocated. Inclusive shares overlap.");
        java.report("Java execution", 1, "Samples");
        nativeCode.report("Native execution", 1, "Samples");
        allocation.report("Sampled allocations", 1048576, "Estimated MiB");
    }
}
