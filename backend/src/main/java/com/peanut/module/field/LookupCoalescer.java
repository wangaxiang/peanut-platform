package com.peanut.module.field;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

final class LookupCoalescer<K,V> {
    private final ConcurrentHashMap<K,CompletableFuture<V>> pending=new ConcurrentHashMap<>();

    V load(K key,Supplier<V> fetch) {
        var next=new CompletableFuture<V>();
        var existing=pending.putIfAbsent(key,next);
        if (existing!=null) {
            try {
                return existing.join();
            } catch (CompletionException failure) {
                if (failure.getCause() instanceof RuntimeException cause) throw cause;
                if (failure.getCause() instanceof Error cause) throw cause;
                throw failure;
            }
        }
        try {
            V result=fetch.get();
            next.complete(result);
            return result;
        } catch (RuntimeException | Error failure) {
            next.completeExceptionally(failure);
            throw failure;
        } finally {
            pending.remove(key,next);
        }
    }
}
