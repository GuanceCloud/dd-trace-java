package datadog.trace.instrumentation.pulsar;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.AdviceShader;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@AutoService(InstrumenterModule.class)
public class PulsarModule extends InstrumenterModule.Tracing {
  static final String IMPL = "org.apache.pulsar.client.impl.";
  private final String impl;

  public PulsarModule() {
    this(IMPL);
  }

  protected PulsarModule(String impl) {
    super("pulsar");
    this.impl = impl;
  }

  @Override
  public String muzzleDirective() {
    return "pulsar";
  }

  @Override
  public List<Instrumenter> typeInstrumentations() {
    return Arrays.asList(
        new ProducerImplInstrumentation(impl),
        new SendCallbackInstrumentation(impl),
        new ConsumerImplInstrumentation(impl),
        new MessageListenerInstrumentation(impl));
  }

  @Override
  public Map<String, String> contextStore() {
    Map<String, String> stores = new HashMap<>();
    stores.put(impl + "ProducerImpl", helper("ProducerData"));
    stores.put(impl + "SendCallback", helper("SendCompletion"));
    stores.put("org.apache.pulsar.client.api.Consumer", helper("ConsumerData"));
    return stores;
  }

  // The shaded module injects helpers under unique names, including context-store values.
  private String helper(String name) {
    String type = packageName + "." + name;
    AdviceShader shader = AdviceShader.with(adviceShading());
    return shader == null ? type : shader.uniqueHelper(type);
  }
}
