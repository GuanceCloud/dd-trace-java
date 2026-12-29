package datadog.trace.instrumentation.rocketmq5;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;

import datadog.trace.api.datastreams.AgentDataStreamsMonitoring;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import java.io.IOException;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.apache.rocketmq.client.java.message.PublishingMessageImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RocketMqDataStreams {
  private static final Logger LOG = LoggerFactory.getLogger(RocketMqDataStreams.class);

  public static void publish(
      PublishingMessageImpl message, ContextStore<PublishingMessageImpl, String> store)
      throws IOException {
    if (store.get(message) != null) return;
    AgentDataStreamsMonitoring monitoring = AgentTracer.get().getDataStreamsMonitoring();
    AgentSpan span = activeSpan();
    PathwayContext pathway =
        span == null ? monitoring.newPathwayContext() : span.spanContext().getPathwayContext();
    DataStreamsTags tags = DataStreamsTags.create("rocketmq", OUTBOUND, message.getTopic());
    pathway.setCheckpoint(
        DataStreamsContext.create(tags, 0, message.getBody().remaining()), monitoring::add);
    String encoded = pathway.encode();
    if (encoded != null) store.put(message, encoded);
  }

  public static void consume(AgentSpan span, MessageView message, String group) {
    if (!traceConfig().isDataStreamsEnabled()) return;
    try {
      DataStreamsTags tags =
          DataStreamsTags.createWithGroup("rocketmq", INBOUND, message.getTopic(), group);
      long born = message.getBornTimestamp();
      AgentTracer.get()
          .getDataStreamsMonitoring()
          .setCheckpoint(
              span,
              DataStreamsContext.create(
                  tags,
                  born > 0 && born <= System.currentTimeMillis() ? born : 0,
                  message.getBody().remaining()));
    } catch (Throwable failure) {
      LOG.debug("Unable to checkpoint RocketMQ delivery", failure);
    }
  }

  private RocketMqDataStreams() {}
}
