package com.tomato.dispatch.dispatch;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

class RedisDispatchQueueTest {

    private StringRedisTemplate redisTemplate;
    private StreamOperations<String, Object, Object> streamOps;
    private RedisDispatchQueue queue;

    @SuppressWarnings({ "unchecked", "rawtypes" })
    @BeforeEach
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        streamOps = mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOps);
        queue = new RedisDispatchQueue(redisTemplate);
    }

    @Test
    @SuppressWarnings("unchecked")
    void pollRecreatesConsumerGroupAfterRedisFlushOrRestart() {
        when(streamOps.createGroup(
                eq(RedisDispatchQueue.STREAM_KEY),
                any(ReadOffset.class),
                eq(RedisDispatchQueue.CONSUMER_GROUP)))
                .thenReturn("OK");
        when(streamOps.read(
                any(Consumer.class),
                any(StreamReadOptions.class),
                any(StreamOffset.class)))
                .thenThrow(new RuntimeException(
                        "NOGROUP No such key 'dispatch:ready' or consumer group 'dispatch-workers'"))
                .thenReturn(List.of());

        List<DispatchMessage> messages = queue.poll(10);

        assertTrue(messages.isEmpty());
        verify(streamOps, times(2)).createGroup(
                eq(RedisDispatchQueue.STREAM_KEY),
                any(ReadOffset.class),
                eq(RedisDispatchQueue.CONSUMER_GROUP));

        // The rebuilt group is cached again, so a subsequent poll does not recreate it.
        assertTrue(queue.poll(10).isEmpty());
        verify(streamOps, times(2)).createGroup(
                eq(RedisDispatchQueue.STREAM_KEY),
                any(ReadOffset.class),
                eq(RedisDispatchQueue.CONSUMER_GROUP));
    }

    @Test
    @SuppressWarnings("unchecked")
    void pollReusesExistingConsumerGroupWhenBusyGroupIsWrappedInCause() {
        when(streamOps.createGroup(
                eq(RedisDispatchQueue.STREAM_KEY),
                any(ReadOffset.class),
                eq(RedisDispatchQueue.CONSUMER_GROUP)))
                .thenThrow(new RuntimeException(
                        "Error in execution",
                        new RuntimeException("BUSYGROUP Consumer Group name already exists")));
        when(streamOps.read(
                any(Consumer.class),
                any(StreamReadOptions.class),
                any(StreamOffset.class)))
                .thenReturn(List.of());

        assertTrue(queue.poll(10).isEmpty());

        verify(streamOps, times(1)).read(
                any(Consumer.class),
                any(StreamReadOptions.class),
                any(StreamOffset.class));
        assertTrue(queue.poll(10).isEmpty());
        verify(streamOps, times(1)).createGroup(
                eq(RedisDispatchQueue.STREAM_KEY),
                any(ReadOffset.class),
                eq(RedisDispatchQueue.CONSUMER_GROUP));
    }
}
