package datadog.trace.instrumentation.pulsar;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromScope;
import static net.bytebuddy.matcher.ElementMatchers.hasSuperType;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.InstrumentationContext;
import net.bytebuddy.asm.Advice;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.PulsarClient;
import org.apache.pulsar.client.impl.ProducerImpl;
import org.apache.pulsar.client.impl.PulsarClientImpl;
import org.apache.pulsar.client.impl.SendCallback;

public final class ProducerImplInstrumentation
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
  private final String impl;

  ProducerImplInstrumentation(String impl) {
    this.impl = impl;
  }

  @Override
  public String instrumentedType() {
    return impl + "ProducerImpl";
  }

  @Override
  public void methodAdvice(MethodTransformer transformation) {
    transformation.applyAdvice(
        isConstructor()
            .and(isPublic())
            .and(
                takesArgument(0, hasSuperType(named("org.apache.pulsar.client.api.PulsarClient")))),
        ProducerImplInstrumentation.class.getName() + "$ProducerImplConstructorAdvice");

    transformation.applyAdvice(
        isMethod().and(named("sendAsync")).and(takesArgument(1, named(impl + "SendCallback"))),
        ProducerImplInstrumentation.class.getName() + "$ProducerSendAsyncMethodAdvice");
  }

  public static class ProducerImplConstructorAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void onExit(
        @Advice.This ProducerImpl<?> producer, @Advice.Argument(0) PulsarClient client) {
      PulsarClientImpl pulsarClient = (PulsarClientImpl) client;
      String brokerUrl = pulsarClient.getLookup().getServiceUrl();
      String topic = producer.getTopic();
      ContextStore<ProducerImpl, ProducerData> contextStore =
          InstrumentationContext.get(ProducerImpl.class, ProducerData.class);
      contextStore.put(producer, ProducerData.create(brokerUrl, topic));
    }
  }

  public static class ProducerSendAsyncMethodAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope onEnter(
        @Advice.This ProducerImpl<?> producer,
        @Advice.Argument(0) Message<?> message,
        @Advice.Argument(value = 1, readOnly = false) SendCallback callback,
        @Advice.Local("completion") SendCompletion completion) {

      ContextStore<ProducerImpl, ProducerData> contextStore =
          InstrumentationContext.get(ProducerImpl.class, ProducerData.class);
      ProducerData producerData = contextStore.get(producer);

      if (producerData == null || callback == null) {
        return null;
      }

      PulsarRequest request = PulsarRequest.create(message, producerData);

      ContextScope scope = ProducerDecorator.start(request, producer);

      completion = new SendCompletion(spanFromScope(scope));
      callback =
          completion.bind(
              callback, InstrumentationContext.get(SendCallback.class, SendCompletion.class));
      return scope;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(
        @Advice.Enter ContextScope scope,
        @Advice.Local("completion") SendCompletion completion,
        @Advice.Argument(1) SendCallback callback,
        @Advice.Thrown Throwable throwable) {
      if (completion != null) {
        completion.onSendExit(callback, throwable, scope);
      }
    }
  }
}
