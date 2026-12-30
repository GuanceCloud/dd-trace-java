package datadog.trace.instrumentation.rocketmq;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.InstrumentationContext;
import java.util.Collection;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageBatch;

@AutoService(InstrumenterModule.class)
public class RocketMqSendLoopInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForKnownTypes, Instrumenter.HasMethodAdvice {
  public RocketMqSendLoopInstrumentation() {
    super("rocketmq", "rocketmq-client");
  }

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
      "org.apache.rocketmq.client.producer.DefaultMQProducer",
      "org.apache.rocketmq.client.impl.producer.DefaultMQProducerImpl"
    };
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap(
        "org.apache.rocketmq.common.message.MessageBatch",
        packageName + ".RocketMqSendState$PreparedBatch");
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("batch").and(takesArguments(Collection.class)),
        RocketMqSendLoopInstrumentation.class.getName() + "$BatchAdvice");
    transformer.applyAdvice(
        namedOneOf("sendDefaultImpl", "sendKernelImpl")
            .and(takesArgument(0, named("org.apache.rocketmq.common.message.Message"))),
        RocketMqSendLoopInstrumentation.class.getName() + "$SendAdvice");
  }

  public static final class BatchAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This DefaultMQProducer producer, @Advice.Return MessageBatch messages) {
      if (messages != null && traceConfig().isDataStreamsEnabled()) {
        RocketMqSendState.PreparedBatch batch =
            RocketMqSendState.prepareBatch(messages, producer.getMaxMessageSize());
        if (batch != null) {
          InstrumentationContext.get(MessageBatch.class, RocketMqSendState.PreparedBatch.class)
              .put(messages, batch);
        }
      }
    }
  }

  public static class SendAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static RocketMqSendState enter(@Advice.Argument(0) Message message) {
      if (message instanceof MessageBatch && traceConfig().isDataStreamsEnabled()) {
        return RocketMqSendState.enterBatch(
            (MessageBatch) message,
            InstrumentationContext.get(MessageBatch.class, RocketMqSendState.PreparedBatch.class)
                .remove((MessageBatch) message));
      }
      return RocketMqSendState.enter(message);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter RocketMqSendState state) {
      if (state != null) {
        state.close();
      }
    }
  }
}
