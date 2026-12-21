package com.tomato.dispatch.dispatch;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * In-memory dispatch queue used when {@code app.dispatch.queue-type=memory}
 * (e.g. MockMvc and race tests running without Redis).
 */
@Component
@ConditionalOnProperty(name = "app.dispatch.queue-type", havingValue = "memory")
public class InMemoryDispatchQueue implements DispatchQueue {

    private final LinkedBlockingQueue<DispatchMessage> queue = new LinkedBlockingQueue<>();

    @Override
    public void enqueue(UUID orderId) {
        queue.offer(new DispatchMessage(UUID.randomUUID().toString(), orderId));
    }

    @Override
    public List<DispatchMessage> poll(int maxCount) {
        if (maxCount <= 0) {
            return List.of();
        }
        List<DispatchMessage> batch = new ArrayList<>(maxCount);
        try {
            DispatchMessage first = queue.poll(50, TimeUnit.MILLISECONDS);
            if (first == null) {
                return List.of();
            }
            batch.add(first);
            queue.drainTo(batch, maxCount - 1);
            return batch;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return batch;
        }
    }

    @Override
    public void acknowledge(DispatchMessage message) {
        // Removed on poll in the in-memory queue.
    }

    public int size() {
        return queue.size();
    }

    public void clear() {
        queue.clear();
    }
}
