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
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.impl.MessageImpl;
import org.apache.pulsar.common.api.proto.KeyValue;
import org.apache.pulsar.common.api.proto.MessageMetadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class PulsarDataStreams {
  private static final Logger LOG = LoggerFactory.getLogger(PulsarDataStreams.class);
  private static final String TYPE = "pulsar";

  private PulsarDataStreams() {}

  static void produce(AgentSpan span, PulsarRequest request, int size) {
    if (!traceConfig().isDataStreamsEnabled() || !(request.getMessage() instanceof MessageImpl)) {
      return;
    }
    try {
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
        putPathway(((MessageImpl<?>) request.getMessage()).getMessageBuilder(), encoded);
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
