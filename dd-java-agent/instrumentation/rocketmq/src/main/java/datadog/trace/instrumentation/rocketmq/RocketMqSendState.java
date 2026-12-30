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
import datadog.trace.api.datastreams.StatsPoint;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import java.nio.charset.StandardCharsets;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageAccessor;
import org.apache.rocketmq.common.message.MessageBatch;
import org.apache.rocketmq.common.message.MessageDecoder;

/** The synchronous SDK send loop owns compression and retries, even for async sends. */
public final class RocketMqSendState {
  private static final ThreadLocal<RocketMqSendState> CURRENT = new ThreadLocal<>();
  private static final ThreadLocal<Integer> BATCH_LIMIT = new ThreadLocal<>();
  // MessageDecoder.encodeMessage writes five ints and a signed short per record.
  private static final int RECORD_HEADER_BYTES = 5 * Integer.BYTES + Short.BYTES;
  // Reserve the maximum Base64 pathway length plus both SDK property separators.
  private static final int PATHWAY_BYTES = PROPAGATION_KEY_BASE64.length() + 64 + 2;

  private final RocketMqSendState previous;
  private final Message message;
  private final int size;
  private final String original;
  private boolean recorded;
  private StatsPoint pending;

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
    if (recorded) {
      restore();
    }
  }

  private void restore() {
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
        DataStreamsTags.create(ROCKETMQ, OUTBOUND, message.getTopic()), 0, size);
  }

  static DataStreamsContext checkpoint(Message message) {
    if (!traceConfig().isDataStreamsEnabled() || message instanceof MessageBatch) {
      return null;
    }
    RocketMqSendState state = CURRENT.get();
    if (state == null || state.message != message) {
      return outbound(message, bodySize(message));
    }
    if (state.recorded) {
      return null;
    }
    state.recorded = true;
    return outbound(message, state.size);
  }

  public static Integer beginBatch(int limit) {
    Integer previous = BATCH_LIMIT.get();
    BATCH_LIMIT.set(limit);
    return previous;
  }

  public static void endBatch(Integer previous) {
    if (previous == null) {
      BATCH_LIMIT.remove();
    } else {
      BATCH_LIMIT.set(previous);
    }
  }

  /** Check the entire batch before changing any properties or advancing the active pathway. */
  private static boolean fitsBatch(MessageBatch messages, long remaining) {
    for (Message message : messages) {
      String properties = MessageDecoder.messageProperties2String(message.getProperties());
      int bytes = properties.getBytes(StandardCharsets.UTF_8).length;
      if (bytes > Short.MAX_VALUE - PATHWAY_BYTES) {
        return false;
      }
      remaining -= (long) RECORD_HEADER_BYTES + bodySize(message) + bytes + PATHWAY_BYTES;
      if (remaining < 0) {
        return false;
      }
    }
    return true;
  }

  /** The individual properties are already serialized by the time the send hook sees a batch. */
  public static RocketMqSendState injectBatch(MessageBatch messages) {
    Integer limit = BATCH_LIMIT.get();
    if (limit == null || !fitsBatch(messages, limit)) {
      return null;
    }
    AgentDataStreamsMonitoring monitoring = AgentTracer.get().getDataStreamsMonitoring();
    AgentSpan span = activeSpan();
    RocketMqSendState head = null;
    try {
      // RocketMQ requires all messages in a batch to have the same topic.
      DataStreamsTags tags = null;
      for (Message message : messages) {
        if (tags == null) {
          tags = DataStreamsTags.create(ROCKETMQ, OUTBOUND, message.getTopic());
        }
        RocketMqSendState state = new RocketMqSendState(head, message);
        PathwayContext pathway =
            span == null ? monitoring.newPathwayContext() : span.spanContext().getPathwayContext();
        DataStreamsContext dsm = DataStreamsContext.create(tags, 0, state.size);
        String encoded;
        // Wait for the SDK to encode the batch before reporting its points.
        synchronized (pathway) {
          pathway.setCheckpoint(dsm, point -> state.pending = point);
          encoded = pathway.encode();
        }
        if (encoded != null) {
          MessageAccessor.putProperty(message, PROPAGATION_KEY_BASE64, encoded);
          head = state;
        }
      }
    } catch (Throwable ignored) {
      // Return the partial list so the exit advice can still restore the application messages.
    }
    return head;
  }

  /** Restore in reverse order, including when a batch contains the same instance twice. */
  public void finishBatch(boolean success) {
    for (RocketMqSendState state = this; state != null; state = state.previous) {
      try {
        state.restore();
        if (success && state.pending != null) {
          AgentTracer.get().getDataStreamsMonitoring().add(state.pending);
        }
      } catch (Throwable ignored) {
        // One read-only properties map must not prevent restoration of the remaining messages.
      }
    }
  }
}
