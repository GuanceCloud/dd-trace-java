package datadog.trace.api;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.Charset;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class HeaderTagDecoderTest {
  @TableTest({
    "Scenario         | Input                | Expected      ",
    "UTF-8 escape     | '%E4%B8%AD%E6%96%87' | 中文          ",
    "Chinese string   | 中文                 | 中文          ",
    "literal plus     | 'a+b'                | 'a+b'         ",
    "single pass      | '%25E4%25B8%25AD'    | '%E4%B8%AD'   ",
    "invalid UTF-8    | '%D6%D0%CE%C4'       | '%D6%D0%CE%C4'",
    "truncated UTF-8  | '%E4%B8'             | '%E4%B8'      ",
    "malformed escape | '%E4%B8%AD%xx'       | '%E4%B8%AD%xx'",
    "truncated escape | '%E4%B8%AD%'         | '%E4%B8%AD%'  ",
    "empty            | ''                   | ''            ",
    "null             |                      |               "
  })
  void decodeUtf8(String input, String expected) {
    assertEquals(expected, new HeaderTagDecoder(true, "UTF-8", emptyMap()).decode("any", input));
  }

  @Test
  void recoverContainerBytesAndRespectCaseInsensitiveMapping() {
    HeaderTagDecoder decoder = new HeaderTagDecoder(true, "UTF-8", singletonMap("X-GBK", "GBK"));
    assertEquals("中文", decoder.decode("any", new String("中文".getBytes(UTF_8), ISO_8859_1)));
    assertEquals("中文", decoder.decode("x-gbk", "%D6%D0%CE%C4"));
    assertEquals(
        "中文",
        decoder.decode("X-GBK", new String("中文".getBytes(Charset.forName("GBK")), ISO_8859_1)));
    assertEquals("é", decoder.decode("any", "é"));
  }

  @Test
  void configuredDefaultAndInvalidConfigurationFallback() {
    assertEquals("中文", new HeaderTagDecoder(true, "GBK", emptyMap()).decode("any", "%D6%D0%CE%C4"));
    HeaderTagDecoder decoder =
        new HeaderTagDecoder(true, "invalid-charset", singletonMap("x-name", "bad-charset"));
    assertEquals("中文", decoder.decode("x-name", "%E4%B8%AD%E6%96%87"));
  }

  @Test
  void disabledPreservesInput() {
    HeaderTagDecoder decoder = new HeaderTagDecoder(false, "GBK", emptyMap());
    assertFalse(decoder.isEnabled());
    assertEquals("%D6%D0%CE%C4+a", decoder.decode("any", "%D6%D0%CE%C4+a"));
  }

  @Test
  void configurationIsLoadedThroughConfigProvider() {
    Properties properties = new Properties();
    properties.setProperty("trace.header.tags.decoding.enabled", "true");
    properties.setProperty("trace.header.tags.encoding", "GBK");
    properties.setProperty("trace.header.tags.encoding.mapping", "X-Name:UTF-8");
    HeaderTagDecoder decoder = Config.get(properties).getHeaderTagDecoder();
    assertTrue(decoder.isEnabled());
    assertEquals("中文", decoder.decode("other", "%D6%D0%CE%C4"));
    assertEquals("中文", decoder.decode("x-name", "%E4%B8%AD%E6%96%87"));
  }
}
