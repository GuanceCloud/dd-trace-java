package datadog.trace.instrumentation.rocketmq5;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static datadog.trace.bootstrap.instrumentation.messaging.MessageCheckpoint.headerBytes;
import static datadog.trace.bootstrap.instrumentation.messaging.MessageCheckpoint.utf8Bytes;

import apache.rocketmq.v2.SystemProperties;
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
      ContextStore<PublishingMessageImpl, PendingSend> store)
      throws IOException {
    if (store.get(message) != null) {
      return;
    }
    // TransactionImpl and ProducerImpl wrap the same logical send in two publishing messages.
    if (transactionSource instanceof PublishingMessageImpl) {
      PendingSend existing = store.get((PublishingMessageImpl) transactionSource);
      if (existing != null) {
        store.put(message, existing);
        return;
      }
    }
    AgentDataStreamsMonitoring monitoring = AgentTracer.get().getDataStreamsMonitoring();
    AgentSpan span = activeSpan();
    // Serialization can run on another thread. A rejected header must not advance the caller.
    PathwayContext parent = span == null ? null : span.spanContext().getPathwayContext();
    PathwayContext pathway = parent == null ? monitoring.newPathwayContext() : parent.fork();
    if (pathway == null) {
      return;
    }
    DataStreamsTags tags =
        DataStreamsTags.createBounded(ROCKETMQ, OUTBOUND, message.getTopic(), null);
    DataStreamsContext dsm = DataStreamsContext.create(tags, 0, message.getBody().remaining());
    MessageCheckpoint point = new MessageCheckpoint();
    String encoded = point.encode(pathway, dsm);
    if (encoded != null) {
      store.put(message, new PendingSend(encoded, point));
    }
  }

  /** One checkpoint shared by transaction wrappers and all serialization attempts. */
  public static final class PendingSend {
    // RocketMQ Proxy defaults. These limits are not advertised in the gRPC producer settings.
    private static final int MAX_USER_PROPERTIES = 128;
    private static final int MAX_PROPERTY_BYTES = 16 * 1024;
    private final String encoded;
    private final MessageCheckpoint point;

    private PendingSend(String encoded, MessageCheckpoint point) {
      this.encoded = encoded;
      this.point = point;
    }

    public apache.rocketmq.v2.Message withPathway(apache.rocketmq.v2.Message serialized) {
      apache.rocketmq.v2.Message.Builder builder = serialized.toBuilder();
      for (String key : serialized.getUserPropertiesMap().keySet()) {
        if (PROPAGATION_KEY_BASE64.equalsIgnoreCase(key)) {
          builder.removeUserProperties(key);
        }
      }
      builder.putUserProperties(PROPAGATION_KEY_BASE64, encoded);
      if (builder.getUserPropertiesCount() > MAX_USER_PROPERTIES) {
        return serialized;
      }
      // SendMessageActivity counts tag and keys against the byte limit, but not the map size.
      SystemProperties system = serialized.getSystemProperties();
      long available = MAX_PROPERTY_BYTES - utf8Bytes(system.getTag());
      for (String key : system.getKeysList()) {
        available -= utf8Bytes(key);
      }
      long headers = headerBytes(serialized.getUserPropertiesMap(), encoded);
      if (headers > available) {
        return serialized;
      }
      apache.rocketmq.v2.Message result = builder.build();
      // submit drains the saved point. Concurrent retries must not submit it twice.
      synchronized (point) {
        point.submit(AgentTracer.get().getDataStreamsMonitoring(), null, headers);
      }
      return result;
    }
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
                  message.getBody().remaining() + headerBytes(message.getProperties())));
    } catch (Throwable failure) {
      LOG.debug("Unable to checkpoint RocketMQ delivery", failure);
    }
  }

  private RocketMqDataStreams() {}
}
