package com.tomato.dispatch.dispatch;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Redis Streams-backed dispatch queue ({@code dispatch:ready}) using a consumer
 * group ({@code dispatch-workers}) for at-least-once delivery across instances.
 */
@Component
@ConditionalOnProperty(name = "app.dispatch.queue-type", havingValue = "redis", matchIfMissing = true)
public class RedisDispatchQueue implements DispatchQueue {

    public static final String STREAM_KEY = "dispatch:ready";
    public static final String CONSUMER_GROUP = "dispatch-workers";

    private static final Logger log = LoggerFactory.getLogger(RedisDispatchQueue.class);
    private static final String ORDER_ID_FIELD = "orderId";

    private final StringRedisTemplate redisTemplate;
    private final String consumerName = "worker-" + UUID.randomUUID();
    private final AtomicBoolean groupInitialized = new AtomicBoolean(false);

    public RedisDispatchQueue(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public void enqueue(UUID orderId) {
        redisTemplate.opsForStream().add(STREAM_KEY, Map.of(ORDER_ID_FIELD, orderId.toString()));
        ensureConsumerGroup();
    }

    @Override
    public List<DispatchMessage> poll(int maxCount) {
        if (!ensureConsumerGroup()) {
            return List.of();
        }
        try {
            return readBatch(maxCount);
        } catch (RuntimeException ex) {
            if (!isMissingGroup(ex)) {
                throw ex;
            }
            // Redis was flushed/restarted and lost the stream and consumer group.
            groupInitialized.set(false);
            if (!ensureConsumerGroup()) {
                return List.of();
            }
            return readBatch(maxCount);
        }
    }

    private List<DispatchMessage> readBatch(int maxCount) {
        StreamReadOptions options = StreamReadOptions.empty()
                .count(Math.max(1, maxCount))
                .block(Duration.ofMillis(200));

        @SuppressWarnings("unchecked")
        List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream().read(
                Consumer.from(CONSUMER_GROUP, consumerName),
                options,
                StreamOffset.create(STREAM_KEY, ReadOffset.lastConsumed()));
        if (records == null || records.isEmpty()) {
            return List.of();
        }

        List<DispatchMessage> messages = new ArrayList<>(records.size());
        for (MapRecord<String, Object, Object> record : records) {
            Object rawOrderId = record.getValue().get(ORDER_ID_FIELD);
            if (rawOrderId == null) {
                redisTemplate.opsForStream().acknowledge(STREAM_KEY, CONSUMER_GROUP, record.getId());
                continue;
            }
            try {
                messages.add(new DispatchMessage(record.getId().getValue(), UUID.fromString(rawOrderId.toString())));
            } catch (IllegalArgumentException ex) {
                log.warn("Dropping malformed dispatch message {} with orderId={}", record.getId(), rawOrderId);
                redisTemplate.opsForStream().acknowledge(STREAM_KEY, CONSUMER_GROUP, record.getId());
            }
        }
        return messages;
    }

    private boolean isMissingGroup(Throwable ex) {
        return hasMessage(ex, "NOGROUP", "no such key");
    }

    private boolean hasMessage(Throwable ex, String... needles) {
        Throwable current = ex;
        while (current != null) {
            String message = current.getMessage();
            if (message != null) {
                for (String needle : needles) {
                    if (message.contains(needle)) {
                        return true;
                    }
                }
            }
            current = current.getCause();
        }
        return false;
    }

    @Override
    public void acknowledge(DispatchMessage message) {
        redisTemplate.opsForStream().acknowledge(STREAM_KEY, CONSUMER_GROUP, message.id());
    }

    private boolean ensureConsumerGroup() {
        if (groupInitialized.get()) {
            return true;
        }
        synchronized (this) {
            if (groupInitialized.get()) {
                return true;
            }
            try {
                redisTemplate.opsForStream().createGroup(STREAM_KEY, ReadOffset.from("0-0"), CONSUMER_GROUP);
                groupInitialized.set(true);
                return true;
            } catch (RuntimeException ex) {
                // Spring Data Redis wraps Redis error replies in a generic
                // "Error in execution" exception, so inspect the whole cause chain.
                if (hasMessage(ex, "BUSYGROUP")) {
                    groupInitialized.set(true);
                    return true;
                }
                if (hasMessage(ex, "requires the key to exist", "no such key")) {
                    return false;
                }
                throw ex;
            }
        }
    }
}
