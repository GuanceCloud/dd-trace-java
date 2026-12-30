package datadog.trace.instrumentation.pulsar;

import java.net.URI;
import java.net.URISyntaxException;

public final class UrlParser {
  private UrlParser() {}

  /** Only retain a single broker's host and port. Never emit the original service URL. */
  public static UrlData parseUrl(String url) {
    if (url == null || url.indexOf(',') >= 0 || url.indexOf(';') >= 0) {
      return null;
    }
    try {
      URI uri = new URI(url);
      String host = uri.getHost();
      int port = uri.getPort();
      if (!uri.isAbsolute() || host == null || port > 65535) {
        return null;
      }
      return new UrlData(host, port < 0 ? null : port);
    } catch (URISyntaxException ignored) {
      return null;
    }
  }
}
