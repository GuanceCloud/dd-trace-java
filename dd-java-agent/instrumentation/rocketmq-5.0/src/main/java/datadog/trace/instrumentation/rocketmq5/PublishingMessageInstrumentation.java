package datadog.trace.instrumentation.rocketmq5;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import apache.rocketmq.v2.Message;
import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.instrumentation.rocketmq5.RocketMqDataStreams.PendingSend;
import java.io.IOException;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import org.apache.rocketmq.client.java.message.PublishingMessageImpl;

/** Transactional sends can wrap twice. Retries serialize the same publishing message again. */
@AutoService(InstrumenterModule.class)
public class PublishingMessageInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
  public PublishingMessageInstrumentation() {
    super("rocketmq-5.0", "rocketmq5", "rocketmq-client-java");
  }

  @Override
  public String instrumentedType() {
    return "org.apache.rocketmq.client.java.message.PublishingMessageImpl";
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap(instrumentedType(), PendingSend.class.getName());
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isConstructor()
            .and(takesArgument(0, named("org.apache.rocketmq.client.apis.message.Message")))
            .and(takesArgument(2, boolean.class)),
        PublishingMessageInstrumentation.class.getName() + "$ConstructAdvice");
    // Later clients also pass a namespace and queue to toProtobuf.
    transformer.applyAdvice(
        named("toProtobuf").and(returns(named("apache.rocketmq.v2.Message"))),
        PublishingMessageInstrumentation.class.getName() + "$SerializeAdvice");
  }

  public static class ConstructAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This PublishingMessageImpl message,
        @Advice.Argument(0) org.apache.rocketmq.client.apis.message.Message source,
        @Advice.Argument(2) boolean transactional)
        throws IOException {
      if (traceConfig().isDataStreamsEnabled()) {
        RocketMqDataStreams.publish(
            message,
            transactional ? source : null,
            InstrumentationContext.get(PublishingMessageImpl.class, PendingSend.class));
      }
    }
  }

  public static class SerializeAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This PublishingMessageImpl message,
        @Advice.Return(readOnly = false) Message serialized) {
      if (traceConfig().isDataStreamsEnabled()) {
        PendingSend send =
            InstrumentationContext.get(PublishingMessageImpl.class, PendingSend.class).get(message);
        if (send != null) {
          serialized = send.withPathway(serialized);
        }
      }
    }
  }
}
