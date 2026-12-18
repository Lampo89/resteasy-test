# resteasy-test

Reproducer for a RESTEasy client bug: **`GZIPEncodingInterceptor` swallows the informative 50MB file-limit exception** when uploading a gzipped payload larger than 50MB, leaving only a bare `IllegalStateException: Stream is closed`.

## The issue

When the request body is buffered by the default client engine, it spills to a temp file above 1MB with a hard 50MB limit (`dev.resteasy.entity.file.threshold`, default 50MB). If the compressed bytes cross that limit, the entity stream is closed and the informative `IllegalStateException: RESTEASY005081: File limit of 50MB has been reached...` is thrown.

The bug: `GZIPEncodingInterceptor.aroundWriteTo` calls `gzipOutputStream.finish()` in a `finally` block. That `finish()` writes the gzip trailer into the now-closed stream and throws `RESTEASY003292: Stream is closed` — an exception thrown from a `finally` block discards the in-flight one (no `addSuppressed`), so the informative message is lost entirely.

**Result:** a legitimate payload-size problem looks like an unrelated stream error — no size, no property name, no hint.

## What the test does

`src/test/java/it/example/GzipLargePayloadReproTest.java` spins up an embedded Jetty servlet endpoint and issues uploads through a RESTEasy client proxy, using incompressible (pseudo-random) payloads so the gzip-compressed size roughly matches the file size:

| Test | Payload | `@GZIP` | Expectation |
|---|---|---|---|
| `uncompressedBelowThresholdTest` | 40MB | no | HTTP 200 |
| `uncompressedAboveThresholdTest` | 60MB | no | `RESTEASY005081` file-limit message surfaces |
| `compressedBelowThresholdTest` | 40MB | yes | HTTP 200 |
| `compressedAboveThresholdTest` | 60MB | yes | `RESTEASY005081` file-limit message surfaces |

Without gzip the >50MB payload surfaces the full informative message; with gzip only `Stream is closed` survives, and its stack trace points at `GZIPEncodingInterceptor.aroundWriteTo` (the `finally` block).

## Running

```bash
mvn test
```

## Workaround

Raise the threshold via system property (client-level `.property(...)` does not work reliably):

```java
System.setProperty("dev.resteasy.entity.file.threshold", String.valueOf(100 * 1024L * 1024L));
```

## Upstream fix

In `aroundWriteTo`, guard or wrap the `finally` body — e.g. skip `finish()` when the entity stream is already closed, or catch and `original.addSuppressed(...)`.
