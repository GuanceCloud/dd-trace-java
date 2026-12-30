package datadog.trace.instrumentation.pulsar;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;

import datadog.trace.agent.tooling.Instrumenter;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;
import org.apache.pulsar.client.api.MessageListener;

public class MessageListenerInstrumentation
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
  private final String impl;

  MessageListenerInstrumentation(String impl) {
    this.impl = impl;
  }

  @Override
  public String instrumentedType() {
    return impl + "conf.ConsumerConfigurationData";
  }

  @Override
  public void methodAdvice(MethodTransformer transformation) {
    String className = MessageListenerInstrumentation.class.getName();

    transformation.applyAdvice(
        isMethod().and(isPublic()).and(named("getMessageListener")),
        className + "$ConsumerConfigurationDataMethodAdvice");
  }

  public static class ConsumerConfigurationDataMethodAdvice {

    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void after(
        @Advice.Return(readOnly = false, typing = Assigner.Typing.DYNAMIC)
            MessageListener<?> listener) {

      if (listener == null || listener instanceof MessageListenerWrapper) {
        return;
      }

      listener = new MessageListenerWrapper<>(listener);
    }
  }
}
