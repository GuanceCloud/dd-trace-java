package datadog.trace.instrumentation.rocketmq5;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;

import datadog.trace.api.datastreams.AgentDataStreamsMonitoring;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.messaging.MessageCheckpoint;
import java.io.IOException;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.apache.rocketmq.client.java.message.PublishingMessageImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RocketMqDataStreams {
  private static final String ROCKETMQ = "rocketmq";
  private static final Logger LOG = LoggerFactory.getLogger(RocketMqDataStreams.class);

  public static void publish(
      PublishingMessageImpl message,
      Message transactionSource,
      ContextStore<PublishingMessageImpl, String> store)
      throws IOException {
    if (store.get(message) != null) {
      return;
    }
    // TransactionImpl and ProducerImpl wrap the same logical send in two publishing messages.
    if (transactionSource instanceof PublishingMessageImpl) {
      String existing = store.get((PublishingMessageImpl) transactionSource);
      if (existing != null) {
        store.put(message, existing);
        return;
      }
    }
    AgentDataStreamsMonitoring monitoring = AgentTracer.get().getDataStreamsMonitoring();
    AgentSpan span = activeSpan();
    PathwayContext pathway =
        span == null ? monitoring.newPathwayContext() : span.spanContext().getPathwayContext();
    DataStreamsTags tags =
        DataStreamsTags.createBounded(ROCKETMQ, OUTBOUND, message.getTopic(), null);
    DataStreamsContext dsm = DataStreamsContext.create(tags, 0, message.getBody().remaining());
    MessageCheckpoint point = new MessageCheckpoint();
    String encoded = point.encode(pathway, dsm);
    if (encoded != null) {
      store.put(message, encoded);
      point.submit(
          monitoring, null, MessageCheckpoint.headerBytes(message.getProperties(), encoded));
    }
  }

  public static apache.rocketmq.v2.Message withPathway(
      apache.rocketmq.v2.Message serialized, String encoded) {
    apache.rocketmq.v2.Message.Builder builder = serialized.toBuilder();
    for (String key : serialized.getUserPropertiesMap().keySet()) {
      if (PROPAGATION_KEY_BASE64.equalsIgnoreCase(key)) {
        builder.removeUserProperties(key);
      }
    }
    return builder.putUserProperties(PROPAGATION_KEY_BASE64, encoded).build();
  }

  public static void consume(
      AgentSpan span, AgentSpanContext extracted, MessageView message, String group) {
    if (!traceConfig().isDataStreamsEnabled()) {
      return;
    }
    try {
      // RESTART and IGNORE discard the remote trace parent, but the message still carries DSM.
      PathwayContext incoming = extracted == null ? null : extracted.getPathwayContext();
      if (incoming != null && incoming.isStarted()) {
        span.spanContext().setPathwayContext(incoming);
      }
      DataStreamsTags tags =
          DataStreamsTags.createBounded(ROCKETMQ, INBOUND, message.getTopic(), group);
      long born = message.getBornTimestamp();
      AgentTracer.get()
          .getDataStreamsMonitoring()
          .setCheckpoint(
              span,
              DataStreamsContext.create(
                  tags,
                  born > 0 && born <= System.currentTimeMillis() ? born : 0,
                  message.getBody().remaining()
                      + MessageCheckpoint.headerBytes(message.getProperties())));
    } catch (Throwable failure) {
      LOG.debug("Unable to checkpoint RocketMQ delivery", failure);
    }
  }

  private RocketMqDataStreams() {}
}
