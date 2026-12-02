package datadog.trace.instrumentation.netty38.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.test.junit.utils.config.WithConfig;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.jboss.netty.buffer.ChannelBuffer;
import org.jboss.netty.buffer.ChannelBuffers;
import org.jboss.netty.handler.codec.http.DefaultHttpRequest;
import org.jboss.netty.handler.codec.http.HttpMethod;
import org.jboss.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.Test;

class HttpServerRequestTracingHandlerTest {

  @WithConfig(key = "trace.header.tags.decoding.enabled", value = "true")
  @WithConfig(key = "trace.header.tags.encoding.mapping", value = "x-request-desc:GBK")
  @Test
  void decodesAggregateRequestAndResponseHeaders() {
    DefaultHttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    org.jboss.netty.handler.codec.http.HttpHeaders headers = request.headers();
    headers.add(
        "x-user-name",
        new String("中文".getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1));
    headers.add("x-request-desc", "%D6%D0%CE%C4");
    String expected = "{\"x-user-name\":\"中文\",\n\"x-request-desc\":\"中文\"}";
    assertEquals(expected, HttpServerRequestTracingHandler.formatHeaders(headers, true));
    assertEquals(expected, HttpServerRequestTracingHandler.formatHeaders(headers, false));
  }

  @Test
  void leavesAggregateHeadersUnchangedWhenDecodingIsDisabled() {
    DefaultHttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    org.jboss.netty.handler.codec.http.HttpHeaders headers = request.headers();
    headers.add("x-user-name", "%E4%B8%AD");
    assertEquals(
        "{\"x-user-name\":\"%E4%B8%AD\"}",
        HttpServerRequestTracingHandler.formatHeaders(headers, true));
  }

  @Test
  void capturesTheFirstTwoKiBWithoutChangingTheReaderIndex() {
    byte[] payload = new byte[2049];
    for (int i = 0; i < payload.length; i++) {
      payload[i] = 'a';
    }
    ChannelBuffer content = ChannelBuffers.wrappedBuffer(payload);
    content.readByte();
    int readerIndex = content.readerIndex();
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();

    HttpServerRequestTracingHandler.append(buffer, content);

    assertEquals(readerIndex, content.readerIndex());
    assertEquals(2048, buffer.size());
  }

  @Test
  void formatsHeadersLikeSpringMvc() {
    DefaultHttpRequest request =
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/payload");
    request.headers().add("X-Quoted", "a\"b");
    request.headers().add("X-Other", "value");

    assertEquals(
        "{\"X-Quoted\":\"ab\",\n\"X-Other\":\"value\"}",
        HttpServerRequestTracingHandler.formatHeaders(request.headers(), true));
  }

  @Test
  void usesTheDeclaredCharsetAndStripsTheQueryStringFromThePath() {
    assertEquals(
        "ISO-8859-1",
        HttpServerRequestTracingHandler.charsetName(
            "application/json; charset=ISO-8859-1", "UTF-8"));
    assertEquals("/payload", HttpServerRequestTracingHandler.requestPath("/payload?debug=true"));
    assertEquals(
        "é",
        new String(
            new byte[] {(byte) 0xE9},
            HttpServerRequestTracingHandler.charset("ISO-8859-1", StandardCharsets.UTF_8)));
  }
}
