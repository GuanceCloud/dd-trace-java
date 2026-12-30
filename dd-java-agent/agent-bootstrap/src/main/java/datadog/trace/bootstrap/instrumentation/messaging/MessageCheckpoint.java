package datadog.trace.bootstrap.instrumentation.messaging;

import static datadog.trace.api.DDTags.PATHWAY_HASH;
import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;

import datadog.trace.api.datastreams.AgentDataStreamsMonitoring;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.api.datastreams.StatsPoint;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Consumer;

/** Hold a send checkpoint until its own propagation header and final message size are known. */
public final class MessageCheckpoint implements Consumer<StatsPoint> {
  private StatsPoint point;
  private long recordHeaderBytes;

  /** Batch records have their own headers in addition to the shared envelope. */
  public void setRecordHeaders(Map<String, String> properties) {
    recordHeaderBytes = headerBytes(properties);
  }

  @Override
  public void accept(StatsPoint point) {
    this.point = point;
  }

  /** Concurrent sends can share a pathway. Encode the hash belonging to this send. */
  public String encode(PathwayContext pathway, DataStreamsContext context) throws IOException {
    synchronized (pathway) {
      pathway.setCheckpoint(context, this);
      return pathway.encode();
    }
  }

  /** Publish the original timing and hashes, adding headers only once, before enqueueing. */
  public void submit(AgentDataStreamsMonitoring monitoring, AgentSpan span, long headerBytes) {
    StatsPoint saved = point;
    if (saved == null) {
      return;
    }
    point = null;
    monitoring.add(
        new StatsPoint(
            saved.getTags(),
            saved.getHash(),
            saved.getParentHash(),
            saved.getAggregationHash(),
            saved.getTimestampNanos(),
            saved.getPathwayLatencyNano(),
            saved.getEdgeLatencyNano(),
            saved.getPayloadSizeBytes() + recordHeaderBytes + headerBytes,
            saved.getServiceNameOverride()));
    if (span != null && saved.getHash() != 0) {
      span.setTag(PATHWAY_HASH, Long.toUnsignedString(saved.getHash()));
    }
  }

  /** Logical message headers count UTF-8 keys and values, without transport framing. */
  public static long headerBytes(Map<String, String> properties) {
    return headerBytes(properties, null);
  }

  /** Account for replacement when the SDK only adds the pathway at serialization time. */
  public static long headerBytes(Map<String, String> properties, String replacement) {
    long size = replacement == null ? 0 : PROPAGATION_KEY_BASE64.length() + replacement.length();
    if (properties != null) {
      for (Map.Entry<String, String> entry : properties.entrySet()) {
        String key = entry.getKey();
        if (replacement == null || !PROPAGATION_KEY_BASE64.equalsIgnoreCase(key)) {
          size += utf8Bytes(key) + utf8Bytes(entry.getValue());
        }
      }
    }
    return size;
  }

  public static long utf8Bytes(String value) {
    if (value == null) {
      return 0;
    }
    for (int i = 0; i < value.length(); i++) {
      if (value.charAt(i) > 127) {
        return value.getBytes(StandardCharsets.UTF_8).length;
      }
    }
    return value.length();
  }
}
