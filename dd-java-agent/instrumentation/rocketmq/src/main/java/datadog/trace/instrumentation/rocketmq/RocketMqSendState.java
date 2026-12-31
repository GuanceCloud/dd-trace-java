package datadog.trace.instrumentation.rocketmq;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static datadog.trace.instrumentation.rocketmq.RocketMqDecorator.ROCKETMQ;

import datadog.trace.api.datastreams.AgentDataStreamsMonitoring;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.messaging.MessageCheckpoint;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageBatch;

/** The synchronous SDK send loop owns compression and retries, even for async sends. */
public final class RocketMqSendState {
  private static final ThreadLocal<RocketMqSendState> CURRENT = new ThreadLocal<>();
  // Allow for broker-side record framing, system properties and the pathway header.
  private static final int RESERVE = 1024;
  private static final int DEFAULT_LIMIT = 4 << 20;

  private final RocketMqSendState previous;
  private final Message message;
  private final int originalSize;
  private int depth = 1;
  private String encoded;
  private Map<String, String> forwarded;

  private RocketMqSendState(RocketMqSendState previous, Message message) {
    this.previous = previous;
    this.message = message;
    originalSize = bodySize(message);
  }

  public static RocketMqSendState current(Message message) {
    RocketMqSendState state = CURRENT.get();
    return state != null && state.message == message ? state : null;
  }

  public static RocketMqSendState enter(Message message) {
    if (message == null || !traceConfig().isDataStreamsEnabled()) {
      return null;
    }
    // Explicit queues bypass sendDefaultImpl. Otherwise each kernel call is a retry of this send.
    RocketMqSendState state = current(message);
    if (state != null) {
      state.depth++;
      return state;
    }
    state = new RocketMqSendState(CURRENT.get(), message);
    CURRENT.set(state);
    return state;
  }

  public void close() {
    if (--depth == 0) {
      if (previous == null) {
        CURRENT.remove();
      } else {
        CURRENT.set(previous);
      }
    }
    // Restore only our keys. Other hooks may have changed business properties during the attempt.
    if (forwarded != null) {
      Map<String, String> properties = message.getProperties();
      properties.remove(PROPAGATION_KEY_BASE64);
      properties.putAll(forwarded);
      forwarded = null;
    }
  }

  static int bodySize(Message message) {
    byte[] body = message.getBody();
    return body == null ? 0 : body.length;
  }

  private static long propertyBytes(Message message) {
    Map<String, String> properties = message.getProperties();
    return MessageCheckpoint.headerBytes(properties) + 2L * properties.size();
  }

  private boolean fits(int limit) {
    long envelope = propertyBytes(message) + RESERVE;
    if (envelope > Short.MAX_VALUE) {
      return false;
    }
    long total = bodySize(message);
    long overhead = envelope + MessageCheckpoint.utf8Bytes(message.getTopic());
    if (message instanceof MessageBatch) {
      // Classic brokers expand the compact batch, merging the envelope into every record.
      for (Message child : (MessageBatch) message) {
        if (propertyBytes(child) + envelope > Short.MAX_VALUE) {
          return false;
        }
        for (String key : child.getProperties().keySet()) {
          if (PROPAGATION_KEY_BASE64.equalsIgnoreCase(key)) {
            return false; // A shared header cannot replace a forwarded record's own pathway.
          }
        }
        total += overhead;
      }
    } else {
      total += overhead;
    }
    return total <= Math.min(DEFAULT_LIMIT, limit);
  }

  /** Run after all send hooks, when the final properties and compressed body are available. */
  public void checkpoint(AgentSpan span, int limit) throws IOException {
    if (span == null || !fits(limit)) {
      return;
    }
    boolean batch = message instanceof MessageBatch;
    MessageCheckpoint point = null;
    if (encoded == null) {
      PathwayContext pathway = span.spanContext().getPathwayContext();
      if (pathway == null) {
        return;
      }
      DataStreamsTags tags =
          DataStreamsTags.createBounded(ROCKETMQ, OUTBOUND, message.getTopic(), null);
      point = new MessageCheckpoint();
      encoded = point.encode(pathway, DataStreamsContext.create(tags, 0, batch ? 0 : originalSize));
      if (encoded == null) {
        return;
      }
    }
    Map<String, String> properties = message.getProperties();
    forwarded = Collections.emptyMap();
    for (Map.Entry<String, String> entry : properties.entrySet()) {
      if (PROPAGATION_KEY_BASE64.equalsIgnoreCase(entry.getKey())) {
        if (forwarded.isEmpty()) {
          forwarded = new HashMap<>();
        }
        forwarded.put(entry.getKey(), entry.getValue());
      }
    }
    if (!forwarded.isEmpty()) {
      properties.keySet().removeAll(forwarded.keySet());
    }
    properties.put(PROPAGATION_KEY_BASE64, encoded);
    if (point == null) {
      return; // Retry uses the same header without another checkpoint.
    }
    AgentDataStreamsMonitoring monitoring = AgentTracer.get().getDataStreamsMonitoring();
    long headers = MessageCheckpoint.headerBytes(properties);
    if (batch) {
      for (Message child : (MessageBatch) message) {
        point.submit(
            monitoring,
            null,
            headers + bodySize(child) + MessageCheckpoint.headerBytes(child.getProperties()));
      }
    } else {
      point.submit(monitoring, span, headers);
    }
  }
}
