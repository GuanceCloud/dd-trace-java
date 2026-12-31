package datadog.trace.instrumentation.rocketmq5;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import net.bytebuddy.asm.Advice;
import org.apache.rocketmq.client.apis.consumer.MessageListener;

@AutoService(InstrumenterModule.class)
public class ConsumeServiceInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
  public ConsumeServiceInstrumentation() {
    super("rocketmq-5.0", "rocketmq5", "rocketmq-client-java");
  }

  @Override
  public String instrumentedType() {
    return "org.apache.rocketmq.client.java.impl.consumer.PushConsumerImpl";
  }

  @Override
  public void methodAdvice(MethodTransformer transformation) {
    transformation.applyAdvice(
        isConstructor()
            .and(takesArgument(1, String.class))
            .and(
                takesArgument(
                    3, named("org.apache.rocketmq.client.apis.consumer.MessageListener"))),
        ConsumeServiceInstrumentation.class.getName() + "$ConstructorAdvice");
  }

  public static class ConstructorAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(
        @Advice.Argument(1) String group,
        @Advice.Argument(value = 3, readOnly = false) MessageListener messageListener) {
      if (messageListener != null && !(messageListener instanceof MessageListenerWrapper)) {
        messageListener = new MessageListenerWrapper(messageListener, group);
      }
    }
  }
}
