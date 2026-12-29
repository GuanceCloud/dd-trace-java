package datadog.trace.instrumentation.rocketmq;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.util.Collection;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import org.apache.rocketmq.client.hook.SendMessageContext;
import org.apache.rocketmq.client.impl.producer.DefaultMQProducerImpl;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.MessageBatch;

@AutoService(InstrumenterModule.class)
public class RocketMqSendInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForKnownTypes, Instrumenter.HasMethodAdvice {

  public static final String CLASS_NAME = "org.apache.rocketmq.client.producer.DefaultMQProducer";

  public RocketMqSendInstrumentation() {
    super("rocketmq", "rocketmq-client");
  }

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {CLASS_NAME, "org.apache.rocketmq.common.message.MessageBatch"};
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap(
        "org.apache.rocketmq.client.hook.SendMessageContext", AgentSpan.class.getName());
  }

  @Override
  public void methodAdvice(MethodTransformer transformation) {
    transformation.applyAdvice(
        isMethod().and(named("start")).and(takesArguments(0)),
        RocketMqSendInstrumentation.class.getName() + "$AdviceStart");
    transformation.applyAdvice(
        named("batch").and(takesArguments(Collection.class)),
        RocketMqSendInstrumentation.class.getName() + "$BatchAdvice");
    transformation.applyAdvice(
        named("encode").and(takesArguments(0)),
        RocketMqSendInstrumentation.class.getName() + "$EncodeAdvice");
  }

  /** Only track encoding inside a producer send, after the SDK has validated all records. */
  public static class BatchAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static boolean enter() {
      if (!traceConfig().isDataStreamsEnabled()) {
        return false;
      }
      CallDepthThreadLocalMap.incrementCallDepth(MessageBatch.class);
      return true;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter boolean entered) {
      if (entered) {
        CallDepthThreadLocalMap.decrementCallDepth(MessageBatch.class);
      }
    }
  }

  public static class EncodeAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static RocketMqSendState enter(@Advice.This MessageBatch messages) {
      if (traceConfig().isDataStreamsEnabled()
          && CallDepthThreadLocalMap.getCallDepth(MessageBatch.class) > 0) {
        return RocketMqSendState.injectBatch(messages);
      }
      return null;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(
        @Advice.Enter RocketMqSendState batch, @Advice.Thrown Throwable failure) {
      if (batch != null) {
        batch.finishBatch(failure == null);
      }
    }
  }

  public static class AdviceStart {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(
        @Advice.FieldValue(value = "defaultMQProducerImpl", declaringType = DefaultMQProducer.class)
            DefaultMQProducerImpl defaultMqProducerImpl) {

      defaultMqProducerImpl.registerSendMessageHook(
          RocketMqHook.buildSendHook(
              InstrumentationContext.get(SendMessageContext.class, AgentSpan.class)));
    }
  }
}
