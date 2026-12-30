package datadog.trace.instrumentation.pulsar;

import static datadog.trace.bootstrap.instrumentation.api.AgentPropagation.extractContextAndGetSpanContext;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static datadog.trace.instrumentation.pulsar.MessageTextMapGetter.GETTER;

import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.BaseDecorator;

public class ConsumerDecorator extends BaseDecorator {
  public static final CharSequence PULSAR_NAME = UTF8BytesString.create("queue");
  static final ConsumerDecorator DECORATE = new ConsumerDecorator();
  private static final String TOPIC = "topic";
  private static final String LOCAL_SERVICE_NAME = "pulsar";
  private static final String MESSAGING_ID = "messaging.id";
  private static final String MESSAGING_SYSTEM = "messaging.system";

  ConsumerDecorator() {}

  @Override
  protected String[] instrumentationNames() {
    return new String[] {"pulsar", "pulsar-client"};
  }

  @Override
  protected CharSequence spanType() {
    return PULSAR_NAME;
  }

  @Override
  protected CharSequence component() {
    return null;
  }

  public static void startAndEnd(PulsarRequest pr, String subscription) {
    AgentSpanContext parentContext = extractContextAndGetSpanContext(pr, GETTER);
    String topic = pr.getMessage().getTopicName();
    UTF8BytesString spanName = UTF8BytesString.create(topic + " receive");
    final AgentSpan span = startSpan("pulsar", spanName, parentContext);
    try {
      DECORATE.afterStart(span);
      span.setResourceName(spanName);
      span.setTag(TOPIC, topic);
      span.setTag("destination", pr.getDestination());
      if (pr.getUrlData() != null) {
        span.setTag("broker_url", pr.getUrlData().getHost());
        span.setTag("broker_port", pr.getUrlData().getPort());
      }
      span.setTag(MESSAGING_SYSTEM, LOCAL_SERVICE_NAME);
      span.setSpanType(PULSAR_NAME);
      span.setTag(MESSAGING_ID, pr.getMessage().getMessageId());
      span.setServiceName(LOCAL_SERVICE_NAME);
      if (traceConfig().isDataStreamsEnabled()) {
        PulsarDataStreams.consume(span, parentContext, pr.getMessage(), subscription);
      }
    } finally {
      span.finish();
    }
  }
}
