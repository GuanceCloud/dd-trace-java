package datadog.trace.instrumentation.pulsar;

import static datadog.context.propagation.Propagators.defaultPropagator;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.instrumentation.pulsar.MessageTextMapSetter.SETTER;

import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.BaseDecorator;
import org.apache.pulsar.client.impl.ProducerImpl;

public class ProducerDecorator extends BaseDecorator {
  public static final CharSequence PULSAR_NAME = UTF8BytesString.create("pulsar");
  static final ProducerDecorator DECORATE = new ProducerDecorator();

  private static final String MESSAGING_PAYLOAD = "messaging.payload_size_bytes";

  public ProducerDecorator() {}

  @Override
  protected String[] instrumentationNames() {
    return new String[] {"pulsar"};
  }

  @Override
  protected CharSequence spanType() {
    return PULSAR_NAME;
  }

  @Override
  protected CharSequence component() {
    return null;
  }

  static ContextScope start(PulsarRequest request) {
    return start(request, null);
  }

  public static ContextScope start(PulsarRequest request, ProducerImpl<?> producer) {
    UTF8BytesString spanName = UTF8BytesString.create(request.getDestination() + " send");
    int size = request.getMessage().size();
    final AgentSpan span = startSpan("pulsar", spanName);
    try {
      DECORATE.afterStart(span);
      span.setServiceName("pulsar");
      span.setResourceName(spanName);
      span.setTag("topic", request.getDestination());
      if (request.getUrlData() != null) {
        span.setTag("broker_url", request.getUrlData().getHost());
        span.setTag("broker_port", request.getUrlData().getPort());
      }
      span.setTag(MESSAGING_PAYLOAD, size);
      span.setTag("messaging.id", request.getMessage().getMessageId());

      span.setSpanType("queue");
      defaultPropagator().inject(span, request, SETTER);
      PulsarDataStreams.produce(span, request, producer, size);
      return activateSpan(span);
    } catch (Throwable failure) {
      span.finish();
      throw failure;
    }
  }
}
