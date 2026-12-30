package datadog.trace.instrumentation.pulsar;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.bootstrap.InstrumentationContext;
import java.util.concurrent.CompletableFuture;
import net.bytebuddy.asm.Advice;
import org.apache.pulsar.client.api.Consumer;
import org.apache.pulsar.client.impl.PulsarClientImpl;
import org.apache.pulsar.client.impl.conf.ConsumerConfigurationData;

public final class ConsumerImplInstrumentation
    implements Instrumenter.ForKnownTypes, Instrumenter.HasMethodAdvice {
  private final String impl;

  ConsumerImplInstrumentation(String impl) {
    this.impl = impl;
  }

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
      impl + "ConsumerBase", impl + "ConsumerImpl", impl + "MultiTopicsConsumerImpl"
    };
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    String name = ConsumerImplInstrumentation.class.getName();
    transformer.applyAdvice(
        isConstructor()
            .and(isDeclaredBy(named(impl + "ConsumerImpl")))
            .and(takesArgument(0, named(impl + "PulsarClientImpl"))),
        name + "$SingleConsumerAdvice");
    transformer.applyAdvice(
        isConstructor()
            .and(isDeclaredBy(named(impl + "MultiTopicsConsumerImpl")))
            .and(takesArgument(0, named(impl + "PulsarClientImpl"))),
        name + "$MultiConsumerAdvice");
    // internalReceive also runs for listener dispatch, retries and SDK prefetch.
    transformer.applyAdvice(
        isPublic()
            .and(isDeclaredBy(named(impl + "ConsumerBase")))
            .and(namedOneOf("receive", "batchReceive")),
        name + "$ReceiveAdvice");
    transformer.applyAdvice(
        isPublic()
            .and(isDeclaredBy(named(impl + "ConsumerBase")))
            .and(namedOneOf("receiveAsync", "batchReceiveAsync")),
        name + "$AsyncReceiveAdvice");
  }

  public static final class SingleConsumerAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This Consumer<?> consumer,
        @Advice.Argument(0) PulsarClientImpl client,
        @Advice.FieldValue("hasParentConsumer") boolean hasParent) {
      // MultiTopicsConsumerImpl calls receiveAsync on its children to fill a local queue.
      if (!hasParent) {
        InstrumentationContext.get(Consumer.class, ConsumerData.class)
            .put(
                consumer,
                new ConsumerData(client.getLookup().getServiceUrl(), consumer.getSubscription()));
      }
    }
  }

  public static final class MultiConsumerAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This Consumer<?> consumer, @Advice.Argument(0) PulsarClientImpl client) {
      InstrumentationContext.get(Consumer.class, ConsumerData.class)
          .put(
              consumer,
              new ConsumerData(client.getLookup().getServiceUrl(), consumer.getSubscription()));
    }
  }

  public static final class AsyncReceiveAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This Consumer<?> consumer,
        @Advice.FieldValue("conf") ConsumerConfigurationData<?> conf,
        @Advice.Return(readOnly = false) CompletableFuture<?> result) {
      if (result != null) {
        ConsumerData data =
            InstrumentationContext.get(Consumer.class, ConsumerData.class).get(consumer);
        if (data != null) {
          result = data.observeAsync(result, conf.isPoolMessages());
        }
      }
    }
  }

  public static final class ReceiveAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(@Advice.This Consumer<?> consumer, @Advice.Return Object result) {
      if (result != null) {
        ConsumerData data =
            InstrumentationContext.get(Consumer.class, ConsumerData.class).get(consumer);
        if (data != null) {
          data.observe(result);
        }
      }
    }
  }
}
