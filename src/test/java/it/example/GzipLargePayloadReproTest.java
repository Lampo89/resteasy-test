package it.example;

import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.ee10.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.jboss.resteasy.annotations.GZIP;
import org.jboss.resteasy.client.jaxrs.ResteasyClient;
import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.jboss.resteasy.plugins.interceptors.GZIPEncodingInterceptor;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.Random;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;


class GzipLargePayloadReproTest {
    private static final Logger log = LoggerFactory.getLogger(GzipLargePayloadReproTest.class);
    private static final long MB = 1024L * 1024L;
    private static Server server;
    private ResteasyClient client;
    private IGzipUpload service;

    @BeforeAll
    static void init() throws Exception {
//        System.setProperty("dev.resteasy.entity.file.threshold", String.valueOf(100 * MB));
        server = startServer();
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    @BeforeEach
    void setupClient() {
        var port = server.getURI().getPort();
        client = (ResteasyClient) ResteasyClientBuilder
            .newBuilder()
            .property("dev.resteasy.entity.file.threshold", String.valueOf(100 * MB))
            .build()
            // setting the property at client level seems not working, use instead system properties in before class
            .register(GZIPEncodingInterceptor.class);

        service = client
            .target("http://localhost:" + port)
            .proxy(IGzipUpload.class);
    }

    @AfterEach
    void closeClient() {
        client.close();
        client =  null;
        service  = null;
    }

    @Test
    void uncompressedBelowThresholdTest(@TempDir File tmp) throws IOException {
        var payload = createPayload(tmp, 40 * MB);
        try (Response response = service.uploadPlain(payload)) {
            assertEquals(200, response.getStatus());
        }
    }

    @Test
    void uncompressedAboveThresholdTest(@TempDir File tmp) throws IOException {
        var payload = createPayload(tmp, 60 * MB);
        var exception = assertThrows(ProcessingException.class, run(() -> service.uploadPlain(payload)));
        assertNotNull(exception.getCause());
        assertInstanceOf(IllegalStateException.class, exception.getCause());
        assertTrue(exception.getCause().getMessage().startsWith("RESTEASY005081: File limit of 50MB has been reached"));
    }

    @Test
    void compressedBelowThresholdTest(@TempDir File tmp) throws IOException {
        var payload = createPayload(tmp, 40 * MB);
        try (Response response = service.upload(payload)) {
            assertEquals(200, response.getStatus());
        }
    }

    @Test
    void compressedAboveThresholdTest(@TempDir File tmp) throws IOException {
        var payload = createPayload(tmp, 60 * MB);
        ProcessingException exception = assertThrows(ProcessingException.class, run(() -> service.upload(payload)));
        assertNotNull(exception.getCause());
        assertInstanceOf(IllegalStateException.class, exception.getCause());
        assertTrue(exception.getCause().getMessage().startsWith("RESTEASY005081: File limit of 50MB has been reached"));
    }

    /**
     * Embedded "remote" endpoint: a plain servlet that consumes the (compressed) request body,
     * gunzips it and verifies it decompresses cleanly.
     */
    private static Server startServer() throws Exception {
        final Server server = new Server(new InetSocketAddress("localhost", 0));
        final ServletContextHandler context = new ServletContextHandler(ServletContextHandler.NO_SESSIONS);
        context.setContextPath("/");
        context.addServlet(new ServletHolder(new HttpServlet() {
            private static final Logger log = LoggerFactory.getLogger(GzipLargePayloadReproTest.class);

            @Override
            protected void doPost(final HttpServletRequest req, final HttpServletResponse resp) throws IOException {
                log.info("{} {} Content-Length={},Transfer-Encoding={},Content-Encoding={}",
                    req.getMethod(),
                    req.getRequestURI(),
                    req.getHeader("Content-Length"),
                    req.getHeader("Transfer-Encoding"),
                    req.getHeader("Content-Encoding"));

                String content = req.getHeader("Content-Encoding");
                try (var raw = new CountingInputStream(req.getInputStream()); var stream = wrapRawIS(content, raw)) {
                    final byte[] buffer = new byte[64 * 1024];
                    int n;
                    long gunzipped = 0;
                    while ((n = stream.read(buffer)) != -1) {
                        gunzipped += n;
                    }

                    log.info("received raw bytes: {}, possibly \"deflated\" bytes {}", raw.count, gunzipped);
                    resp.setStatus(HttpServletResponse.SC_OK);

                } catch (Exception e) {
                    log.error("Exception while consuming body", e);
                    throw e;
                }

            }
        }), "/*");
        server.setHandler(context);
        server.start();
        return server;
    }

    private Executable run(Runnable run) {
        return () -> {
            try {
                run.run();
            } catch (Exception e) {
                log.error("Exception when invoking the service", e);
                throw e;
            }
        };
    }

    private static InputStream wrapRawIS(String content, CountingInputStream is) throws IOException {
        // wrap IN input stream only when payload is gzipped. otherwise return the same IN stream
        return "gzip".equals(content) ? new GZIPInputStream(is, 64 * 1024) : is;
    }

    /**
     * Incompressible (pseudo-random) data, so the gzip-compressed size roughly equals the file size
     * and we can aim precisely at the 50MB temp-file limit.
     */
    private static File createPayload(File folder, long size) throws IOException {
        File file = new File(folder, "gzip-repro.bin");
        final Random random = new Random(42);
        try (OutputStream out = Files.newOutputStream(file.toPath())) {
            final byte[] buffer = new byte[64 * 1024];
            long remaining = size;
            while (remaining > 0) {
                final int chunk = (int) Math.min(buffer.length, remaining);
                random.nextBytes(buffer);
                out.write(buffer, 0, chunk);
                remaining -= chunk;
            }
        }
        log.info("payload file: {} ({} random bytes)", file, size);
        return file;
    }

    public interface IGzipUpload {
        @POST
        @Path("/upload")
        @Consumes(MediaType.APPLICATION_OCTET_STREAM)
        Response uploadPlain(File payload);

        @POST
        @Path("/upload")
        @Consumes(MediaType.APPLICATION_OCTET_STREAM)
        Response upload(@GZIP File payload);
    }

    private static final class CountingInputStream extends FilterInputStream {
        long count;

        CountingInputStream(final InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            final int r = in.read();
            if (r != -1) {
                count++;
            }
            return r;
        }

        @Override
        public int read(final byte[] b) throws IOException {
            final int n = in.read(b);
            if (n != -1) {
                count += n;
            }
            return n;
        }

        @Override
        public int read(final byte[] b, final int off, final int len) throws IOException {
            final int n = in.read(b, off, len);
            if (n != -1) {
                count += n;
            }
            return n;
        }
    }
}
