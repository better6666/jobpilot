package com.jobpilot.update;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobpilot.delivery.RunCoordinator;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class UpdateDownloadTest {
    @TempDir Path temporary;

    @Test
    void retainsInstallationVariantAndSupportsOldManifests() throws Exception {
        var full = new UpdateManifest.Asset("https://example.test/full.zip", "1".repeat(64), 100);
        var lite = new UpdateManifest.Asset("https://example.test/lite.zip", "2".repeat(64), 40);
        var manifest = new UpdateManifest("1.0.32", "", List.of("新版"),
                Map.of("windows-x64", full, "windows-x64-lite", lite));
        assertThat(UpdateService.selectAsset(manifest, "windows-x64", temporary)).isEqualTo(lite);
        var legacy = new UpdateManifest("1.0.31", "", List.of("旧版"), Map.of("windows-x64", full));
        assertThat(UpdateService.selectAsset(legacy, "windows-x64", temporary)).isEqualTo(full);
        Files.createDirectories(temporary.resolve("app/browser"));
        Files.writeString(temporary.resolve("app/browser/executable.txt"), "chrome.exe");
        assertThat(UpdateService.selectAsset(manifest, "windows-x64", temporary)).isEqualTo(full);
    }

    @Test
    void interruptedDownloadResumesAtWrittenOffsetAndVerifiesWholePackage() throws Exception {
        byte[] data = "verified installer bytes after resuming".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int split = 10;
        var attempts = new AtomicInteger();
        var receivedRange = new AtomicReference<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/package.zip", exchange -> {
            if (attempts.incrementAndGet() == 1) {
                exchange.sendResponseHeaders(200, data.length);
                try (var output = exchange.getResponseBody()) { output.write(data, 0, split); }
                catch (java.io.IOException expected) { exchange.close(); }
                return;
            }
            receivedRange.set(exchange.getRequestHeaders().getFirst("Range"));
            exchange.getResponseHeaders().set("Content-Range",
                    "bytes " + split + "-" + (data.length - 1) + "/" + data.length);
            exchange.sendResponseHeaders(206, data.length - split);
            try (var output = exchange.getResponseBody()) { output.write(data, split, data.length - split); }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/package.zip";
        var service = new UpdateService(new ObjectMapper(), new RunCoordinator(), new DefaultApplicationArguments(),
                mock(ServletWebServerApplicationContext.class), URI.create(url));
        Path downloaded = temporary.resolve("package.zip");
        try {
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
            service.download(new UpdateManifest.Asset(url, digest, data.length), downloaded);
            assertThat(attempts.get()).isEqualTo(2);
            assertThat(receivedRange.get()).isEqualTo("bytes=" + split + "-");
            assertThat(Files.readAllBytes(downloaded)).isEqualTo(data);
            assertThat(temporary.resolve("package.zip.part")).doesNotExist();
        } finally {
            service.shutdown();
            server.stop(0);
        }
    }

    @Test
    void corruptedDownloadIsRejectedBeforeTouchingTheInstalledProgram() throws Exception {
        byte[] data = "verified installer bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/package.zip", exchange -> {
            exchange.sendResponseHeaders(200, data.length);
            try (var output = exchange.getResponseBody()) { output.write(data); }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/package.zip";
        var service = new UpdateService(new ObjectMapper(), new RunCoordinator(), new DefaultApplicationArguments(),
                mock(ServletWebServerApplicationContext.class), URI.create(url));
        Path installed = temporary.resolve("installed.exe");
        Files.writeString(installed, "previous app");
        Path downloaded = temporary.resolve("package.zip");
        try {
            assertThatThrownBy(() -> service.download(new UpdateManifest.Asset(url, "0".repeat(64), data.length), downloaded))
                    .hasMessageContaining("校验失败");
            assertThat(downloaded).doesNotExist();
            assertThat(temporary.resolve("package.zip.part")).doesNotExist();
            assertThat(Files.readString(installed)).isEqualTo("previous app");
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
            service.download(new UpdateManifest.Asset(url, digest, data.length), downloaded);
            assertThat(Files.readAllBytes(downloaded)).isEqualTo(data);
        } finally {
            service.shutdown();
            server.stop(0);
        }
    }
}
