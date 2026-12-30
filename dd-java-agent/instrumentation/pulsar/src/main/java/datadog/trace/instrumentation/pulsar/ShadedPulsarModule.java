package datadog.trace.instrumentation.pulsar;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.InstrumenterModule;
import java.util.HashMap;
import java.util.Map;

/** Pulsar 5 relocates client internals and wire types but keeps the public API unchanged. */
@AutoService(InstrumenterModule.class)
public final class ShadedPulsarModule extends PulsarModule {
  private static final String PREFIX = "org.apache.pulsar.shade.";

  public ShadedPulsarModule() {
    super(PREFIX + IMPL);
  }

  @Override
  public String muzzleDirective() {
    return "pulsar-shaded";
  }

  @Override
  public Map<String, String> adviceShading() {
    Map<String, String> relocations = new HashMap<>();
    relocations.put(IMPL, PREFIX + IMPL);
    relocations.put("org.apache.pulsar.common.", PREFIX + "org.apache.pulsar.common.");
    return relocations;
  }
}
