package org.dyh.learnhub.ai;

/** Attributes synchronous model requests to the operation running on their worker thread. */
public final class ModelUsageContext implements AutoCloseable {
    private record Attribution(String operation, String profile) {}

    private static final ThreadLocal<Attribution> ACTIVE = new ThreadLocal<>();
    private final Attribution previous;

    private ModelUsageContext(String operation, String profile) {
        previous = ACTIVE.get();
        ACTIVE.set(new Attribution(operation, profile));
    }

    public static ModelUsageContext open(String operation) {
        return open(operation, null);
    }

    public static ModelUsageContext open(String operation, String profile) {
        return new ModelUsageContext(operation, profile);
    }

    public static String currentOperation(String fallback) {
        Attribution active = ACTIVE.get();
        return active == null || active.operation() == null || active.operation().isBlank()
                ? fallback : active.operation();
    }

    public static String currentProfile() {
        Attribution active = ACTIVE.get();
        return active == null ? null : active.profile();
    }

    @FunctionalInterface
    public interface ModelCall<T, E extends Exception> {
        T invoke() throws E;
    }

    public static <T, E extends Exception> T call(String operation, String profile, ModelCall<T, E> call) throws E {
        try (var usage = open(operation, profile)) {
            return call.invoke();
        }
    }

    @Override
    public void close() {
        if (previous == null) ACTIVE.remove();
        else ACTIVE.set(previous);
    }
}
