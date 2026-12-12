package com.peanut.common;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.springframework.http.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

public class SseStreams {
    private final ThreadPoolExecutor answers = new ThreadPoolExecutor(4,4,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(8));
    private final java.util.concurrent.ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor();

    public void close() {
        answers.shutdownNow();
        heartbeats.shutdownNow();
    }

    public ResponseEntity<SseEmitter> open(Consumer<BiConsumer<String,Object>> run) {
        var emitter = new SseEmitter(600_000L);
        var live = new java.util.concurrent.atomic.AtomicBoolean(true);
        var task = new FutureTask<Void>(() -> {
            try {
                run.accept((event,data) -> {
                    if (!live.get()) throw new java.util.concurrent.CancellationException();
                    send(emitter,event,data);
                });
                emitter.complete();
            } catch (java.util.concurrent.CancellationException | java.io.UncheckedIOException disconnected) {
                emitter.complete();
            } catch (RuntimeException failure) {
                try {
                    if (live.get()) send(emitter,"error",Map.of("message",failure instanceof ResponseStatusException ex
                            && ex.getReason()!=null ? ex.getReason() : "问答流中断，请稍后重试"));
                } finally {
                    emitter.complete();
                }
            }
            return null;
        });
        var heartbeat = heartbeats.scheduleAtFixedRate(() -> {
            try {
                if (live.get()) emitter.send(SseEmitter.event().comment("heartbeat"));
            } catch (IOException | IllegalStateException disconnected) {
                live.set(false);
                task.cancel(true);
                emitter.complete();
            }
        },8,8,TimeUnit.SECONDS);
        Runnable stop = () -> {
            live.set(false);
            heartbeat.cancel(false);
            task.cancel(true);
            answers.remove(task);
        };
        emitter.onCompletion(stop);
        emitter.onTimeout(stop);
        emitter.onError(error -> stop.run());
        try {
            answers.execute(task);
        } catch (RejectedExecutionException busy) {
            stop.run();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"问答服务正在忙，请稍后重试");
        }
        return ResponseEntity.ok().header("Cache-Control","no-cache")
                .header("X-Accel-Buffering","no").body(emitter);
    }

    private static void send(SseEmitter emitter,String event,Object data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(data,MediaType.APPLICATION_JSON));
        } catch (IOException disconnected) {
            throw new java.io.UncheckedIOException(disconnected);
        }
    }

}
