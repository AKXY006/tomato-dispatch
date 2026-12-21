package com.tomato.dispatch.dispatch;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import com.tomato.dispatch.config.AppProperties;

/**
 * Background consumer threads draining {@link DispatchQueue}. Dispatch work
 * never executes on an HTTP request thread.
 */
@Component
@ConditionalOnProperty(name = "app.dispatch.worker-enabled", havingValue = "true", matchIfMissing = true)
public class DispatchWorker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private final DispatchQueue dispatchQueue;
    private final DispatchService dispatchService;
    private final int workerThreads;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ExecutorService executor;

    public DispatchWorker(DispatchQueue dispatchQueue, DispatchService dispatchService, AppProperties properties) {
        this.dispatchQueue = dispatchQueue;
        this.dispatchService = dispatchService;
        this.workerThreads = Math.max(1, properties.dispatch().workerThreads());
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        executor = Executors.newFixedThreadPool(workerThreads, runnable -> {
            Thread thread = new Thread(runnable);
            thread.setName("dispatch-worker-" + thread.threadId());
            thread.setDaemon(true);
            return thread;
        });
        for (int i = 0; i < workerThreads; i++) {
            executor.submit(this::runLoop);
        }
        log.info("Started {} async dispatch worker thread(s)", workerThreads);
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (executor != null) {
            executor.shutdownNow();
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        log.info("Stopped dispatch worker");
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private void runLoop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                List<DispatchMessage> batch = dispatchQueue.poll(10);
                for (DispatchMessage message : batch) {
                    try {
                        dispatchService.tryDispatch(message.orderId());
                    } finally {
                        dispatchQueue.acknowledge(message);
                    }
                }
            } catch (RuntimeException ex) {
                if (running.get()) {
                    log.warn("Dispatch worker iteration failed: {}", ex.getMessage());
                    sleepQuietly(250);
                }
            }
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
