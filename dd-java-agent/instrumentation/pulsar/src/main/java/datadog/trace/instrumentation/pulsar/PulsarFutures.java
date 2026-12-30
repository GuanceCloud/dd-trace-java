package datadog.trace.instrumentation.pulsar;

import datadog.context.Context;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

final class PulsarFutures {
  private PulsarFutures() {}

  static <T> void observe(CompletableFuture<T> future, BiConsumer<? super T, Throwable> observer) {
    // The observer already has all its state. An idle receive or a throwing send callback
    // can leave the SDK future pending indefinitely, so it must not keep the caller's trace open.
    boolean capture = Context.isCaptureEnabled();
    try {
      Context.setCaptureEnabled(false);
      future.whenComplete(observer);
    } finally {
      Context.setCaptureEnabled(capture);
    }
  }
}
