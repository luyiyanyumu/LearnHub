package org.dyh.learnhub.ai;

import java.util.UUID;
import java.util.concurrent.Callable;

/** Groups the model calls made by one request or job, including its work on other threads. */
public final class ModelUsageRun implements AutoCloseable {
    public record Run(String id, String label) {}

    private static final ThreadLocal<Activity> ACTIVE = new ThreadLocal<>();
    private final Activity previous;

    // Generic HTTP requests take the name of their first model operation. Parallel workers share that choice.
    private static final class Activity {
        private Run run;

        private Activity(Run run) {
            this.run = run;
        }

        synchronized Run resolve(String fallback) {
            if (run == null) run = newRun(fallback);
            return run;
        }
    }

    private ModelUsageRun(Activity activity) {
        previous = ACTIVE.get();
        ACTIVE.set(activity);
    }

    private static Run newRun(String label) {
        return new Run(UUID.randomUUID().toString(), label == null || label.isBlank() ? "模型操作" : label);
    }

    public static ModelUsageRun start(String label) {
        return new ModelUsageRun(new Activity(label == null ? null : newRun(label)));
    }

    public static ModelUsageRun resume(UUID id, String label) {
        return new ModelUsageRun(new Activity(new Run(id.toString(), label)));
    }

    /** An explicitly requested maintenance run owns its calls. Automatic work can resume its own saved ID. */
    public static ModelUsageRun resumeUnlessActive(UUID id, String label) {
        Activity active = ACTIVE.get();
        return active == null ? resume(id, label) : new ModelUsageRun(active);
    }

    public static Run currentOrNew(String fallbackLabel) {
        Activity active = ACTIVE.get();
        return active == null ? newRun(fallbackLabel) : active.resolve(fallbackLabel);
    }

    public static Runnable wrap(String fallbackLabel, Runnable task) {
        Activity captured = new Activity(currentOrNew(fallbackLabel));
        return () -> {
            try (var scope = new ModelUsageRun(captured)) { task.run(); }
        };
    }

    public static <T> Callable<T> wrapCallable(String fallbackLabel, Callable<T> task) {
        Activity captured = new Activity(currentOrNew(fallbackLabel));
        return () -> {
            try (var scope = new ModelUsageRun(captured)) { return task.call(); }
        };
    }

    @Override
    public void close() {
        if (previous == null) ACTIVE.remove();
        else ACTIVE.set(previous);
    }
}
