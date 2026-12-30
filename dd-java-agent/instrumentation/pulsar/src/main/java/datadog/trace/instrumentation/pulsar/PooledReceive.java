package datadog.trace.instrumentation.pulsar;

import datadog.trace.bootstrap.instrumentation.java.concurrent.SkipCompletableFutureContextCapture;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/** Observe pooled messages before exposing them to the caller. The SDK owns completion races. */
final class PooledReceive<T> extends CompletableFuture<T>
    implements BiConsumer<T, Throwable>, SkipCompletableFutureContextCapture {
  private final CompletableFuture<T> source;
  private final ConsumerData consumer;

  PooledReceive(CompletableFuture<T> source, ConsumerData consumer) {
    this.source = source;
    this.consumer = consumer;
  }

  @Override
  public void accept(T result, Throwable failure) {
    if (failure != null) {
      super.completeExceptionally(failure);
      return;
    }
    try {
      consumer.accept(result, null);
    } finally {
      super.complete(result);
    }
  }

  @Override
  public void obtrudeException(Throwable failure) {
    source.obtrudeException(failure);
    super.obtrudeException(failure);
  }

  @Override
  public void obtrudeValue(T value) {
    source.obtrudeValue(value);
    super.obtrudeValue(value);
  }

  // Override both Java 9+ entry points while keeping this helper loadable on Java 8.
  public CompletableFuture<T> completeAsync(Supplier<? extends T> supplier) {
    CompletableFuture.runAsync(completion(supplier));
    return this;
  }

  public CompletableFuture<T> completeAsync(Supplier<? extends T> supplier, Executor executor) {
    executor.execute(completion(supplier));
    return this;
  }

  private Runnable completion(Supplier<? extends T> supplier) {
    if (supplier == null) {
      throw new NullPointerException("supplier");
    }
    return () -> {
      if (!source.isDone()) {
        try {
          source.complete(supplier.get());
        } catch (Throwable error) {
          source.completeExceptionally(
              error instanceof CompletionException ? error : new CompletionException(error));
        }
      }
    };
  }

  @Override
  public boolean cancel(boolean interrupt) {
    return source.cancel(interrupt);
  }

  @Override
  public boolean completeExceptionally(Throwable failure) {
    return source.completeExceptionally(failure);
  }

  @Override
  public boolean complete(T result) {
    return source.complete(result);
  }
}
