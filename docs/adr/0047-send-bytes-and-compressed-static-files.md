# ADR 0047: `Response.sendBytes` and compressed static files

## Status
Accepted. Amends ADR 0008.

## Context
Constitution rule 6 requires an ADR to grow the public API. An application serving media from a database wrote its own `Range` parser, because only files got ranges and validators (#149). The same application served its JavaScript and CSS uncompressed although `Compress.gzip()` was on: every full file response advertises `Accept-Ranges`, and `Compress` skipped any response with that header (#147).

## Decision
- Add `Response.sendBytes(String contentType, byte[] data)`. It shares the `sendFile` code for 304, 206 and 416 and sets a weak `ETag` from the size and CRC32C. The static file size cap does not apply, because the bytes are already in memory.
- `Compress` gzips full responses that advertise ranges and drops `Accept-Ranges` from the compressed reply, as nginx does. 206 and 416 replies, media, fonts, PDF and archives stay as they are. `application/octet-stream` with `Accept-Ranges` also stays, so downloads of unknown type can be resumed.

## Consequences
- Static text responses change for clients that accept gzip: smaller body, `Content-Encoding: gzip`, `Vary: Accept-Encoding` and no `Accept-Ranges`.
- Files are compressed on each full response. A 255 KB script took about 8.5 ms and shrank to 73 KB on the development machine; a repeat visit with a matching `ETag` gets a 304 and costs nothing. There is no cache of compressed files.
