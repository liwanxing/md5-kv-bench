package dev.md5kv.util;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public final class DiskMeter implements AutoCloseable {
    private final Path root;
    private final long intervalMillis;
    private final AtomicLong peakBytes = new AtomicLong();
    private ScheduledExecutorService executor;

    public DiskMeter(Path root, long intervalMillis) {
        this.root = root;
        this.intervalMillis = intervalMillis;
    }

    public void start() {
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "disk-meter");
            thread.setDaemon(true);
            return thread;
        };
        executor = Executors.newSingleThreadScheduledExecutor(factory);
        executor.scheduleWithFixedDelay(this::sampleQuietly, 0, intervalMillis, TimeUnit.MILLISECONDS);
    }

    public void sampleNow() throws IOException {
        peakBytes.accumulateAndGet(DiskUsage.measure(root).totalBytes(), Math::max);
    }

    public long peakBytes() {
        return peakBytes.get();
    }

    private void sampleQuietly() {
        try {
            sampleNow();
        } catch (IOException e) {
            System.err.println("磁盘采样失败: " + e.getMessage());
        }
    }

    @Override
    public void close() throws IOException {
        if (executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(Math.max(intervalMillis * 2, 2000), TimeUnit.MILLISECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                executor.shutdownNow();
            }
        }
        sampleNow();
    }
}
