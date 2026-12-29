package datadog.trace.instrumentation.rocketmq;

import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.util.Collection;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.apache.rocketmq.client.hook.SendMessageContext;
import org.apache.rocketmq.client.impl.producer.DefaultMQProducerImpl;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.Message;

@AutoService(InstrumenterModule.class)
public class RocketMqSendInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForTypeHierarchy, Instrumenter.HasMethodAdvice {

  public static final String CLASS_NAME = "org.apache.rocketmq.client.producer.DefaultMQProducer";

  public RocketMqSendInstrumentation() {
    super("rocketmq", "rocketmq-client");
  }

  @Override
  public String hierarchyMarkerType() {
    return CLASS_NAME;
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return named(hierarchyMarkerType());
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
  }

  public static class BatchAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static RocketMqSendState enter(@Advice.Argument(0) Collection<Message> messages) {
      return RocketMqSendState.injectBatch(messages);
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
