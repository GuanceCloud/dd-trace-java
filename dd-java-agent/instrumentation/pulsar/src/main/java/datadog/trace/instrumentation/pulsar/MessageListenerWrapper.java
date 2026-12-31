package datadog.trace.instrumentation.pulsar;

import static datadog.trace.bootstrap.instrumentation.api.AgentPropagation.extractContextAndGetSpanContext;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromScope;
import static datadog.trace.instrumentation.pulsar.MessageTextMapGetter.GETTER;

import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import org.apache.pulsar.client.api.Consumer;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.MessageListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MessageListenerWrapper<T> implements MessageListener<T> {
  private static final long serialVersionUID = 1L;
  private static final Logger log = LoggerFactory.getLogger(MessageListenerWrapper.class);

  private final MessageListener<T> delegate;

  public MessageListenerWrapper(MessageListener<T> messageListener) {
    this.delegate = messageListener;
  }

  @Override
  public void received(Consumer<T> consumer, Message<T> message) {
    ContextScope scope = null;
    try {
      AgentSpanContext parent =
          extractContextAndGetSpanContext(PulsarRequest.create(message), GETTER);
      boolean dsmEnabled = traceConfig().isDataStreamsEnabled();
      if (parent != null || dsmEnabled) {
        scope = start(parent, message);
        if (dsmEnabled) {
          PulsarDataStreams.consume(
              spanFromScope(scope),
              parent,
              message,
              consumer == null ? null : consumer.getSubscription());
        }
      }
    } catch (Throwable failure) {
      log.debug("Unable to trace Pulsar listener", failure);
    }
    if (scope == null) {
      delegate.received(consumer, message);
      return;
    }
    Throwable error = null;
    try {
      this.delegate.received(consumer, message);
    } catch (Throwable t) {
      error = t;
      throw t;
    } finally {
      end(scope, error);
    }
  }

  public ContextScope start(AgentSpanContext parentContext, Message<T> message) {
    String topicName = message.getTopicName();
    Object messageId = message.getMessageId();
    UTF8BytesString spanName = UTF8BytesString.create(topicName + " process");
    AgentSpan span = startSpan("pulsar", spanName, parentContext);
    ConsumerDecorator.DECORATE.afterStart(span);
    span.setResourceName(spanName);
    span.setTag("topic", topicName);
    span.setTag("destination", topicName);

    span.setSpanType("queue");
    span.setTag("message_id", messageId);
    span.setServiceName("pulsar");

    return activateSpan(span);
  }

  public void end(ContextScope scope, Throwable throwable) {
    // Cleanup runs in the application's finally block. Never mask its return value or error.
    AgentSpan span = null;
    try {
      span = spanFromScope(scope);
      if (throwable != null) {
        span.addThrowable(throwable);
      }
    } catch (Throwable ignored) {
      // A user exception can itself throw while the tracer inspects it.
    }
    try {
      scope.close();
    } catch (Throwable ignored) {
      // Still finish the span if closing the scope failed.
    }
    if (span != null) {
      try {
        span.finish();
      } catch (Throwable ignored) {
        // Finishing is best effort.
      }
    }
  }

  @Override
  public void reachedEndOfTopic(Consumer<T> consumer) {
    this.delegate.reachedEndOfTopic(consumer);
  }
}
