package datadog.trace.instrumentation.pulsar;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;

import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.bootstrap.InstrumentationContext;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.apache.pulsar.client.impl.SendCallback;

/** Pulsar 4 changed the parameters of sendComplete. Leave the SDK's own callback in place. */
public final class SendCallbackInstrumentation
    implements Instrumenter.ForTypeHierarchy, Instrumenter.HasMethodAdvice {
  private final String callback;

  SendCallbackInstrumentation(String impl) {
    callback = impl + "SendCallback";
  }

  @Override
  public String hierarchyMarkerType() {
    return callback;
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return implementsInterface(named(callback));
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod().and(isPublic()).and(named("sendComplete")),
        getClass().getName() + "$CallbackAdvice");
  }

  public static final class CallbackAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope enter(
        @Advice.This SendCallback callback, @Advice.Local("completion") SendCompletion completion) {
      completion =
          InstrumentationContext.get(SendCallback.class, SendCompletion.class).get(callback);
      if (completion != null && completion.isWrapped()) {
        // CallbackWrapper already owns activation for this custom invocation.
        completion = null;
      }
      return completion == null ? null : completion.enterCallback();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(
        @Advice.Enter ContextScope scope,
        @Advice.Local("completion") SendCompletion completion,
        @Advice.Argument(0) Throwable error,
        @Advice.Thrown Throwable failure) {
      if (completion != null) {
        completion.exitCallback(scope, failure == null ? error : failure);
      }
    }
  }
}
