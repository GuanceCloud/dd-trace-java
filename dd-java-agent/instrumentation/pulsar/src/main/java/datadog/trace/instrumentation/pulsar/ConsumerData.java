package datadog.trace.instrumentation.pulsar;

import static datadog.trace.instrumentation.pulsar.PulsarRequest.create;

import datadog.trace.bootstrap.instrumentation.java.concurrent.SkipCompletableFutureContextCapture;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.Messages;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Shared by receives on the same application consumer. Never retains messages or the consumer. */
public final class ConsumerData
    implements BiConsumer<Object, Throwable>, SkipCompletableFutureContextCapture {
  private static final Logger LOG = LoggerFactory.getLogger(ConsumerData.class);
  private final UrlData broker;
  private final String subscription;

  public ConsumerData(String brokerUrl, String subscription) {
    this.broker = UrlParser.parseUrl(brokerUrl);
    this.subscription = subscription;
  }

  public <T> CompletableFuture<T> observeAsync(CompletableFuture<T> source, boolean pooled) {
    if (!pooled || source.isDone()) {
      return observe(source);
    }
    // A later user callback may release a pooled message before a sibling whenComplete runs.
    PooledReceive<T> delivery = new PooledReceive<>(source, this);
    source.whenComplete(delivery);
    return delivery;
  }

  public <T> T observe(T result) {
    if (result instanceof CompletableFuture) {
      // Observe completion without replacing the SDK future or changing cancellation.
      ((CompletableFuture<?>) result).whenComplete(this);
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
        ConsumerDecorator.startAndEnd(create(message, broker), subscription);
      } catch (Throwable error) {
        LOG.debug("Unable to trace Pulsar delivery", error);
      }
    }
  }
}
