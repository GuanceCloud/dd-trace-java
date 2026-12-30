package datadog.trace.instrumentation.pulsar;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;

import datadog.context.ContextScope;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.java.concurrent.SkipCompletableFutureContextCapture;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import org.apache.pulsar.client.api.MessageId;
import org.apache.pulsar.client.impl.ProducerImpl;
import org.apache.pulsar.client.impl.SendCallback;

/** One logical send. The send scope and any running callback must both close before finish. */
public final class SendCompletion
    implements BiConsumer<MessageId, Throwable>, SkipCompletableFutureContextCapture {
  private static final String SDK_CALLBACK_PREFIX = ProducerImpl.class.getName() + "$";
  private AgentSpan pending;
  private Throwable failure;
  private boolean completed;
  private int scopes = 1;
  private boolean wrapped;
  private volatile boolean sharedFuture;

  public SendCompletion(AgentSpan span) {
    pending = span;
  }

  public SendCallback bind(
      SendCallback callback, ContextStore<SendCallback, SendCompletion> store) {
    try {
      // Pulsar checks its own callback's concrete type during batching. Its future is per send.
      if (callback.getClass().getName().startsWith(SDK_CALLBACK_PREFIX)) {
        store.put(callback, this);
        return callback;
      }
      SendCallback proxy = CallbackWrapper.wrap(callback, this);
      wrapped = true;
      try {
        CompletableFuture<MessageId> future = callback.getFuture();
        if (future != null && !future.isDone()) {
          CallbackWrapper.observe(future, this);
        }
      } catch (Throwable ignored) {
        // Custom callbacks may only signal completion through sendComplete.
      }
      return proxy;
    } catch (Throwable ignored) {
      // Preserve the original callback when instrumentation cannot bind it.
      return callback;
    }
  }

  void disownFuture() {
    sharedFuture = true;
  }

  /** A batch only invokes the first sendComplete, but every message has its own future. */
  public void onSendExit(SendCallback callback, Throwable error, ContextScope scope) {
    try {
      if (error == null && !wrapped) {
        CompletableFuture<MessageId> future = callback.getFuture();
        if (future != null) {
          future.whenComplete(this);
        }
      }
    } catch (Throwable ignored) {
      // Keep sendComplete as the fallback if the future is unavailable.
    } finally {
      close(scope, error, error != null);
    }
  }

  public ContextScope enterCallback() {
    AgentSpan span;
    synchronized (this) {
      span = pending;
      if (span == null) {
        return null;
      }
      scopes++;
    }
    try {
      return activateSpan(span);
    } catch (Throwable ignored) {
      // exitCallback balances the reservation even when activation fails.
      return null;
    }
  }

  public void exitCallback(ContextScope scope, Throwable error) {
    close(scope, error, true);
  }

  private void close(ContextScope scope, Throwable error, boolean done) {
    try {
      if (scope != null) {
        scope.close();
      }
    } finally {
      signal(error, done, true);
    }
  }

  @Override
  public void accept(MessageId id, Throwable error) {
    if (!sharedFuture) {
      signal(error, true, false);
    }
  }

  private void signal(Throwable error, boolean done, boolean closingScope) {
    AgentSpan span;
    Throwable cause;
    synchronized (this) {
      if (pending == null) {
        return;
      }
      if (error != null) {
        failure = error;
      }
      completed |= done;
      if (closingScope) {
        scopes--;
      }
      if (!completed || scopes != 0) {
        return;
      }
      span = pending;
      pending = null;
      cause = failure;
      failure = null;
    }
    try {
      if (cause != null) {
        span.addThrowable(cause);
      }
    } finally {
      span.finish();
    }
  }
}
