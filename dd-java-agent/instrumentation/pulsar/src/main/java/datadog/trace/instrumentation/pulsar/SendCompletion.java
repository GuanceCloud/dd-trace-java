package datadog.trace.instrumentation.pulsar;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;

import datadog.context.ContextScope;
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

  public SendCompletion(AgentSpan span) {
    pending = span;
  }

  // Only the SDK callback has a distinct future per send. Leave custom callbacks untouched.
  public static boolean isSdkCallback(SendCallback callback) {
    return callback != null && callback.getClass().getName().startsWith(SDK_CALLBACK_PREFIX);
  }

  /** A batch only invokes the first sendComplete, but every message has its own future. */
  public void onSendExit(SendCallback callback, Throwable error, ContextScope scope) {
    boolean observed = false;
    try {
      if (error == null) {
        CompletableFuture<MessageId> future = callback.getFuture();
        if (future != null) {
          future.whenComplete(this);
          observed = true;
        }
      }
    } finally {
      close(scope, error, !observed);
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
    signal(error, true, false);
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
