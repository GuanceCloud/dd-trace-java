# Header tag decoding

Header tag decoding is opt-in and applies to configured HTTP request and response header
span tags on both server and client paths, and aggregate `request_header` / `response_header`
JSON captured by the Spring MVC, Servlet and Netty integrations. Each value is decoded
using its original header name before JSON assembly. It does not enable header collection, modify
application headers, or change baggage decoding. Existing explicit tag names and default
names (including names translated from OpenTelemetry settings) use the same decoder.

| Environment variable | JVM property | Default | Purpose |
| --- | --- | --- | --- |
| `DD_TRACE_HEADER_TAGS_DECODING_ENABLED` | `dd.trace.header.tags.decoding.enabled` | `false` | Enable the decoder for all collected header tags. |
| `DD_TRACE_HEADER_TAGS_ENCODING` | `dd.trace.header.tags.encoding` | `UTF-8` | Default charset for header values. |
| `DD_TRACE_HEADER_TAGS_ENCODING_MAPPING` | `dd.trace.header.tags.encoding.mapping` | empty | Comma-separated `header-name:charset` overrides. Header names are case-insensitive. |

For example:

```shell
export DD_TRACE_REQUEST_HEADER_TAGS=x-user-name,x-customer-name
export DD_TRACE_HEADER_TAGS_DECODING_ENABLED=true
export DD_TRACE_HEADER_TAGS_ENCODING=UTF-8
export DD_TRACE_HEADER_TAGS_ENCODING_MAPPING=x-customer-name:GBK
```

Every collected header uses UTF-8 unless overridden. The mapping identifies the original
HTTP header name, not the generated span tag name. A default of `GBK` can be selected for
applications that use GBK throughout; no per-header mapping is required.

When enabled, the decoder:

1. Recovers raw header bytes exposed as ISO-8859-1 characters, if every character can be
   represented losslessly and the selected charset can decode the bytes strictly.
2. Decodes percent escapes once using the selected charset. A literal `+` remains `+`;
   it is not treated as form-encoded whitespace.
3. Preserves already decoded Chinese strings. Invalid escapes or invalid byte sequences
   retain the complete original value instead of inserting replacement characters.

Unsupported charset names produce a configuration warning. An invalid default falls back
to UTF-8; an invalid override falls back to the default charset. Charset choices are
resolved when configuration is constructed, not by trying multiple charsets per request.

With decoding disabled, existing behavior is retained: server request tag extraction uses
its existing UTF-8 URL decoder and client/response tag decoration keeps its existing value.
The separate Guance `DD_TRACE_HEADERS_ENABLED` option still controls whether aggregate
header JSON tags are collected. Their values now use this same decoder when enabled.

A value already reduced to `?` or Unicode replacement characters cannot be reconstructed
from the tag string. Charset configuration expresses the deployment's encoding contract;
it cannot infer that contract from ambiguous Latin-1 text.
