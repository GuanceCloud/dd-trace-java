package datadog.trace.instrumentation.rocketmq;

import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import net.bytebuddy.asm.Advice;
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
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        namedOneOf("sendDefaultImpl", "sendKernelImpl")
            .and(takesArgument(0, named("org.apache.rocketmq.common.message.Message"))),
        RocketMqSendLoopInstrumentation.class.getName() + "$SendAdvice");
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
