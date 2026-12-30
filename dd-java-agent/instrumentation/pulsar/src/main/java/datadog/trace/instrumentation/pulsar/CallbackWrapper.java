package datadog.trace.instrumentation.pulsar;

import datadog.context.ContextScope;
import datadog.trace.bootstrap.WeakMap;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.CompletableFuture;
import org.apache.pulsar.client.api.MessageId;
import org.apache.pulsar.client.impl.SendCallback;

/** Custom callbacks may be reused. A per-send proxy handles both Pulsar sendComplete signatures. */
final class CallbackWrapper implements InvocationHandler {
  private static final WeakMap<CompletableFuture<MessageId>, WeakReference<SendCompletion>> OWNERS =
      WeakMap.Supplier.newWeakMap();

  private final SendCallback delegate;
  private final SendCompletion completion;

  private CallbackWrapper(SendCallback delegate, SendCompletion completion) {
    this.delegate = delegate;
    this.completion = completion;
  }

  static SendCallback wrap(SendCallback callback, SendCompletion completion) {
    return (SendCallback)
        Proxy.newProxyInstance(
            SendCallback.class.getClassLoader(),
            new Class<?>[] {SendCallback.class},
            new CallbackWrapper(callback, completion));
  }

  /**
   * Claim the actual future before Pulsar can complete it inline, even for alternating callbacks.
   */
  static void observe(CompletableFuture<MessageId> future, SendCompletion completion) {
    WeakReference<SendCompletion> claim = new WeakReference<>(completion);
    OWNERS.putIfAbsent(future, claim);
    WeakReference<SendCompletion> owner = OWNERS.get(future);
    if (owner == claim) {
      future.whenComplete(completion);
    } else {
      // A shared future cannot identify which send completed. Only the wrappers can.
      SendCompletion previous = owner.get();
      if (previous != null) {
        previous.disownFuture();
      }
    }
  }

  @Override
  public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
    if ("equals".equals(method.getName())) {
      return proxy == args[0];
    }
    if ("hashCode".equals(method.getName())) {
      return System.identityHashCode(proxy);
    }
    boolean sending = "sendComplete".equals(method.getName());
    ContextScope scope = sending ? completion.enterCallback() : null;
    Throwable error = sending ? (Throwable) args[0] : null;
    try {
      return method.invoke(delegate, args);
    } catch (InvocationTargetException failure) {
      error = failure.getCause();
      throw error;
    } finally {
      if (sending) {
        try {
          completion.exitCallback(scope, error);
        } catch (Throwable ignored) {
          // Telemetry failures must not replace a callback's return value or exception.
        }
      }
    }
  }
}
