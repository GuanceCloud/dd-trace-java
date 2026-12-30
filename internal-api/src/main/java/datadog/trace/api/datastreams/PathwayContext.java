package datadog.trace.api.datastreams;

import java.io.IOException;
import java.util.function.Consumer;

public interface PathwayContext {
  String PROPAGATION_KEY_BASE64 = "dd-pathway-ctx-base64";
  String DATADOG_KEY = "_datadog";

  boolean isStarted();

  long getHash();

  /** Snapshot timing and loop-protection state for an independent branch of a message batch. */
  default PathwayContext fork() {
    return null;
  }

  void setCheckpoint(DataStreamsContext context, Consumer<StatsPoint> pointConsumer);

  void saveStats(StatsPoint point);

  StatsPoint getSavedStats();

  String encode() throws IOException;
}
