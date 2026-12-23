package datadog.trace.api;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Decodes collected header tags without changing the application request or response. */
public final class HeaderTagDecoder {
  private static final Logger LOG = LoggerFactory.getLogger(HeaderTagDecoder.class);
  private final boolean enabled;
  private final Charset defaultEncoding;
  private final Map<String, Charset> encodings;

  public HeaderTagDecoder(boolean enabled, String encoding, Map<String, String> mappings) {
    this.enabled = enabled;
    this.defaultEncoding = resolve(encoding, UTF_8);
    Map<String, Charset> resolved = new HashMap<>();
    for (Map.Entry<String, String> entry : mappings.entrySet()) {
      resolved.put(
          entry.getKey().trim().toLowerCase(Locale.ROOT),
          resolve(entry.getValue(), defaultEncoding));
    }
    this.encodings = Collections.unmodifiableMap(resolved);
  }

  private static Charset resolve(String name, Charset fallback) {
    try {
      return Charset.forName(name.trim());
    } catch (IllegalArgumentException e) {
      LOG.warn("Invalid header tag encoding '{}'; using {}", name, fallback.name());
      return fallback;
    }
  }

  public boolean isEnabled() {
    return enabled;
  }

  /** Invalid input is retained in full rather than replaced with Unicode replacement characters. */
  public String decode(String header, String value) {
    if (!enabled || value == null || value.isEmpty()) {
      return value;
    }
    Charset encoding = encodings.get(header.toLowerCase(Locale.ROOT));
    if (encoding == null) {
      encoding = defaultEncoding;
    }
    try {
      // Servlet/Netty can expose raw header octets as Latin-1 characters. Only recover them
      // when every character maps losslessly to a byte and those bytes decode strictly.
      String recovered = value;
      boolean nonAscii = false;
      boolean latin1 = true;
      for (int i = 0; i < value.length(); i++) {
        char c = value.charAt(i);
        nonAscii |= c > 127;
        latin1 &= c <= 255;
      }
      if (nonAscii && latin1) {
        recovered = decodeBytes(value.getBytes(ISO_8859_1), encoding);
      }
      if (recovered.indexOf('%') < 0) {
        return recovered;
      }
      // Decode percent escapes once, preserving literal '+' in HTTP header values.
      StringBuilder result = new StringBuilder(recovered.length());
      for (int i = 0; i < recovered.length(); ) {
        if (recovered.charAt(i) != '%') {
          result.append(recovered.charAt(i++));
          continue;
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        while (i < recovered.length() && recovered.charAt(i) == '%') {
          if (i + 2 >= recovered.length()) {
            return value;
          }
          int high = Character.digit(recovered.charAt(i + 1), 16);
          int low = Character.digit(recovered.charAt(i + 2), 16);
          if (high < 0 || low < 0) {
            return value;
          }
          bytes.write((high << 4) | low);
          i += 3;
        }
        result.append(decodeBytes(bytes.toByteArray(), encoding));
      }
      return result.toString();
    } catch (CharacterCodingException e) {
      return value;
    }
  }

  private static String decodeBytes(byte[] bytes, Charset encoding)
      throws CharacterCodingException {
    return encoding.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
  }

  @Override
  public String toString() {
    return "HeaderTagDecoder{enabled="
        + enabled
        + ", defaultEncoding="
        + defaultEncoding
        + ", encodings="
        + encodings
        + '}';
  }
}
