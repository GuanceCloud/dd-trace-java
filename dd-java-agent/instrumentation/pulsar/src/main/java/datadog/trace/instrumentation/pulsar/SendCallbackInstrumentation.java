package datadog.trace.instrumentation.pulsar;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;

import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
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
        isMethod().and(named("sendComplete")), getClass().getName() + "$CallbackAdvice");
  }

  public static final class CallbackAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope enter(@Advice.This SendCallback callback) {
      SendCompletion completion =
          InstrumentationContext.get(SendCallback.class, SendCompletion.class).get(callback);
      AgentSpan span = completion == null ? null : completion.span();
      return span == null ? null : activateSpan(span);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(
        @Advice.Enter ContextScope scope,
        @Advice.This SendCallback callback,
        @Advice.Thrown Throwable failure) {
      if (scope != null) {
        scope.close();
        if (failure != null) {
          InstrumentationContext.get(SendCallback.class, SendCompletion.class)
              .get(callback)
              .accept(null, failure);
        }
      }
    }
  }
}
