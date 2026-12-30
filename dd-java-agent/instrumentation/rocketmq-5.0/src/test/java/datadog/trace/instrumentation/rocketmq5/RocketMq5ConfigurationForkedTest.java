package datadog.trace.instrumentation.rocketmq5;

import static org.junit.jupiter.api.Assertions.assertFalse;

import datadog.trace.test.junit.utils.config.WithConfig;
import org.junit.jupiter.api.Test;

class RocketMq5ConfigurationForkedTest {
  @Test
  @WithConfig(key = "trace.rocketmq-5.0.enabled", value = "false")
  void versionNameDisablesEveryPath() {
    assertAllDisabled();
  }

  @Test
  @WithConfig(key = "trace.rocketmq5.enabled", value = "false")
  void simpleConsumerAliasDisablesEveryPath() {
    assertAllDisabled();
  }

  @Test
  @WithConfig(key = "trace.rocketmq-client-java.enabled", value = "false")
  void clientAliasDisablesEveryPath() {
    assertAllDisabled();
  }

  private static void assertAllDisabled() {
    assertFalse(new ConsumerImplInstrumentation().isEnabled());
    assertFalse(new ConsumeServiceInstrumentation().isEnabled());
    assertFalse(new MessageImplInstrumentation().isEnabled());
    assertFalse(new PublishingMessageInstrumentation().isEnabled());
  }
}
