package datadog.trace.instrumentation.pulsar;

import static datadog.trace.instrumentation.pulsar.PulsarRequest.create;

import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.Messages;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Shared by receives on the same application consumer. Never retains messages or the consumer. */
public final class ConsumerData implements BiConsumer<Object, Throwable> {
  private static final Logger LOG = LoggerFactory.getLogger(ConsumerData.class);
  private final String brokerUrl;
  private final String subscription;

  public ConsumerData(String brokerUrl, String subscription) {
    this.brokerUrl = brokerUrl;
    this.subscription = subscription;
  }

  public <T> T observe(T result) {
    if (result instanceof CompletableFuture) {
      // Observe completion without replacing the SDK future or changing cancellation.
      PulsarFutures.observe((CompletableFuture<?>) result, this);
    } else {
      accept(result, null);
    }
    return result;
  }

  @Override
  public void accept(Object result, Throwable failure) {
    if (failure != null || result == null) {
      return;
    }
    if (result instanceof Messages) {
      for (Message<?> message : (Messages<?>) result) {
        receive(message);
      }
    } else if (result instanceof Message) {
      receive((Message<?>) result);
    }
  }

  private void receive(Message<?> message) {
    if (message != null) {
      try {
        ConsumerDecorator.startAndEnd(create(message), brokerUrl, subscription);
      } catch (Throwable error) {
        LOG.debug("Unable to trace Pulsar delivery", error);
      }
    }
  }
}
