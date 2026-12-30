package datadog.trace.instrumentation.pulsar;

import datadog.context.ContextScope;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import org.apache.pulsar.client.impl.SendCallback;

/** Custom callbacks may be reused. A per-send proxy handles both Pulsar sendComplete signatures. */
final class CallbackWrapper implements InvocationHandler {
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
