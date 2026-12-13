package run.sitesync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.OpenOption;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.springframework.util.unit.DataSize;
import org.springframework.web.util.UriComponentsBuilder;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;

/** Transfers only registered local raster images. Paths are relative to Halo's attachments root. */
final class Media {
    static final int LIMIT = 16 * 1024 * 1024;
    private static final String DEFAULT = "default-policy";
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;
    private static final Map<String, String> TYPES = Map.of("jpg", "image/jpeg", "jpeg", "image/jpeg",
        "png", "image/png", "gif", "image/gif", "webp", "image/webp");
    private final ExtensionClient client;
    private final Path work;

    Media(ExtensionClient client) {
        this(client, Path.of(System.getProperty("halo.work-dir", System.getenv().getOrDefault(
            "HALO_WORK_DIR", Path.of(System.getProperty("user.home"), ".halo2").toString()))));
    }

    Media(ExtensionClient client, Path workDir) {
        this.client = client;
        work = workDir.toAbsolutePath().normalize();
    }

    private static void check(boolean condition) {
        if (!condition) throw new IllegalArgumentException("附件不符合本地图片同步要求");
    }

    private static boolean validId(String id) {
        return id != null && id.matches("[a-z0-9][a-z0-9-]{0,126}[a-z0-9]|[a-z0-9]");
    }

    private static String relative(Attachment a) {
        var annotations = a.getMetadata().getAnnotations();
        var path = annotations == null ? null : annotations.get(Constant.LOCAL_REL_PATH_ANNO_KEY);
        // Halo stores Path.toString() here. Only local metadata uses the host separator.
        return path == null ? null : path.replace(java.io.File.separatorChar, '/');
    }

    private static void validate(String path, String type, long size) {
        check(path != null && path.startsWith("upload/") && path.length() <= 512 && size > 0 && size <= LIMIT);
        var parts = path.split("/", -1);
        check(parts.length <= 10);
        for (var part : parts) {
            check(part.matches("[\\p{L}\\p{N}_-][\\p{L}\\p{N}_.() -]{0,199}")
                && !part.endsWith(".") && !part.endsWith(" ")
                && !part.matches("(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])(\\..*)?"));
        }
        var file = parts[parts.length - 1];
        check(file.contains(".") && type != null
            && type.equals(TYPES.get(file.substring(file.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT))));
    }

    private static boolean signature(byte[] bytes, String type) {
        if (bytes.length < 16) return false;
        var data = ByteBuffer.wrap(bytes);
        int n = bytes.length;
        return switch (type) {
            case "image/png" -> data.getLong(0) == 0x89504e470d0a1a0aL && data.getInt(12) == 0x49484452
                && data.getLong(n - 8) == 0x49454e44ae426082L;
            case "image/jpeg" -> data.getShort(0) == (short) 0xffd8 && bytes[2] == -1
                && data.getShort(n - 2) == (short) 0xffd9;
            case "image/gif" -> data.getInt(0) == 0x47494638 && (bytes[4] == '7' || bytes[4] == '9')
                && bytes[5] == 'a' && bytes[n - 1] == ';';
            case "image/webp" -> data.getInt(0) == 0x52494646 && Integer.reverseBytes(data.getInt(4)) == n - 8
                && data.getInt(8) == 0x57454250 && (data.getInt(12) >>> 8) == 0x565038;
            default -> false;
        };
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    // Recheck every component after fetching, before CREATE_NEW. Never follow a link at the leaf.
    private Path resolve(String path, boolean create) throws IOException {
        var target = work.resolve("attachments").resolve(path).normalize();
        check(target.startsWith(work.resolve("attachments/upload")));
        var dir = work.getRoot();
        for (Path segment : target.getParent()) {
            dir = dir.resolve(segment);
            if (Files.notExists(dir, NOFOLLOW)) {
                check(dir.startsWith(work) && !dir.equals(work));
                if (!create) break;
                Files.createDirectory(dir);
            }
            check(Files.isDirectory(dir, NOFOLLOW) && dir.toRealPath().equals(dir));
        }
        check(!Files.isSymbolicLink(target));
        return target;
    }

    // On Unix, open relative to pinned directory handles to prevent symlink swaps between
    // validation and opening the file. Windows uses checked canonical paths and NOFOLLOW.
    private static SeekableByteChannel open(Path target, Set<OpenOption> options) throws IOException {
        try (var root = Files.newDirectoryStream(target.getRoot())) {
            if (root instanceof SecureDirectoryStream<Path> secure) {
                return openRelative(secure, target.getRoot().relativize(target), options);
            }
            return Files.newByteChannel(target, options);
        }
    }

    private static SeekableByteChannel openRelative(SecureDirectoryStream<Path> parent, Path relative,
                                                    Set<OpenOption> options) throws IOException {
        if (relative.getNameCount() == 1) return parent.newByteChannel(relative, options);
        try (var child = parent.newDirectoryStream(relative.getName(0), NOFOLLOW)) {
            return openRelative(child, relative.subpath(1, relative.getNameCount()), options);
        }
    }

    private byte[] load(String path, String type, long size) throws IOException {
        validate(path, type, size);
        var target = resolve(path, false);
        var attrs = Files.readAttributes(target, BasicFileAttributes.class, NOFOLLOW);
        check(attrs.isRegularFile() && attrs.size() == size && target.toRealPath().equals(target));
        if (target.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            check(Integer.valueOf(1).equals(Files.getAttribute(target, "unix:nlink", NOFOLLOW)));
        }
        try (var channel = open(target, Set.of(StandardOpenOption.READ, NOFOLLOW));
             var stream = Channels.newInputStream(channel)) {
            var bytes = stream.readNBytes((int) size + 1);
            check(bytes.length == size && signature(bytes, type));
            return bytes;
        }
    }

    private static boolean local(Attachment a) {
        return a.getSpec() != null && DEFAULT.equals(a.getSpec().getPolicyName())
            && a.getMetadata().getDeletionTimestamp() == null && relative(a) != null
            && !a.getMetadata().getAnnotations().containsKey(Constant.EXTERNAL_LINK_ANNO_KEY);
    }

    private Policy policy() {
        return client.fetch(Policy.class, DEFAULT).filter(p -> p.getSpec() != null
            && "local".equals(p.getSpec().getTemplateName()) && p.getMetadata().getDeletionTimestamp() == null)
            .orElse(null);
    }

    private byte[] readRegistered(Attachment a) throws IOException {
        check(local(a) && a.getSpec().getSize() != null);
        return load(relative(a), a.getSpec().getMediaType(), a.getSpec().getSize());
    }

    byte[] read(String id) {
        check(validId(id) && policy() != null);
        try {
            return readRegistered(client.fetch(Attachment.class, id).orElseThrow(IllegalArgumentException::new));
        } catch (IOException e) {
            throw new IllegalArgumentException("无法读取已登记的本地图片");
        }
    }

    List<JsonNode> export() {
        var result = new ArrayList<JsonNode>();
        var policy = policy();
        for (var a : client.list(Attachment.class, null, null)) {
            String id = a.getMetadata().getName();
            var item = JsonNodeFactory.instance.objectNode().put("id", validId(id) ? id : "");
            result.add(item);
            if (policy == null || !local(a) || !validId(id)) {
                item.put("skip", "非默认本地存储或附件不可用");
                continue;
            }
            try {
                var bytes = readRegistered(a);
                item.put("path", relative(a)).put("mediaType", a.getSpec().getMediaType())
                    .put("size", bytes.length).put("sha256", hash(bytes));
            } catch (IOException | IllegalArgumentException e) {
                item.put("skip", "文件缺失、路径不安全、超过 16 MiB 或图片格式不兼容");
            }
        }
        result.sort(java.util.Comparator.comparing(node -> node.path("id").asText()));
        return result;
    }

    // Fail closed for custom policy settings that cannot be reproduced here.
    private long uploadLimit() {
        var policy = policy();
        if (policy == null || policy.getSpec().getConfigMapName() == null) return 0;
        try {
            var map = client.fetch(ConfigMap.class, policy.getSpec().getConfigMapName()).orElseThrow();
            var settings = new ObjectMapper().readTree(map.getData().get("default"));
            if (!settings.isObject() || !settings.path("location").asText("").isBlank()) return 0;
            var types = settings.path("allowedFileTypes");
            if (!types.isMissingNode() && (!types.isArray() || (!types.isEmpty()
                && types.valueStream().noneMatch(t -> "IMAGE".equals(t.asText()))))) return 0;
            var max = settings.path("maxFileSize").asText("");
            return max.isBlank() ? LIMIT : Math.min(LIMIT, DataSize.parse(max).toBytes());
        } catch (IOException | RuntimeException unavailable) {
            return 0;
        }
    }

    private static Attachment registration(String id, String path, String type, long size) {
        var a = new Attachment();
        var meta = new Metadata();
        meta.setName(id);
        var uri = UriComponentsBuilder.newInstance().pathSegment(path.split("/")).encode().build().toString();
        meta.setAnnotations(Map.of(Constant.LOCAL_REL_PATH_ANNO_KEY, path, Constant.URI_ANNO_KEY, uri));
        a.setMetadata(meta);
        var spec = new Attachment.AttachmentSpec();
        spec.setPolicyName(DEFAULT);
        spec.setDisplayName(Path.of(path).getFileName().toString());
        spec.setMediaType(type);
        spec.setSize(size);
        a.setSpec(spec);
        return a;
    }

    synchronized List<String> apply(List<JsonNode> items, boolean write, Function<String, byte[]> fetch) {
        var results = new ArrayList<String>();
        if (items.isEmpty()) return results;
        long limit = uploadLimit();
        Set<String> occupied = new HashSet<>();
        for (var a : client.list(Attachment.class, null, null)) {
            if (relative(a) != null) occupied.add(relative(a).toLowerCase(Locale.ROOT));
        }
        var ids = new HashSet<String>();
        for (var item : items) {
            String id = item == null ? null : item.path("id").textValue();
            if (!validId(id) || item.has("skip")) {
                results.add("跳过 " + (validId(id) ? id : "无效 ID") + "，源站非默认本地图片或文件不兼容");
                continue;
            }
            try {
                var path = item.path("path").textValue();
                var type = item.path("mediaType").textValue();
                var sizeNode = item.path("size");
                check(sizeNode.isIntegralNumber() && sizeNode.canConvertToLong());
                long size = sizeNode.longValue();
                validate(path, type, size);
                var digest = item.path("sha256").asText();
                check(digest.matches("[a-f0-9]{64}"));
                if (size > limit) {
                    results.add("跳过 " + id + "，目标站默认本地存储策略不兼容或超限");
                    continue;
                }
                var target = resolve(path, false);
                var existing = client.fetch(Attachment.class, id);
                if (existing.isPresent() || !ids.add(id) || !occupied.add(path.toLowerCase(Locale.ROOT))
                    || !Files.notExists(target, NOFOLLOW)) {
                    boolean same = existing.filter(Media::local).filter(a -> path.equals(relative(a))
                        && type.equals(a.getSpec().getMediaType()) && Long.valueOf(size).equals(a.getSpec().getSize()))
                        .isPresent() && digest.equals(hash(load(path, type, size)));
                    results.add((same ? "已存在 " : "冲突保留 ") + id);
                    continue;
                }
                if (!write) {
                    results.add("待导入 " + id + " " + path);
                    continue;
                }
                var bytes = fetch.apply(id);
                check(bytes != null && bytes.length == size && digest.equals(hash(bytes)) && signature(bytes, type));
                var attachment = registration(id, path, type, size);
                target = resolve(path, true);
                try (var channel = open(target, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW))) {
                    var buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining()) channel.write(buffer);
                }
                try {
                    client.create(attachment);
                    results.add("已导入 " + id + " " + path);
                } catch (RuntimeException failure) {
                    // A timeout may mean a committed create. Never delete a potentially registered file.
                    results.add("登记结果不确定，请核对并处理本地文件 " + id + " " + path);
                }
            } catch (IOException | RuntimeException failure) {
                results.add("跳过 " + id + "，路径、内容校验或文件传输失败");
            }
        }
        return results;
    }
}
