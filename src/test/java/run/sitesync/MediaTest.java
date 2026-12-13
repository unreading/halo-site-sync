package run.sitesync;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;

class MediaTest {
    private static final byte[] PNG = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
    @TempDir Path work;
    final ExtensionClient client = mock(ExtensionClient.class);
    final ConfigMap config = new ConfigMap();
    Media media;
    ObjectNode item;
    Path file;

    @BeforeEach void setup() throws Exception {
        var policy = new Policy();
        policy.setMetadata(new Metadata());
        policy.setSpec(new Policy.PolicySpec());
        policy.getSpec().setTemplateName("local");
        policy.getSpec().setConfigMapName("local-config");
        when(client.fetch(Policy.class, "default-policy")).thenReturn(Optional.of(policy));
        config.setData(Map.of("default", "{\"maxFileSize\":\"200MB\",\"location\":\"\",\"allowedFileTypes\":[\"IMAGE\"]}"));
        when(client.fetch(ConfigMap.class, "local-config")).thenReturn(Optional.of(config));
        media = new Media(client, work);
        item = JsonNodeFactory.instance.objectNode().put("id", "img-1").put("path", "upload/2026/图 1.png")
            .put("mediaType", "image/png").put("size", PNG.length).put("sha256", sha(PNG));
        file = work.resolve("attachments").resolve(item.path("path").asText());
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private Attachment importImage() {
        assertTrue(media.apply(List.of(item), true, id -> PNG).getFirst().startsWith("已导入"));
        var captor = ArgumentCaptor.forClass(Attachment.class);
        verify(client).create(captor.capture());
        var a = captor.getValue();
        when(client.fetch(Attachment.class, "img-1")).thenReturn(Optional.of(a));
        when(client.list(Attachment.class, null, null)).thenReturn(List.of(a));
        return a;
    }

    @Test void roundTripWithoutSecretsOrDuplicateDownloads() throws Exception {
        assertTrue(media.apply(List.of(item), false, id -> fail()).getFirst().startsWith("待导入"));
        assertFalse(Files.exists(file.getParent()));
        var a = importImage();
        assertArrayEquals(PNG, Files.readAllBytes(file));
        assertEquals("/upload/2026/%E5%9B%BE%201.png", a.getMetadata().getAnnotations().get(Constant.URI_ANNO_KEY));
        a.getMetadata().setLabels(Map.of("private-key", "secret"));
        a.getMetadata().setAnnotations(Map.of(Constant.LOCAL_REL_PATH_ANNO_KEY,
            Path.of(item.path("path").asText()).toString()));
        assertEquals(List.of(item), media.export());
        assertArrayEquals(PNG, media.read("img-1"));
        assertTrue(media.apply(List.of(item), true, id -> fail()).getFirst().startsWith("已存在"));
        assertTrue(media.apply(List.of(item.put("sha256", "f".repeat(64))), true, id -> fail())
            .getFirst().startsWith("冲突保留"));
        verify(client, times(1)).create(any(Attachment.class));
    }

    @Test void rejectsExternalAndUnregisteredIds() {
        var a = importImage();
        a.getSpec().setPolicyName("s3");
        a.getMetadata().setAnnotations(Map.of(Constant.EXTERNAL_LINK_ANNO_KEY, "https://example.org/?token=secret"));
        assertThrows(IllegalArgumentException.class, () -> media.read("img-1"));
        assertThrows(IllegalArgumentException.class, () -> media.read("missing"));
        assertThrows(IllegalArgumentException.class, () -> media.read("../img-1"));
        var result = media.export().getFirst();
        assertTrue(result.has("skip"));
        assertFalse(result.toString().contains("secret"));
    }

    @Test void noDownloadOnUnsafePathsOrInvalidSize() {
        for (var path : List.of("upload/../img.png", "upload/./x.png", "upload//x.png", "upload\\x.png",
            "upload/%2e%2e/x.png", "upload/aux.png", "/upload/x.png", "upload/x.svg", "upload/.env",
            "upload/x.png:stream", "uploads/x.png", "upload/x.html")) {
            var result = media.apply(List.of(item.deepCopy().put("path", path)), true, id -> fail(path));
            assertTrue(result.getFirst().startsWith("跳过"));
        }
        media.apply(List.of(item.put("size", Media.LIMIT + 1)), true, id -> fail());
        verify(client, never()).create(any());
    }

    @Test void rejectsHashMismatchAndMasqueradingHtml() throws Exception {
        var html = "<script>alert(1)</script>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        media.apply(List.of(item.deepCopy().put("sha256", "0".repeat(64))), true, id -> PNG);
        media.apply(List.of(item.put("size", html.length).put("sha256", sha(html))), true, id -> html);
        assertFalse(Files.exists(file));
        verify(client, never()).create(any());
    }

    @Test void noClobberEvenOnRace() throws Exception {
        Files.createDirectories(file.getParent());
        media.apply(List.of(item), true, id -> {
            try { Files.writeString(file, "existing"); }
            catch (IOException e) { throw new AssertionError(e); }
            return PNG;
        });
        assertEquals("existing", Files.readString(file));
        media.apply(List.of(item), true, id -> fail());
        verify(client, never()).create(any());
    }

    @Test void honorsDestinationPolicy() {
        for (var setting : List.of("{\"maxFileSize\":\"1B\"}", "{\"allowedFileTypes\":[\"VIDEO\"]}",
            "{\"location\":\"private\"}", "bad")) {
            config.setData(Map.of("default", setting));
            media.apply(List.of(item), true, id -> fail());
        }
        verify(client, never()).create(any());
    }

    @Test void reportedSymbolicLeafBlocksReadAndExport() {
        importImage();
        try (var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            files.when(() -> Files.isSymbolicLink(file)).thenReturn(true);
            assertThrows(IllegalArgumentException.class, () -> media.read("img-1"));
            assertTrue(media.export().getFirst().has("skip"));
        }
    }

    @Test void uncertainRegistrationKeepsFileAndWarns() throws Exception {
        doThrow(new IllegalStateException("sensitive error")).when(client).create(any(Attachment.class));
        var message = media.apply(List.of(item), true, id -> PNG).getFirst();
        assertTrue(message.startsWith("登记结果不确定"));
        assertFalse(message.contains("sensitive"));
        assertArrayEquals(PNG, Files.readAllBytes(file));
        assertTrue(media.apply(List.of(item), true, id -> fail()).getFirst().startsWith("冲突保留"));
    }

    @Test void symbolicParentBlocksBothReadAndWrite() throws Exception {
        var a = importImage();
        var outside = Files.createDirectory(work.resolve("outside"));
        Files.move(file, outside.resolve(file.getFileName()));
        Files.delete(file.getParent());
        try { Files.createSymbolicLink(file.getParent(), outside); }
        catch (IOException | UnsupportedOperationException e) {
            org.junit.jupiter.api.Assumptions.abort("Symbolic links unavailable on this host");
        }
        assertThrows(IllegalArgumentException.class, () -> media.read(a.getMetadata().getName()));
        media.apply(List.of(item.put("id", "img-2").put("path", "upload/2026/b.png")), true, id -> fail());
        assertFalse(Files.exists(outside.resolve("b.png")));
    }
}
