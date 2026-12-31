package datadog.trace.instrumentation.rocketmq;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.io.IOException;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import org.apache.rocketmq.client.hook.SendMessageContext;
import org.apache.rocketmq.client.impl.producer.DefaultMQProducerImpl;
import org.apache.rocketmq.common.message.Message;

@AutoService(InstrumenterModule.class)
public class RocketMqSendLoopInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
  public RocketMqSendLoopInstrumentation() {
    super("rocketmq", "rocketmq-client");
  }

  @Override
  public String instrumentedType() {
    return "org.apache.rocketmq.client.impl.producer.DefaultMQProducerImpl";
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap(
        "org.apache.rocketmq.client.hook.SendMessageContext", AgentSpan.class.getName());
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("executeSendMessageHookBefore")
            .and(takesArgument(0, named("org.apache.rocketmq.client.hook.SendMessageContext"))),
        RocketMqSendLoopInstrumentation.class.getName() + "$AfterHooks");
    transformer.applyAdvice(
        namedOneOf("sendDefaultImpl", "sendKernelImpl")
            .and(takesArgument(0, named("org.apache.rocketmq.common.message.Message"))),
        RocketMqSendLoopInstrumentation.class.getName() + "$SendAdvice");
  }

  public static final class AfterHooks {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This DefaultMQProducerImpl producer, @Advice.Argument(0) SendMessageContext context)
        throws IOException {
      if (!traceConfig().isDataStreamsEnabled()) {
        return;
      }
      RocketMqSendState state = RocketMqSendState.current(context.getMessage());
      if (state != null) {
        AgentSpan span =
            InstrumentationContext.get(SendMessageContext.class, AgentSpan.class).get(context);
        state.checkpoint(span, producer.getDefaultMQProducer().getMaxMessageSize());
      }
    }
  }

  public static class SendAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static RocketMqSendState enter(@Advice.Argument(0) Message message) {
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
