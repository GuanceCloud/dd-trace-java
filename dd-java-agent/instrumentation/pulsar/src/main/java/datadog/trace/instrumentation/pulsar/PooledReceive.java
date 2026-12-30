package datadog.trace.instrumentation.pulsar;

import datadog.trace.bootstrap.instrumentation.java.concurrent.SkipCompletableFutureContextCapture;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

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
