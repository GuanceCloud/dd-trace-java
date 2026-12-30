package datadog.trace.instrumentation.pulsar;

import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.apache.pulsar.client.api.MessageId;
import org.apache.pulsar.client.impl.SendCallback;

public final class SendCompletion implements BiConsumer<MessageId, Throwable> {
  private final AtomicReference<AgentSpan> pending;

  public SendCompletion(AgentSpan span) {
    this.pending = new AtomicReference<>(span);
  }

  public AgentSpan span() {
    return pending.get();
  }

  /** A batch only invokes the first sendComplete, but every message has its own future. */
  public void onSendExit(SendCallback callback, Throwable failure) {
    if (failure == null) {
      try {
        CompletableFuture<MessageId> future = callback.getFuture();
        if (future != null) {
          PulsarFutures.observe(future, this);
          return;
        }
      } catch (Throwable ignored) {
        // A custom callback may not expose a usable future.
      }
    }
    accept(null, failure);
  }

  @Override
  public void accept(MessageId id, Throwable error) {
    AgentSpan span = pending.getAndSet(null);
    if (span != null) {
      try {
        if (error != null) {
          span.addThrowable(error);
        }
      } finally {
        span.finish();
      }
    }
  }
}
