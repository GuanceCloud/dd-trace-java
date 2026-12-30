package datadog.trace.instrumentation.pulsar;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;

import datadog.trace.api.datastreams.AgentDataStreamsMonitoring;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.impl.ClientCnx;
import org.apache.pulsar.client.impl.ConnectionHandler;
import org.apache.pulsar.client.impl.MessageImpl;
import org.apache.pulsar.client.impl.ProducerImpl;
import org.apache.pulsar.common.api.proto.KeyValue;
import org.apache.pulsar.common.api.proto.MessageMetadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class PulsarDataStreams {
  private static final Logger LOG = LoggerFactory.getLogger(PulsarDataStreams.class);
  private static final String TYPE = "pulsar";

  // Producer metadata (sequence, timestamp, schema and framing) is finalized after sendAsync.
  private static final int SDK_RESERVE = 1024;
  // A protobuf KeyValue with ASCII key/value and one-byte tags and lengths for all three fields.
  private static final int PROPERTY_RESERVE = PROPAGATION_KEY_BASE64.length() + 64 + 6;
  private static final Method SIZE_LIMIT = sizeLimit();

  private PulsarDataStreams() {}

  /** New clients negotiate the limit per connection. Older clients keep it on ClientCnx. */
  private static Method sizeLimit() {
    try {
      try {
        return ConnectionHandler.class.getMethod("getMaxMessageSize");
      } catch (NoSuchMethodException olderClient) {
        Method method = ClientCnx.class.getMethod("getMaxMessageSize");
        return Modifier.isStatic(method.getModifiers()) ? method : null;
      }
    } catch (ReflectiveOperationException | SecurityException unavailable) {
      return null;
    }
  }

  private static boolean fits(ProducerImpl<?> producer, MessageMetadata metadata, int size)
      throws ReflectiveOperationException {
    if (SIZE_LIMIT == null || size < 0) {
      return false;
    }
    boolean global = Modifier.isStatic(SIZE_LIMIT.getModifiers());
    Object receiver = global ? null : producer == null ? null : producer.getConnectionHandler();
    if (!global && receiver == null) {
      return false;
    }
    int limit = (int) SIZE_LIMIT.invoke(receiver);
    long available = (long) limit - size - SDK_RESERVE;
    if (available < PROPERTY_RESERVE) {
      return false;
    }
    String name = producer == null ? null : producer.getProducerName();
    if (name != null) {
      available -= 3L * name.length();
    }
    int matches = 0;
    for (int i = 0; i < metadata.getPropertiesCount(); i++) {
      if (PROPAGATION_KEY_BASE64.equalsIgnoreCase(metadata.getPropertyAt(i).getKey())) {
        matches++;
      }
    }
    // Updating an existing nested KeyValue does not invalidate its parent's cached size.
    // Measure a snapshot in that case. Adding a new property invalidates the cache itself.
    MessageMetadata measured = matches == 0 ? metadata : new MessageMetadata().copyFrom(metadata);
    return measured.getSerializedSize()
        <= available - (long) Math.max(matches, 1) * PROPERTY_RESERVE;
  }

  static void produce(AgentSpan span, PulsarRequest request, ProducerImpl<?> producer, int size) {
    if (!traceConfig().isDataStreamsEnabled() || !(request.getMessage() instanceof MessageImpl)) {
      return;
    }
    try {
      MessageMetadata metadata = ((MessageImpl<?>) request.getMessage()).getMessageBuilder();
      if (!fits(producer, metadata, size)) {
        return;
      }
      // This runs once per logical message, before compression and client-side batching.
      DataStreamsContext dsm =
          DataStreamsContext.create(
              DataStreamsTags.createBounded(TYPE, OUTBOUND, request.getDestination(), null),
              0,
              size);
      AgentDataStreamsMonitoring monitoring = AgentTracer.get().getDataStreamsMonitoring();
      PathwayContext pathway = span.spanContext().getPathwayContext();
      if (pathway == null) {
        return;
      }
      String encoded;
      // Sibling spans may share a pathway. Encode the hash belonging to this particular send.
      synchronized (pathway) {
        monitoring.setCheckpoint(span, dsm);
        encoded = pathway.encode();
      }
      if (encoded != null) {
        putPathway(metadata, encoded);
      }
    } catch (Throwable error) {
      LOG.debug("Unable to checkpoint Pulsar send", error);
    }
  }

  private static void putPathway(MessageMetadata metadata, String encoded) {
    // A forwarded message can already have the upstream pathway property.
    boolean found = false;
    for (int i = 0; i < metadata.getPropertiesCount(); i++) {
      KeyValue property = metadata.getPropertyAt(i);
      if (PROPAGATION_KEY_BASE64.equalsIgnoreCase(property.getKey())) {
        property.setKey(PROPAGATION_KEY_BASE64).setValue(encoded);
        found = true;
      }
    }
    if (!found) {
      metadata.addProperty().setKey(PROPAGATION_KEY_BASE64).setValue(encoded);
    }
  }

  static void consume(AgentSpan span, Message<?> message, String subscription) {
    try {
      DataStreamsTags tags =
          DataStreamsTags.createBounded(TYPE, INBOUND, message.getTopicName(), subscription);
      long published = message.getPublishTime();
      long start = published > 0 && published <= System.currentTimeMillis() ? published : 0;
      AgentTracer.get()
          .getDataStreamsMonitoring()
          .setCheckpoint(span, DataStreamsContext.create(tags, start, message.size()));
    } catch (Throwable error) {
      LOG.debug("Unable to checkpoint Pulsar delivery", error);
    }
  }
}
