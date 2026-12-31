package datadog.trace.instrumentation.pulsar;

import static datadog.context.propagation.Propagators.defaultPropagator;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;

import datadog.trace.api.datastreams.AgentDataStreamsMonitoring;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.messaging.MessageCheckpoint;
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

  private static long availableBytes(ProducerImpl<?> producer, int size)
      throws ReflectiveOperationException {
    if (SIZE_LIMIT == null || size < 0) {
      return 0;
    }
    boolean global = Modifier.isStatic(SIZE_LIMIT.getModifiers());
    Object receiver = global ? null : producer == null ? null : producer.getConnectionHandler();
    if (!global && receiver == null) {
      return 0;
    }
    String name = producer == null ? null : producer.getProducerName();
    return (int) SIZE_LIMIT.invoke(receiver)
        - (long) size
        - SDK_RESERVE
        - (name == null ? 0 : 3L * name.length());
  }

  static void produce(AgentSpan span, PulsarRequest request, ProducerImpl<?> producer, int size) {
    if (!(request.getMessage() instanceof MessageImpl)) {
      return;
    }
    try {
      MessageMetadata metadata = ((MessageImpl<?>) request.getMessage()).getMessageBuilder();
      // Stage trace headers too. A partial injection can push a valid send over the SDK limit.
      long available = availableBytes(producer, size) - metadata.getSerializedSize();
      if (available <= 0) {
        return;
      }
      MessageMetadata trace = new MessageMetadata();
      defaultPropagator()
          .inject(
              span,
              trace,
              (headers, key, value) -> headers.addProperty().setKey(key).setValue(value));
      available -= trace.getSerializedSize();
      if (available < 0) {
        return;
      }
      for (int i = 0; i < trace.getPropertiesCount(); i++) {
        metadata.addProperty().copyFrom(trace.getPropertyAt(i));
      }
      if (!traceConfig().isDataStreamsEnabled()) {
        return;
      }
      int matches = 0;
      for (int i = 0; i < metadata.getPropertiesCount(); i++) {
        if (PROPAGATION_KEY_BASE64.equalsIgnoreCase(metadata.getPropertyAt(i).getKey())) {
          matches++;
        }
      }
      if (available < (long) Math.max(matches, 1) * PROPERTY_RESERVE) {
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
      MessageCheckpoint point = new MessageCheckpoint();
      String encoded = point.encode(pathway, dsm);
      if (encoded != null) {
        putPathway(metadata, encoded);
        point.submit(monitoring, span, headerBytes(metadata));
      }
    } catch (Throwable error) {
      LOG.debug("Unable to checkpoint Pulsar send", error);
    }
  }

  // The properties map collapses duplicate keys. Count every entry in the encoded metadata.
  private static long headerBytes(MessageMetadata metadata) {
    long bytes = 0;
    for (int i = 0; i < metadata.getPropertiesCount(); i++) {
      KeyValue property = metadata.getPropertyAt(i);
      bytes +=
          MessageCheckpoint.utf8Bytes(property.getKey())
              + MessageCheckpoint.utf8Bytes(property.getValue());
    }
    return bytes;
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

  static void consume(
      AgentSpan span, AgentSpanContext extracted, Message<?> message, String subscription) {
    try {
      // RESTART and IGNORE discard the remote trace parent, but the message still carries DSM.
      PathwayContext incoming = extracted == null ? null : extracted.getPathwayContext();
      if (incoming != null && incoming.isStarted()) {
        span.spanContext().setPathwayContext(incoming);
      }
      DataStreamsTags tags =
          DataStreamsTags.createBounded(TYPE, INBOUND, message.getTopicName(), subscription);
      long published = message.getPublishTime();
      long start = published > 0 && published <= System.currentTimeMillis() ? published : 0;
      // A batch shares the outer builder. The SDK exposes each record's own properties separately.
      MessageMetadata metadata =
          message instanceof MessageImpl ? ((MessageImpl<?>) message).getMessageBuilder() : null;
      long headers =
          metadata == null || metadata.hasNumMessagesInBatch()
              ? MessageCheckpoint.headerBytes(message.getProperties())
              : headerBytes(metadata);
      AgentTracer.get()
          .getDataStreamsMonitoring()
          .setCheckpoint(span, DataStreamsContext.create(tags, start, message.size() + headers));
    } catch (Throwable error) {
      LOG.debug("Unable to checkpoint Pulsar delivery", error);
    }
  }
}
