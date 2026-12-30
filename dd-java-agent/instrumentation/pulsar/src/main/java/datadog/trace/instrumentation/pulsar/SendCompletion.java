package datadog.trace.instrumentation.pulsar;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;

import datadog.context.ContextScope;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.java.concurrent.SkipCompletableFutureContextCapture;
import java.lang.ref.WeakReference;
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
  private SendCompletion customOwner;
  private WeakReference<CompletableFuture<MessageId>> lastFuture;
  private WeakReference<SendCompletion> lastObserver;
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
      SendCallback wrapped = CallbackWrapper.wrap(callback, this);
      customOwner = this;
      customOwner = store.getOrPut(callback, this);
      return wrapped;
    } catch (Throwable ignored) {
      // The send advice still owns the future even if association fails.
      return callback;
    }
  }

  public boolean isWrapped() {
    return customOwner != null;
  }

  /**
   * A reused custom future cannot identify which invocation finished. Use its per-send callback.
   */
  private synchronized void registerFuture(
      CompletableFuture<MessageId> future, SendCompletion observer) {
    if (lastFuture != null && lastFuture.get() == future) {
      SendCompletion previous = lastObserver.get();
      if (previous != null) {
        previous.sharedFuture = true;
      }
      observer.sharedFuture = true;
    } else {
      lastFuture = new WeakReference<>(future);
      lastObserver = new WeakReference<>(observer);
    }
  }

  /** A batch only invokes the first sendComplete, but every message has its own future. */
  public void onSendExit(SendCallback callback, Throwable error, ContextScope scope) {
    try {
      if (error == null) {
        CompletableFuture<MessageId> future = callback.getFuture();
        if (future != null) {
          if (customOwner != null) {
            customOwner.registerFuture(future, this);
          }
          if (!sharedFuture) {
            future.whenComplete(this);
          }
        }
      }
    } catch (Throwable ignored) {
      // Custom callbacks may only signal completion through sendComplete.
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
    return activateSpan(span);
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
