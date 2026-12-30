package datadog.trace.instrumentation.rocketmq;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static datadog.trace.instrumentation.rocketmq.RocketMqDecorator.ROCKETMQ;

import datadog.trace.api.datastreams.AgentDataStreamsMonitoring;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.messaging.MessageCheckpoint;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageAccessor;
import org.apache.rocketmq.common.message.MessageBatch;
import org.apache.rocketmq.common.message.MessageDecoder;

/** The synchronous SDK send loop owns compression and retries, even for async sends. */
public final class RocketMqSendState {
  private static final ThreadLocal<RocketMqSendState> CURRENT = new ThreadLocal<>();
  // The client cannot see broker additions such as region, cluster, trace flags and property CRC.
  private static final int BROKER_PROPERTY_RESERVE = 1024;
  // MessageDecoder.encodeMessage writes five ints and a signed short per record.
  private static final int RECORD_HEADER_BYTES = 5 * Integer.BYTES + Short.BYTES;
  // Reserve the maximum Base64 pathway length plus both SDK property separators.
  private static final int PATHWAY_BYTES = PROPAGATION_KEY_BASE64.length() + 64 + 2;

  private final RocketMqSendState previous;
  private final Message message;
  private final int size;
  private final String original;
  private Map<String, String> variants;
  private boolean recorded;
  private boolean skipped;
  private PreparedBatch batch;

  private RocketMqSendState(RocketMqSendState previous, Message message) {
    this.previous = previous;
    this.message = message;
    size = bodySize(message);
    original = message.getProperty(PROPAGATION_KEY_BASE64);
  }

  public static RocketMqSendState enter(Message message) {
    if (!traceConfig().isDataStreamsEnabled()
        || message == null
        || message instanceof MessageBatch) {
      return null;
    }
    RocketMqSendState current = CURRENT.get();
    // sendDefaultImpl calls sendKernelImpl once per attempt. Explicit queues skip sendDefaultImpl.
    if (current != null && current.message == message) {
      return null;
    }
    RocketMqSendState state = new RocketMqSendState(current, message);
    CURRENT.set(state);
    return state;
  }

  public void close() {
    if (previous == null) {
      CURRENT.remove();
    } else {
      CURRENT.set(previous);
    }
    if (batch != null) {
      if (message.getBody() == batch.encoded) {
        message.setBody(batch.original);
      }
    } else if (recorded) {
      restore();
    }
  }

  /** Only the canonical key goes on the wire. Restore forwarded headers after the last retry. */
  static void inject(Message message, String encoded) {
    RocketMqSendState state = CURRENT.get();
    if (state != null && state.message == message && state.recorded) {
      state.putPathway(encoded);
    }
  }

  private void putPathway(String encoded) {
    Map<String, String> properties = message.getProperties();
    if (properties != null) {
      for (Map.Entry<String, String> entry : properties.entrySet()) {
        String key = entry.getKey();
        if (PROPAGATION_KEY_BASE64.equalsIgnoreCase(key) && !PROPAGATION_KEY_BASE64.equals(key)) {
          if (variants == null) {
            variants = new HashMap<>();
          }
          variants.put(key, entry.getValue());
        }
      }
      if (variants != null) {
        for (String key : variants.keySet()) {
          MessageAccessor.clearProperty(message, key);
        }
      }
    }
    MessageAccessor.putProperty(message, PROPAGATION_KEY_BASE64, encoded);
  }

  private void restore() {
    if (variants != null) {
      message.getProperties().putAll(variants);
    }
    if (original == null) {
      MessageAccessor.clearProperty(message, PROPAGATION_KEY_BASE64);
    } else {
      MessageAccessor.putProperty(message, PROPAGATION_KEY_BASE64, original);
    }
  }

  static int bodySize(Message message) {
    byte[] body = message.getBody();
    return body == null ? 0 : body.length;
  }

  private static DataStreamsContext outbound(Message message, int size) {
    return DataStreamsContext.create(
        DataStreamsTags.createBounded(ROCKETMQ, OUTBOUND, message.getTopic(), null), 0, size);
  }

  static DataStreamsContext checkpoint(Message message) {
    if (!traceConfig().isDataStreamsEnabled()) {
      return null;
    }
    RocketMqSendState state = CURRENT.get();
    if (message instanceof MessageBatch) {
      if (state != null && state.message == message && state.batch != null) {
        state.batch.apply(message);
      }
      return null;
    }
    // Only the matching SDK send loop can restore the properties after the final attempt.
    if (state == null || state.message != message || state.skipped) {
      return null;
    }
    // Trace headers are written per attempt. A retry can carry more properties than the first.
    int available = Short.MAX_VALUE - BROKER_PROPERTY_RESERVE;
    if (state.recorded) {
      if (!propertiesFit(message, available)) {
        state.restore();
        state.skipped = true;
      }
      return null;
    }
    if (!propertiesFit(message, available - PATHWAY_BYTES)) {
      state.skipped = true;
      return null;
    }
    state.recorded = true;
    return outbound(message, state.size);
  }

  public static RocketMqSendState enterBatch(MessageBatch message, PreparedBatch batch) {
    if (batch == null) {
      return null;
    }
    RocketMqSendState state = new RocketMqSendState(CURRENT.get(), message);
    state.batch = batch;
    CURRENT.set(state);
    return state;
  }

  private static boolean propertiesFit(Message message, int budget) {
    // ASCII separators and at most three UTF-8 bytes per UTF-16 code unit. Only serialize
    // near the limit, so normal sends don't need an additional copy of all properties.
    long upperBound = 0;
    if (message.getProperties() != null) {
      for (Map.Entry<String, String> entry : message.getProperties().entrySet()) {
        if (entry.getValue() != null) {
          upperBound += 3L * (entry.getKey().length() + (long) entry.getValue().length()) + 2;
          if (upperBound > budget) {
            return propertyBytes(message) <= budget;
          }
        }
      }
    }
    return true;
  }

  private static int propertyBytes(Message message) {
    return MessageDecoder.messageProperties2String(message.getProperties())
        .getBytes(StandardCharsets.UTF_8)
        .length;
  }

  /** The broker merges the final envelope properties into each record before writing a short. */
  public static final class PreparedBatch {
    private final byte[] original;
    private final byte[] snapshot;
    private final List<MessageCheckpoint> points = new ArrayList<>();
    private final int maxChildBytes;
    private byte[] encoded;
    private boolean skipped;

    private PreparedBatch(byte[] original, int maxChildBytes) {
      this.original = original;
      this.maxChildBytes = maxChildBytes;
      // An earlier send hook can redact the SDK buffer in place, including on retries.
      snapshot = original.clone();
    }

    private void apply(Message envelope) {
      if (skipped) {
        return;
      }
      if (envelope.getBody() != original
          || !propertiesFit(envelope, Short.MAX_VALUE - BROKER_PROPERTY_RESERVE - maxChildBytes)
          || !Arrays.equals(original, snapshot)) {
        skipped = true;
        return;
      }
      envelope.setBody(encoded);
      if (!points.isEmpty()) {
        AgentDataStreamsMonitoring monitoring = AgentTracer.get().getDataStreamsMonitoring();
        long envelopeBytes = MessageCheckpoint.headerBytes(envelope.getProperties());
        for (MessageCheckpoint point : points) {
          point.submit(monitoring, null, envelopeBytes);
        }
        points.clear();
      }
    }
  }

  /** Keep the SDK's validated bytes until trace injection reveals the actual envelope size. */
  public static PreparedBatch prepareBatch(MessageBatch messages, int limit) {
    int maxChildBytes = 0;
    long remaining = limit;
    for (Message message : messages) {
      int bytes = propertyBytes(message);
      if (bytes > Short.MAX_VALUE - BROKER_PROPERTY_RESERVE - PATHWAY_BYTES) {
        return null;
      }
      maxChildBytes = Math.max(maxChildBytes, bytes + PATHWAY_BYTES);
      remaining -= (long) RECORD_HEADER_BYTES + bodySize(message) + bytes + PATHWAY_BYTES;
      if (remaining < 0) {
        return null;
      }
    }
    PreparedBatch batch = new PreparedBatch(messages.getBody(), maxChildBytes);
    AgentDataStreamsMonitoring monitoring = AgentTracer.get().getDataStreamsMonitoring();
    AgentSpan span = activeSpan();
    PathwayContext active = span == null ? null : span.spanContext().getPathwayContext();
    PathwayContext parent = active == null ? null : active.fork();
    RocketMqSendState head = null;
    try {
      // RocketMQ requires all messages in a batch to have the same topic.
      DataStreamsTags tags = null;
      for (Message message : messages) {
        if (tags == null) {
          tags = DataStreamsTags.createBounded(ROCKETMQ, OUTBOUND, message.getTopic(), null);
        }
        RocketMqSendState state = new RocketMqSendState(head, message);
        PathwayContext pathway = parent == null ? monitoring.newPathwayContext() : parent.fork();
        DataStreamsContext dsm = DataStreamsContext.create(tags, 0, state.size);
        MessageCheckpoint point = new MessageCheckpoint();
        String encoded = point.encode(pathway, dsm);
        if (encoded == null) {
          return null;
        }
        head = state;
        state.putPathway(encoded);
        point.setRecordHeaders(message.getProperties());
        batch.points.add(point);
      }
      batch.encoded = messages.encode();
      return batch.encoded.length <= limit ? batch : null;
    } catch (Throwable ignored) {
      return null;
    } finally {
      for (RocketMqSendState state = head; state != null; state = state.previous) {
        try {
          state.restore();
        } catch (Throwable ignored) {
          // A read-only properties map must not prevent restoration of other records.
        }
      }
    }
  }
}
